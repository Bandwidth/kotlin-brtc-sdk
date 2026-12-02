package com.bandwidth.rtc.util

import android.util.Log
import com.bandwidth.rtc.types.PeerConnectionType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val PROBE_TAG = "BRTC-PROBE"
private const val PROBE_CHUNK_SIZE = 3_000

private val probeJson = Json { ignoreUnknownKeys = true }

internal data class EndpointTokenTiming(
    val iatSeconds: Long?,
    val expSeconds: Long?,
    val ttlSeconds: Long?,
    val remainingSeconds: Long?,
)

/**
 * Pure-Kotlin Base64url decoder. Safe on minSdk 24 (no java.util.Base64) and JVM unit tests
 * (android.util.Base64 returns null under unitTests.isReturnDefaultValues).
 */
internal fun decodeBase64Url(input: String): ByteArray? {
    if (input.isEmpty()) return ByteArray(0)
    val trimmed = input.trimEnd('=')
    val output = ByteArray((trimmed.length * 3) / 4)
    var outIndex = 0
    var buffer = 0
    var bits = 0

    for (ch in trimmed) {
        val value = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '-', '+' -> 62
            '_', '/' -> 63
            else -> return null
        }
        buffer = (buffer shl 6) or value
        bits += 6
        if (bits >= 8) {
            bits -= 8
            output[outIndex++] = ((buffer shr bits) and 0xFF).toByte()
        }
    }

    return if (outIndex == output.size) output else output.copyOf(outIndex)
}

/**
 * Extracts only timing claims (`iat`, `exp`) from a JWT endpoint token.
 * Returns null for non-JWT tokens and never exposes the raw token.
 */
internal fun parseEndpointTokenTiming(
    token: String,
    nowMs: Long = System.currentTimeMillis(),
): EndpointTokenTiming? {
    val parts = token.split('.')
    if (parts.size != 3) return null
    val payloadBytes = decodeBase64Url(parts[1]) ?: return null
    val payloadText = payloadBytes.toString(Charsets.UTF_8)
    val obj = try {
        probeJson.parseToJsonElement(payloadText) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return null

    val iat = obj["iat"]?.jsonPrimitive?.longOrNull
    val exp = obj["exp"]?.jsonPrimitive?.longOrNull
    if (iat == null && exp == null) return null

    val ttl = if (iat != null && exp != null) exp - iat else null
    val remaining = exp?.let { it - (nowMs / 1_000L) }
    return EndpointTokenTiming(
        iatSeconds = iat,
        expSeconds = exp,
        ttlSeconds = ttl,
        remainingSeconds = remaining,
    )
}

/**
 * Probe-only direct logcat sink. Bypasses [Logger] so full SDPs (`a=ice-pwd`) and raw candidate IPs
 * never enter DiagnosticsBatcher. Remove before cutting the release AAR.
 */
internal object ProbeLog {
    fun sdp(label: String, sdp: String) {
        if (sdp.length <= PROBE_CHUNK_SIZE) {
            Log.d(PROBE_TAG, "[$label] (${sdp.length} chars)\n$sdp")
            return
        }
        val total = (sdp.length + PROBE_CHUNK_SIZE - 1) / PROBE_CHUNK_SIZE
        var offset = 0
        var part = 1
        while (offset < sdp.length) {
            val end = minOf(offset + PROBE_CHUNK_SIZE, sdp.length)
            Log.d(PROBE_TAG, "[$label part $part/$total]\n${sdp.substring(offset, end)}")
            offset = end
            part++
        }
    }

    fun candidate(pcType: PeerConnectionType, candidateSdp: String) {
        Log.d(PROBE_TAG, "[candidate $pcType] $candidateSdp")
    }
}

/** Parses candidate type (`host`, `srflx`, `prflx`, `relay`) without exposing IP addresses. */
internal fun extractCandidateType(candidateSdp: String?): String {
    if (candidateSdp.isNullOrBlank()) return "unknown"
    val tokens = candidateSdp.trim().split(Regex("\\s+"))
    val typIndex = tokens.indexOf("typ")
    return if (typIndex >= 0 && typIndex + 1 < tokens.size) tokens[typIndex + 1] else "unknown"
}

internal fun hasIceLite(sdp: String?): Boolean {
    if (sdp.isNullOrEmpty()) return false
    return sdp.lineSequence().any { it.trim() == "a=ice-lite" }
}

/** Extracts the first `a=ice-ufrag:` value for equality comparisons only (never log raw values). */
internal fun extractIceUfrag(sdp: String?): String? {
    if (sdp.isNullOrEmpty()) return null
    return sdp.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("a=ice-ufrag:") }
        ?.removePrefix("a=ice-ufrag:")
}

private data class SdpFingerprintSummary(
    val mLines: List<String>,
    val mids: List<String>,
    val originSessionId: String?,
    val fingerprint: String?,
    val ufrag: String?,
)

private fun summarizeSdp(sdp: String): SdpFingerprintSummary {
    val mLines = mutableListOf<String>()
    val mids = mutableListOf<String>()
    var originSessionId: String? = null
    var fingerprint: String? = null
    var ufrag: String? = null

    for (rawLine in sdp.lineSequence()) {
        val line = rawLine.trim()
        when {
            line.startsWith("m=") -> mLines.add(line.substringAfter("m=").substringBefore(' '))
            line.startsWith("a=mid:") -> mids.add(line.removePrefix("a=mid:"))
            line.startsWith("o=") && originSessionId == null -> {
                val fields = line.removePrefix("o=").split(' ')
                originSessionId = fields.getOrNull(1)
            }
            line.startsWith("a=fingerprint:") && fingerprint == null -> {
                fingerprint = line.removePrefix("a=fingerprint:")
            }
            line.startsWith("a=ice-ufrag:") && ufrag == null -> {
                ufrag = line.removePrefix("a=ice-ufrag:")
            }
        }
    }
    return SdpFingerprintSummary(mLines, mids, originSessionId, fingerprint, ufrag)
}

/** Non-PII structural comparison of a reconnect SDP offer against the existing remote description. */
internal fun compareSdpOffers(
    pcType: PeerConnectionType,
    oldSdp: String?,
    newSdp: String?,
): String {
    if (newSdp == null) return "[$pcType] newOffer=absent (oldPresent=${oldSdp != null})"
    val next = summarizeSdp(newSdp)
    if (oldSdp == null) {
        return "[$pcType] oldOffer=absent, newMLines=${next.mLines}, newMids=${next.mids}, iceLite=${hasIceLite(newSdp)}"
    }
    val prev = summarizeSdp(oldSdp)
    return "[$pcType] mLinesSame=${prev.mLines == next.mLines} (old=${prev.mLines}, new=${next.mLines}), " +
        "midsSame=${prev.mids == next.mids} (old=${prev.mids}, new=${next.mids}), " +
        "originSessionIdSame=${prev.originSessionId != null && prev.originSessionId == next.originSessionId}, " +
        "fingerprintSame=${prev.fingerprint != null && prev.fingerprint == next.fingerprint}, " +
        "ufragSame=${prev.ufrag != null && prev.ufrag == next.ufrag}, " +
        "iceLite=${hasIceLite(newSdp)}"
}

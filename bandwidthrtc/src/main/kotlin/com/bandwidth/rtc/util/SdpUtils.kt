package com.bandwidth.rtc.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

private val tokenJson = Json { ignoreUnknownKeys = true }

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
        tokenJson.parseToJsonElement(payloadText) as? JsonObject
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

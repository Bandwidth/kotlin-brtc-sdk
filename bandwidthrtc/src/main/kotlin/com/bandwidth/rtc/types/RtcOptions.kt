package com.bandwidth.rtc.types

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.MediaRecorder
import org.webrtc.PeerConnection

data class AudioProcessingOptions(
    // Hardware processing
    val enableHardwareAec: Boolean = false,
    val enableHardwareNoiseSuppressor: Boolean = false,
    // Software processing (WebRTC)
    val enableSoftwareEchoCancellation: Boolean = false,
    val enableSoftwareNoiseSuppression: Boolean = false,
    val enableAutoGainControl: Boolean = false,
    val enableHighpassFilter: Boolean = false,
    // Audio source / format
    val audioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    val audioFormat: Int = AudioFormat.ENCODING_PCM_16BIT,
    // Sample rate overrides (null = use device default)
    val inputSampleRate: Int? = null,
    val outputSampleRate: Int? = null,
    // Stereo (mono by default)
    val useStereoInput: Boolean = false,
    val useStereoOutput: Boolean = false,
    // Low latency mode (API 26+)
    val useLowLatency: Boolean = false,
    // Custom audio attributes for playback routing
    val audioAttributes: AudioAttributes? = null,
)

data class RtcOptions(
    val websocketUrl: String? = null,
    val iceServers: List<PeerConnection.IceServer>? = null,
    val iceTransportPolicy: PeerConnection.IceTransportsType? = null,
    val audioProcessing: AudioProcessingOptions = AudioProcessingOptions(),
    val autoAccept: Boolean = true,
    /**
     * How long, from the moment a lost connection is noticed, new recovery attempts may start: the
     * SDK reconnects with the same device id every [recoveryAttemptIntervalMs] until then.
     * An attempt already in flight when it ends is allowed to finish. When it has passed with the
     * session not recovered, each call stream is reported ended and the session ends with one
     * terminal error.
     */
    val recoveryWindowMs: Long = 60_000,
    /** The pause between a failed recovery attempt and the next one starting. */
    val recoveryAttemptIntervalMs: Long = 1_000,
    /**
     * Once the gateway's first heartbeat PING has arrived, a gap longer than this between PINGs is
     * treated as a lost connection. The gateway sends one every 3 s and gives up on a device after
     * 10 s of silence; this mirrors that. Zero or less turns the watchdog off.
     */
    val heartbeatTimeoutMs: Long = 10_000
)

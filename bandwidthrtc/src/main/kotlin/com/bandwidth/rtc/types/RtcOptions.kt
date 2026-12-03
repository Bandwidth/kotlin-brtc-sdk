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
     * How long, from the moment a lost connection is noticed, new recovery attempts may start.
     * An attempt already in flight when it ends is allowed to finish.
     */
    val recoveryWindowMs: Long = 20_000,
    /** The pause between a failed recovery attempt and the next one starting. */
    val recoveryAttemptIntervalMs: Long = 1_000,
    /**
     * Once the gateway's first heartbeat PING has arrived, a gap longer than this between PINGs is
     * treated as a lost connection. The gateway sends one every 3 s and gives up on a device after
     * 10 s of silence; this mirrors that. Zero or less turns the watchdog off.
     */
    val heartbeatTimeoutMs: Long = 10_000,
    /**
     * How long, from its start, the fresh connection made after a failed recovery keeps trying.
     * The fresh connection is a new device: a try refused before its socket opens (for example
     * with 409 while the gateway still holds the old device) is tried again after
     * [recoveryAttemptIntervalMs]; when this has passed, the session ends with one terminal
     * error. Defaults to [DEFAULT_FRESH_CONNECTION_WINDOW_MS].
     */
    val freshConnectionWindowMs: Long = DEFAULT_FRESH_CONNECTION_WINDOW_MS
) {
    companion object {
        /** How long the gateway holds a lost device for its recovery before letting it go. */
        const val GATEWAY_RECOVERY_HOLD_MS: Long = 25_000

        /** How long a takeover of the held device by another gateway pod may take. */
        const val GATEWAY_TAKEOVER_MS: Long = 20_000

        /** How long the gateway waits for the media server to re-invite the call leg. */
        const val GATEWAY_REINVITE_WAIT_MS: Long = 5_000

        /**
         * The fresh connection's default window: long enough for the gateway to have let the old
         * device go, so a new one is admitted (user decision G18). These follow the gateway's timer
         * budget and may move with it.
         */
        const val DEFAULT_FRESH_CONNECTION_WINDOW_MS: Long =
            GATEWAY_RECOVERY_HOLD_MS + GATEWAY_TAKEOVER_MS + GATEWAY_REINVITE_WAIT_MS
    }
}

# Bandwidth RTC Android SDK

An Android SDK for building real-time audio communication apps on the [Bandwidth](https://www.bandwidth.com) platform. Wraps WebRTC and connects to the Bandwidth BRTC gateway over a JSON-RPC 2.0 WebSocket signaling channel. Distributed as an AAR library.

For product documentation, see the [Bandwidth RTC developer docs](https://dev.bandwidth.com/docs/brtc/).

---

## Requirements

- Android API 24+ (Android 7.0 Nougat)
- Kotlin 2.0+
- Gradle 9.0+
- AGP 8.7+
- JVM target 17

---

## Installation

### Gradle (AAR)

Download the latest `BandwidthRTC-{VERSION}.aar` from the [GitHub Releases](../../releases) page and add it to your project:

1. Place the `.aar` in your module's `libs/` directory.
2. In your module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation(files("libs/BandwidthRTC-1.0.0.aar"))

    // Required transitive dependencies
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")
    implementation("io.getstream:stream-webrtc-android:1.3.7")
}
```

---

## Permissions

The SDK declares the following permissions in its manifest — they will be merged automatically into your app's manifest:

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
```

> **Important:** `RECORD_AUDIO` is a dangerous permission. Your app must request it at runtime before calling `publish()`. If permission is not granted, `publish()` will succeed but produce a silent stream with no error thrown.

---

## Quick Start

```kotlin
import com.bandwidth.rtc.BandwidthRTC
import com.bandwidth.rtc.types.RtcAuthParams

class CallService(context: Context) {
    private val brtc = BandwidthRTC(context)

    suspend fun startCall(token: String) {
        // Called when a remote participant starts streaming
        brtc.onStreamAvailable = { stream ->
            Log.d("App", "Remote stream available: ${stream.streamId}")
        }

        // Called when a remote participant stops streaming
        brtc.onStreamUnavailable = { streamId ->
            Log.d("App", "Remote stream removed: $streamId")
        }

        // Called once the gateway signals readiness
        brtc.onReady = { metadata ->
            Log.d("App", "Connected — endpointId: ${metadata.endpointId}")
        }

        // Called if the remote side disconnects
        brtc.onRemoteDisconnected = {
            Log.d("App", "Remote side disconnected")
        }

        // Connect and publish local microphone audio
        brtc.connect(RtcAuthParams(endpointToken = token))
        val localStream = brtc.publish(audio = true)
        Log.d("App", "Publishing local audio: ${localStream.streamId}")
    }

    suspend fun endCall() {
        brtc.disconnect()
    }
}
```

---

## API Reference

### `BandwidthRTC`

The main SDK entry point.

```kotlin
val brtc = BandwidthRTC(context: Context, logLevel: LogLevel = LogLevel.WARN)
```

#### Callbacks

| Property | Signature | When it fires |
|---|---|---|
| `onReady` | `((ReadyMetadata) -> Unit)?` | Gateway signals the endpoint is ready |
| `onStreamAvailable` | `((RtcStream) -> Unit)?` | A remote participant begins streaming |
| `onStreamUnavailable` | `((String) -> Unit)?` | A remote participant stops streaming (stream ID passed) |
| `onRemoteDisconnected` | `(() -> Unit)?` | Subscribe ICE disconnected or failed |
| `onLocalAudioLevel` | `((FloatArray) -> Unit)?` | Per-chunk Float32 mic samples (for visualization) |
| `onRemoteAudioLevel` | `((FloatArray) -> Unit)?` | Per-chunk Float32 remote playout samples (for visualization) |
| `onError` | `((Throwable) -> Unit)?` | Session failed unrecoverably (reconnect exhausted, republish failed, or resilience media recovery expired) |

#### Methods

| Method | Description |
|---|---|
| `suspend connect(authParams, options?)` | Opens WebSocket, negotiates dual peer connections |
| `suspend disconnect()` | Tears down all connections and releases resources |
| `suspend publish(audio, alias?)` | Publishes mic audio; returns the local `RtcStream` |
| `suspend unpublish(stream)` | Removes tracks and renegotiates |
| `fun setMicEnabled(enabled)` | Mute or unmute the microphone |
| `fun setSpeakerphoneOn(enabled)` | Route audio to speakerphone or earpiece |
| `fun sendDtmf(tone)` | Send DTMF tones over the publish peer connection |
| `fun getCallStats(prev, completion)` | Async `CallStatsSnapshot` callback |
| `suspend requestOutboundConnection(id, type)` | Dial a phone number, endpoint, or call ID |
| `suspend hangupConnection(endpoint, type)` | Hang up an outbound connection |
| `fun setLogLevel(level)` | Change runtime log verbosity |

#### State

| Property | Type | Description |
|---|---|---|
| `isConnected` | `Boolean` | Whether the SDK has an active signaling session |
| `lastDisconnectDeliveredLeave` | `Boolean` | Under `resilience.enabled == true`, `true` if the most recent `disconnect()` sent `"leave"` and received the server's close `1000` acknowledgement within 2s; always `false` when resilience is disabled |

---

### `RtcAuthParams`

```kotlin
RtcAuthParams(endpointToken: String)
```

A JWT endpoint token issued by the Bandwidth platform. Pass it to `connect()`.

---

### `RtcOptions`

Optional overrides for connection behavior. All fields are optional.

| Field | Type | Default | Description |
|---|---|---|---|
| `websocketUrl` | `String?` | `null` | Override the default BRTC gateway WebSocket URL |
| `iceServers` | `List<PeerConnection.IceServer>?` | `null` | Custom STUN/TURN servers. Uses WebRTC defaults when `null` |
| `iceTransportPolicy` | `PeerConnection.IceTransportsType?` | `null` (all) | Restrict ICE candidate types (e.g. `RELAY` to force TURN) |
| `audioProcessing` | `AudioProcessingOptions` | See below | Audio source, format, and processing configuration |
| `autoAccept` | `Boolean` | `true` | Automatically accept inbound streams |
| `resilience` | `ResilienceOptions` | Disabled (`enabled = false`) | Opt-in ICE resilience, bounded media recovery, and leave delivery tracking |

### `ResilienceOptions`

Nested inside `RtcOptions.resilience`. All options default to upstream behavior (`enabled = false`).

| Field | Type | Default | Description |
|---|---|---|---|
| `enabled` | `Boolean` | `false` | Master switch enabling opt-in ICE resilience and bounded media recovery |
| `continualGathering` | `Boolean` | `true` | Configure WebRTC with `ContinualGatheringPolicy.GATHER_CONTINUALLY` when `enabled` is `true` so new interfaces and NAT rebinds gather candidates without signaling |
| `backupPingIntervalMs` | `Int?` | `5_000` | Configure WebRTC `iceBackupCandidatePairPingInterval` in milliseconds when `enabled` is `true` (`null` leaves WebRTC's default) |
| `mediaRecoveryBudgetMs` | `Long` | `15_000L` | Maximum time in milliseconds either peer connection may stay in ICE `DISCONNECTED`/`FAILED` before terminal teardown runs and fires `onError` once |
| `wsPingIntervalSeconds` | `Long` | `15L` | OkHttp WebSocket keepalive ping interval (and signaling ping-RPC interval when `reconnectOnSignalingLoss` is `true`) in seconds when `enabled` is `true` |
| `reconnectOnSignalingLoss` | `Boolean` | `false` | When `enabled` and this flag are both `true`, abnormal closes (`1006`), server drains (`1001`), and ping-RPC timeouts trigger bounded WebSocket reconnection while keeping `MixingAudioDevice` alive |
| `wsReconnectBudgetMs` | `Long` | `15_000L` | Maximum wall-clock budget in milliseconds for resilient WebSocket reconnect retries before terminal teardown |

When `resilience.enabled` is `true`:

- Active call state (`hasActiveCall`) and media survive transient ICE `DISCONNECTED`/`FAILED` transitions and abnormal WebSocket drops (close code `1006`).
- Immediate `onRemoteDisconnected` callbacks are replaced by per-peer-connection bounded media recovery: if either the publish or subscribe peer connection fails to reach `CONNECTED`/`COMPLETED` within `mediaRecoveryBudgetMs`, the SDK runs single-entry terminal teardown and invokes `onError` once.
- `disconnect()` releases local media immediately before waiting up to 2 seconds for the server's close-frame `1000` acknowledgement, exposing the outcome via `lastDisconnectDeliveredLeave`. If `lastDisconnectDeliveredLeave` is `false`, the application can fall back to ending the call server-side.
- Applications enabling `resilience` should rely on `onError` and `onStreamUnavailable` rather than polling `isConnected` to end active calls, because `isConnected` becomes `false` on a suppressed `1006` while media remains live.
- When `reconnectOnSignalingLoss` is also `true`, the SDK observes default network transitions via `ConnectivityManager` (`ACCESS_NETWORK_STATE`), probes for half-open sockets on network changes using JSON-RPC `ping`, retries signaling within `wsReconnectBudgetMs` while keeping existing media alive until the new session returns fresh SDP offers, resets only the peer connections on the existing `MixingAudioDevice`, republishes retained streams, and notifies `onReconnecting` / `onReconnected`.

### `AudioProcessingOptions`

Nested inside `RtcOptions.audioProcessing`. All fields are optional.

| Field | Type | Default | Description |
|---|---|---|---|
| `enableHardwareAec` | `Boolean` | `false` | Enable hardware acoustic echo cancellation |
| `enableHardwareNoiseSuppressor` | `Boolean` | `false` | Enable hardware noise suppressor |
| `enableSoftwareEchoCancellation` | `Boolean` | `false` | Enable WebRTC software echo cancellation |
| `enableSoftwareNoiseSuppression` | `Boolean` | `false` | Enable WebRTC software noise suppression |
| `enableAutoGainControl` | `Boolean` | `false` | Enable WebRTC automatic gain control |
| `enableHighpassFilter` | `Boolean` | `false` | Enable WebRTC highpass filter |
| `audioSource` | `Int` | `VOICE_COMMUNICATION` | Android `MediaRecorder.AudioSource`. `VOICE_COMMUNICATION` enables hardware AEC and AGC on most devices |
| `audioFormat` | `Int` | `ENCODING_PCM_16BIT` | PCM encoding format (`AudioFormat.ENCODING_*`) |
| `inputSampleRate` | `Int?` | `null` | Recording sample rate in Hz. `null` uses the device default |
| `outputSampleRate` | `Int?` | `null` | Playout sample rate in Hz. `null` uses the device default |
| `useStereoInput` | `Boolean` | `false` | Capture in stereo instead of mono |
| `useStereoOutput` | `Boolean` | `false` | Play back in stereo instead of mono |
| `useLowLatency` | `Boolean` | `false` | Request a low-latency audio path (API 26+). Reduces latency at the cost of higher CPU usage |
| `audioAttributes` | `AudioAttributes?` | `null` | Custom `AudioAttributes` for playback routing (e.g. to target a specific audio usage or content type) |

---

### `RtcStream`

Returned by `publish()` and delivered to `onStreamAvailable`.

| Property | Type | Description |
|---|---|---|
| `streamId` | `String` | Unique stream identifier |
| `mediaTypes` | `List<MediaType>` | `AUDIO`, `VIDEO` |
| `alias` | `String?` | Optional display name set at publish time |
| `mediaStream` | `MediaStream` | Underlying WebRTC `MediaStream` |

---

### `ReadyMetadata`

Delivered to `onReady`.

| Property | Type | Description |
|---|---|---|
| `endpointId` | `String?` | Endpoint identifier assigned by the gateway |
| `deviceId` | `String?` | Device identifier |
| `territory` | `String?` | Geographic territory |
| `region` | `String?` | Region |

---

### `CallStatsSnapshot`

Returned asynchronously by `getCallStats()`. Delta bitrates require passing the previous snapshot.

A field that is not reported yet is `0`, so `0` does not always mean a perfect value. The RTCP fields (`remoteFractionLost`, `remoteJitter`, `rtcpRoundTripTime`) stay `0` until the first receiver report arrives. With several audio streams (e.g. a conference), packet and byte counts are summed, and jitter, loss, RTT and audio level show the highest stream.

| Property | Description |
|---|---|
| `packetsReceived` | Inbound RTP packets received |
| `packetsLost` | Inbound RTP packets lost |
| `bytesReceived` | Inbound bytes received |
| `jitter` | Inbound jitter (seconds) |
| `audioLevel` | Inbound audio level (0.0–1.0 linear amplitude) |
| `packetsSent` | Outbound RTP packets sent |
| `bytesSent` | Outbound bytes sent |
| `roundTripTime` | RTT estimate (seconds) |
| `codec` | Active audio codec name |
| `inboundBitrate` | Derived inbound bitrate (bps) |
| `outboundBitrate` | Derived outbound bitrate (bps) |
| `timestamp` | Snapshot timestamp |
| `publishPeer` | `PeerCallStats` from the peer connection that sends local media |
| `subscribePeer` | `PeerCallStats` from the peer connection that receives remote media |

`PeerCallStats` holds the audio RTP `packetsSent`, `bytesSent`, `packetsReceived` and `bytesReceived` that one peer connection reported. The direction a peer connection does not use is normally `0`. The flat fields above are unchanged.

---

### `BandwidthRTCError`

All SDK errors extend `BandwidthRTCError` (a `sealed class` / `Exception`):

| Subclass | Thrown when |
|---|---|
| `InvalidToken` | Endpoint token is invalid or expired |
| `ConnectionFailed(detail)` | WebSocket or ICE connection could not be established |
| `SignalingError(detail)` | An unexpected signaling protocol error occurred |
| `WebSocketDisconnected` | WebSocket dropped unexpectedly |
| `SdpNegotiationFailed(detail)` | SDP offer/answer exchange failed |
| `MediaAccessDenied` | Microphone or camera permission denied |
| `AlreadyConnected` | `connect()` called while already connected |
| `NotConnected` | `publish()`, `unpublish()`, etc. called before `connect()` |
| `PublishFailed(detail)` | Track negotiation failed during `publish()` |
| `RpcError(code, message)` | The gateway returned a JSON-RPC error response |
| `NotSupported(detail)` | Operation not supported on this platform/version |
| `NoActiveCall` | `hangupConnection()` called with no active call |

---

## Audio Routing

By default, audio is routed to the earpiece (`AudioManager.MODE_IN_COMMUNICATION`). To route to the speakerphone:

```kotlin
brtc.setSpeakerphoneOn(true)
```

Hardware AEC is assumed — software echo cancellation, noise suppression, AGC, and highpass filter are all **disabled** at the WebRTC layer to avoid double-processing.

---

## Audio Level Visualization

The SDK exposes raw PCM samples for waveform rendering:

```kotlin
brtc.onLocalAudioLevel = { samples: FloatArray ->
    // Float32 samples from the mic, normalized 0.0–1.0
    renderWaveform(samples)
}

brtc.onRemoteAudioLevel = { samples: FloatArray ->
    // Float32 samples derived from inbound RTP audio level stat
    renderWaveform(samples)
}
```

---

## Call Control

To place an outbound call to a phone number:

```kotlin
val phoneNumber = "+15551234567"

val result = brtc.requestOutboundConnection(
    id = phoneNumber,
    type = EndpointType.PHONE_NUMBER
)

// Later, to hang up:
brtc.hangupConnection(endpoint = phoneNumber, type = EndpointType.PHONE_NUMBER)
```

`EndpointType` values: `ENDPOINT`, `CALL_ID`, `PHONE_NUMBER`.

---

## Logging

```kotlin
import com.bandwidth.rtc.util.LogLevel

// At construction time
val brtc = BandwidthRTC(context, logLevel = LogLevel.DEBUG)

// Or at runtime
brtc.setLogLevel(LogLevel.TRACE)
```

Log levels: `OFF`, `ERROR`, `WARN` (default), `INFO`, `DEBUG`, `TRACE`.

All log output appears in `logcat` under the tag **`BRTC`**.

### Call stats trace

While connected, a `getCallStats` snapshot is written to the debug log every 5 minutes, and a final one when the session ends. While a call stream is active, a snapshot is also logged every 10 seconds under "In-call stats", with a final one when the call ends. The two traces run independently and may log at the same moment.

### Diagnostics sent to Bandwidth

The SDK sends its own log lines to Bandwidth as `deviceDiagnostics` notifications to help support troubleshoot calls. Every line is included at all levels, whatever log level you configured, and the log level does not change what is sent. Logs are sent in batches every 5 minutes while connected, and the remaining batch is sent when you call `disconnect()`. Up to 5,000 recent lines are kept while the connection is down. Whether Bandwidth stores them is decided per account on the server, so no SDK setting is needed.

---

## Common Pitfalls

- **`RECORD_AUDIO` not granted** — `publish()` succeeds but produces a silent stream with no exception.
- **`connect()` called twice** — throws `BandwidthRTCError.AlreadyConnected`.
- **`publish()` before `connect()`** — throws `BandwidthRTCError.NotConnected`.
- **`publish()` hangs** — `waitForPublishIceConnected()` polls indefinitely. Ensure ICE servers are reachable and `RECORD_AUDIO` is granted.
- **Background coroutine scope** — `connect()` and `publish()` are `suspend` functions; call them from a coroutine with an appropriate lifecycle scope (e.g. `viewModelScope`).

---

## Samples

Sample apps can be found in [Bandwidth-Samples](https://github.com/Bandwidth-Samples).

---

## Compatibility

This SDK follows [SemVer 2.0.0](https://semver.org/#semantic-versioning-200).

---

## Contributing

> **Every PR must bump the `VERSION` file.** CI will fail if you don't.

1. Make your changes on a feature branch.
2. Open `VERSION` at the repo root and increment the version (e.g. `1.0.1` → `1.0.2`). Use patch for bug fixes, minor for new features, major for breaking changes.
3. Open your PR — `build.yml` enforces that the new version is strictly greater than `main`.

See the [versioning section in CLAUDE.md](CLAUDE.md#versioning) for the full release workflow.

### Building

```bash
# Compile the library
./gradlew :bandwidthrtc:assembleDebug
./gradlew :bandwidthrtc:assembleRelease

# Run unit tests
./gradlew :bandwidthrtc:testDebugUnitTest
./gradlew :bandwidthrtc:testReleaseUnitTest
```

Output artifact: `bandwidthrtc/build/outputs/aar/bandwidthrtc-release.aar`

### Running Unit Tests in Android Studio

1. Open the project in Android Studio.
2. In the **Project** panel, navigate to `bandwidthrtc/src/test/`.
3. Right-click any test class and select **Run Tests**.

Or from the terminal:

```bash
./gradlew :bandwidthrtc:testDebugUnitTest
```

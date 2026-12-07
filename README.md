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

        // Called when a remote stream came back through a session recovery: same object, new track
        brtc.onStreamRecovered = { event ->
            Log.d("App", "Remote stream recovered: ${event.streamId}")
        }

        // Called with terminal = true when the session is over, false when it stays up
        brtc.onError = { error ->
            val terminal = (error as? BandwidthRTCError)?.terminal ?: true
            Log.w("App", "BRTC error (terminal=$terminal): ${error.message}")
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
| `onStreamAvailable` | `((RtcStream) -> Unit)?` | A remote participant begins streaming. Can fire at any time, including just after `hangupConnection()`: each stream is a call; present it or hang it up |
| `onStreamUnavailable` | `((String) -> Unit)?` | A remote participant stops streaming (stream ID passed) |
| `onRemoteDisconnected` | `(() -> Unit)?` | Deprecated, no longer called: ICE loss is recovered. Use `onStreamUnavailable` and `onError` |
| `onLocalAudioLevel` | `((FloatArray) -> Unit)?` | Per-chunk Float32 mic samples (for visualization) |
| `onRemoteAudioLevel` | `((FloatArray) -> Unit)?` | Per-chunk Float32 remote playout samples (for visualization) |
| `onError` | `((Throwable) -> Unit)?` | A `BandwidthRTCError` whose `terminal` says whether the session is over (`connect()` could not set it up, it could not be recovered within the recovery window, or a reserved close code 4401/4409 was received) or still up (published streams could not be offered again after a recovery); `errorCode` says which (`CONNECT_FAILED`, `CONNECTION_LOST`, `CONNECTION_CLOSED`, `REPUBLISH_FAILED`) |
| `onStreamRecovered` | `((StreamRecoveredEvent) -> Unit)?` | A remote stream survived a session recovery; its new tracks are in the same `RtcStream` object |
| `onReconnecting` | `(() -> Unit)?` | A lost connection started a recovery (once per loss); calls stay up, actions fail with `NotConnected` until `onReconnected` |
| `onReconnected` | `(() -> Unit)?` | The recovery completed (also when no call came back); after its `onStreamUnavailable`/`onStreamRecovered` calls. A failed recovery ends with `onError` instead |

### Session recovery

Any loss of the gateway connection the application did not ask for (a close with any code other
than 4401/4409, a socket that died or errored with no close frame, a ping with no reply, no gateway
heartbeat for `RtcOptions.heartbeatTimeoutMs` after the first one, a peer connection that failed, or
a new default network becoming available) starts a recovery instead of ending the session:

- `connect()` returns once the gateway's first `ready` has arrived, after `onReady`, as in the
  JavaScript SDK. That is later than in earlier releases, which returned when the setup request was
  answered. The session is up from that answer: `isConnected` reads true and actions work while
  `connect()` waits for the `ready`, with no time limit. `disconnect()` before `connect()` has
  returned makes it throw `NotConnected`.
- A `connect()` that cannot set the session up (the socket refused or lost before the gateway's
  reply to the setup request, or the setup answered with an error) throws its error with
  `errorCode = CONNECT_FAILED` and `terminal = true`, and the app gets the same error in `onError`.
  Not when `connect()` is called while connected (`AlreadyConnected`), or abandoned with
  `disconnect()`.
- Inside `connect()`: a loss before the gateway's reply to the setup request fails `connect()` once,
  with no recovery. A loss after that reply and before the `ready` is a recovery like any other:
  `connect()` returns once it has completed and throws if it fails (the same error the app gets in
  `onError`). A close with 4401 or 4409 there ends the session at once: one terminal `onError`, and
  `connect()` throws that error. The app gets `onReconnecting`, and `onReconnected` once the
  recovery completes, while `connect()` is still waiting for that recovery.

- One attempt at a time, with the same `uniqueId` and `recover=<N>` on the URL, and `recoverSession`
  as the first request. N counts every recovery connect of the session and never restarts within
  it. New attempts start for `RtcOptions.recoveryWindowMs` (default 60 s, measured on elapsed real
  time, so time the app spent suspended counts), with `RtcOptions.recoveryAttemptIntervalMs`
  (default 1 s) between a failed attempt and the next: at most 60 attempts with the defaults. Every
  failure is a failed attempt: no socket, a refusal before the upgrade (403, 409, 503), a lost
  connection, and a refused `recoverSession` (`recovered: false` or an error reply). The one
  exception is a gateway from before session recovery, which answers `recoverSession` with
  method-not-found: the SDK sets that same connection up as a first connect would, and for the
  app it is a recovery that brought no call back. The `uniqueId` never changes for the life of the
  instance.
- The peer connections are rebuilt, and an attempt is complete once both are connected; the media
  factory, the audio device and the captured microphone tracks are kept. The old subscribing
  connection keeps playing until the new one has delivered its tracks. A remote stream that
  survives keeps its `RtcStream` object, whose new track is attached before the old one is removed,
  and gets one `onStreamRecovered`, never a second `onStreamAvailable`. A stream whose call ended
  during the outage gets `onStreamUnavailable`. `onReady` fires once per session, at the first
  gateway ready on whichever connection brings it, so it does not fire again after a recovery (it
  comes from the recovery connection only if the first connection was lost before its ready). A gateway that found
  no call to bring back sets the session up afresh and answers with no surviving streams: each call
  stream then gets `onStreamUnavailable` and the session goes on.
- Nothing is queued during a recovery. From the loss until the recovery is complete, `isConnected`
  reads false and `hangupConnection`, `acceptStream`, `declineStream`, `publish` and
  `requestOutboundConnection` fail at once with `NotConnected`; they are never sent, then or after
  the recovery. `sendDtmf` plays nothing and logs a warning. Call again after `onStreamRecovered`:
  if the user ended a call while the SDK was recovering, hang it up again then, since the call
  itself survived. `unpublish` releases the stream's media at once. `disconnect()` returns at once and leaves once the session is back. `connect()`
  starts nothing new: it returns when the session is back and throws if it ends.
- An action already in flight when the connection is lost (one whose request has not gone out yet,
  such as a `publish` still waiting for the publishing connection) fails and is never sent later,
  also when its wait outlasts the reconnection: it never goes out on the reconnection's connection.
  A `publish` refused this way throws an SDK error and leaves nothing published: `NotConnected`,
  or `PublishFailed` with a message saying what happened when the connection it was adding its
  track to closed under it ("Publish failed: The publishing peer connection was closed: ..."). The
  same holds at `disconnect()`: a `publish` still in progress when `disconnect()` releases the media
  throws `PublishFailed` naming the step that met the released media ("Publish failed: The media
  was released while publishing: ...", or "Publish failed: Peer connection manager has been
  cleaned up"). Both are intended: the message tells the app why its publish ended. After a lost
  connection the recovery neither presents nor republishes the stream; to try again, call `publish` at
  `onReconnected`, not at `onReady`: the session's first `ready` can arrive on the reconnection
  shortly before `onReconnected`, while actions are still refused. The one exception: a `publish`
  whose offer had already been sent when the connection was lost, and whose answer was lost with
  it, is kept. The recovery presents and publishes its stream again with the others, and `publish`
  returns that stream once the recovery has completed. It fails once instead, and its media is
  released: with the terminal error if the session ends for good, with `NotConnected` on
  `disconnect()` or if the stream is unpublished meanwhile, or with the republish error if the
  session came back but the stream could not be offered again. `unpublish` always succeeds locally: the
  stream's media is released at once, and one in flight across a loss returns normally with
  nothing sent.
- If the window ends with the session not recovered, each call stream gets `onStreamUnavailable`,
  then `onError` fires once with `terminal = true` and the last attempt's error. Nothing else
  follows: the SDK never connects as a new device. An attempt whose socket is open when the window
  ends is allowed to finish; one whose socket has not opened is abandoned. If published streams
  cannot be offered again once the session is back, `onError` fires with `terminal = false` and
  the session stays up.
- Once the app has called `disconnect()`, it hears nothing more about that session: no
  `onStreamUnavailable`, `onStreamRecovered` or `onStreamAvailable`, and no `onError`. This holds
  whether `disconnect()` was called during a recovery, while the streams were offered again, or
  from inside one of the session's own callbacks; the callback in progress finishes and none
  follows it. The session's `RtcStream` objects are released without a callback.

**Callback threads.** Callbacks are called on an SDK thread, never switched to the main thread:
post to it yourself for UI work. Outside a recovery, `onStreamAvailable` and `onStreamUnavailable`
are called on the WebRTC thread that reports the peer connection's tracks. A recovery's callbacks
(`onReconnecting`; the `onStreamUnavailable` and `onStreamRecovered` calls of its completion;
`onReconnected`; the `onStreamAvailable` of a call offered during it; and, when it fails, each
`onStreamUnavailable` and then `onError`) are called one after the other on one of the SDK's
background threads (a coroutine on `Dispatchers.IO`), not on the thread that reported the lost
connection. A connected session that the gateway closes with 4401 or 4409 ends on the thread that
delivered the close: each `onStreamUnavailable` and then `onError` are called there. Callbacks come
in the order the events happened: every `onStreamUnavailable` of a session that ended comes before
its `onError`. `disconnect()` marks the session left before anything else, and no callback of the
session starts after that. It is a suspend function: one launched from a callback without being
waited for takes effect when it runs, so callbacks already under way, such as the rest of a
recovery's completion, may be delivered first. Calls made from callbacks after a recovery, or from
the terminal `onError`, do not wait on it; `disconnect()` never does.

**Two orders not guaranteed.**
- A connection lost at the very instant the gateway's reply to the setup request arrives, before
  `connect()` has taken that reply, counts as lost before the reply: `connect()` fails once, with no
  recovery, and the app can call `connect()` again.
- If the connection is lost again while a completed recovery is still delivering its callbacks, the
  new recovery's `onReconnecting` is not ordered against the completed one's `onReconnected`: it can
  arrive before it.

#### Methods

| Method | Description |
|---|---|
| `suspend connect(authParams, options?)` | Opens WebSocket, negotiates dual peer connections; returns at the gateway's first `ready` |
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
| `isConnected` | `Boolean` | Whether the SDK has an active session |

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

A stream object delivered to `onStreamAvailable` is for reading its tracks (to play, mute or
measure them), not for adding to another peer connection of your own: its tracks are not attached
to it inside the media library, so a peer connection given that object receives no tracks.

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
| `PublishFailed(detail)` | Track negotiation failed during `publish()`, or its media was closed or released under it (a lost connection, `disconnect()`); `detail` says which |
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

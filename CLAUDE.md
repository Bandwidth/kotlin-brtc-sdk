# CLAUDE.md — Bandwidth RTC Android SDK

Context file for AI assistants working in this repository.

---

## What this repo is

An Android library SDK (`bandwidthrtc-release.aar`) that lets Android apps join Bandwidth RTC sessions. It handles WebSocket signaling, WebRTC peer connection management, and audio I/O. The public API surface is intentionally small — apps call `connect`, `publish`, `unpublish`, and respond to callbacks.

---

## Project layout

```
kotlin-brtc-sdk/
├── VERSION                             # Semver string — the sole version source of truth
├── build.gradle.kts                    # Root: plugin version declarations only
├── settings.gradle.kts                 # Single module :bandwidthrtc
├── bandwidthrtc/
│   ├── build.gradle.kts                # Module build; reads version from VERSION file
│   └── src/main/kotlin/com/bandwidth/rtc/
│       ├── BandwidthRTC.kt             # Public API entry point
│       ├── media/
│       │   └── MixingAudioDevice.kt    # JavaAudioDeviceModule wrapper; audio routing + PCM tap
│       ├── recovery/
│       │   └── Recovery.kt             # Session recovery's state types; BandwidthRTC runs the recovery
│       ├── signaling/
│       │   ├── SignalingClient.kt      # JSON-RPC 2.0 over WebSocket
│       │   ├── SignalingClientInterface.kt
│       │   ├── OkHttpWebSocket.kt      # OkHttp3 WebSocket implementation
│       │   ├── WebSocketInterface.kt   # Internal interface + event listener
│       │   └── rpc/                    # Request/response/notification message types
│       ├── types/                      # Data classes, enums, sealed error class
│       ├── util/
│       │   └── Logger.kt               # android.util.Log wrapper; tag = "BRTC"
│       └── webrtc/
│           ├── PeerConnectionManager.kt
│           └── PeerConnectionManagerInterface.kt
└── .github/workflows/
    ├── build.yml                       # Every push: VERSION bump check + build + test
    ├── draft_release.yml               # Merge to main: create draft GitHub release
    └── release_publish.yml             # Publish release: build + attach .aar
```

---

## Architecture

```
BandwidthRTC (public API)
  ├── SignalingClient  ──>  OkHttpWebSocket  ──>  Bandwidth Gateway (WSS)
  │     JSON-RPC 2.0 — coroutine-suspended calls + server push notifications
  ├── PeerConnectionManager
  │     ├── publishingPC   (send-only, Unified Plan, MAXBUNDLE)
  │     └── subscribingPC  (receive-only, server-driven renegotiation)
  └── MixingAudioDevice
        JavaAudioDeviceModule — mic PCM tap → onLocalAudioLevel callback
```

### Signaling flow

1. `connect()` opens WebSocket to the gateway, calls `setMediaPreferences` RPC which returns a pair of SDP offers (publish + subscribe).
2. SDK answers both offers through `PeerConnectionManager`.
3. Server pushes `sdpOffer` notifications for renegotiation (new streams joining); SDK answers each via `handleSubscribeSdpOffer`.
4. `publish()` waits for publish ICE to connect, adds audio tracks, then client-initiates offer/answer via `createPublishOffer` → `offerSdp` RPC → `applyPublishAnswer`.
5. A lost connection (any close the app did not ask for, or a default-network change from `net/NetworkChangeMonitor`) goes to `BandwidthRTC.onConnectionLost`, the single entry point of session recovery. `sessionState` (IDLE, CONNECTING, CONNECTED, RECOVERING, CLOSED) is the only lifecycle state; `isConnected` reads it. Recovery reconnects with `recover=N` (counted over the whole session) and `recoverSession`, rebuilds the peer connections (`closePeerConnections(retainSubscribing = true)` keeps the factory and local tracks, and keeps the old subscribing connection playing until `closeRetiredSubscribing` once the new one has delivered its tracks), republishes, and retries every `recoveryAttemptIntervalMs` for `recoveryWindowMs` (default 60 s) with the same `uniqueId`, which never changes for the life of the instance (there is no fresh connection). When the window ends the call streams are reported ended and the session ends with one terminal error. A refused `recoverSession` is a failed attempt (`recoveryRefused()` decides it), except method-not-found (-32601) from a gateway without recovery, which gets an ordinary `setMediaPreferences` setup on the same socket (R-43). Nothing is queued during a recovery: an app action fails at once with `NotConnected` (`rejectWhileRecovering`), DTMF is dropped and logged; `RecoveryOutcome` (RECOVERED, FAILED) settles only a `connect()` made during it (R-71). Timers that must survive a suspended process (the window, the heartbeat watchdog) run on `clock` (elapsed real time). Recovery callbacks are invoked inline, in event order, after `finishRecovery` where possible so a handler that waits on an SDK call is not waiting on the recovery itself.

### Peer connections

- **Two PCs**: `publishingPC` (send-only) and `subscribingPC` (receive-only).
- Both use Unified Plan SDP semantics, `MAXBUNDLE` bundle policy, RTCP-MUX required.
- No ICE trickle — all candidates are bundled in the SDP.
- `publishIceConnected` flag is set on `CONNECTED` or `COMPLETED`; `waitForPublishIceConnected()` polls at 50ms.
- Subscribe PC tracks `subscribeSdpRevision`; stale offers (revision ≤ current, after the first) are rejected.

### Data channels

`__heartbeat__` and `__diagnostics__` are created server-side (in SDP) and received via `onDataChannel`. Heartbeat responds to `PING` messages with `PONG` automatically.

### Audio

- All WebRTC software audio processing (echo cancellation, noise suppression, AGC, highpass filter) is **disabled by default** via `AudioProcessingOptions`. Callers opt in explicitly.
- Hardware AEC/NS are also opt-in via `AudioProcessingOptions.enableHardwareAec` / `enableHardwareNoiseSuppressor`. The default `audioSource` (`VOICE_COMMUNICATION`) enables OS-level AEC on most devices independently of these flags.
- `MixingAudioDevice` wraps `JavaAudioDeviceModule`. It taps raw 16-bit PCM from the mic and normalizes to `FloatArray` for `onLocalAudioLevel`.
- Speaker routing: `setCommunicationDevice` on API ≥ 31, deprecated `isSpeakerphoneOn` setter below that.
- `AudioProcessingOptions` is passed through `RtcOptions.audioProcessing` to `MixingAudioDevice` and `PeerConnectionManager` at `connect()` time; it cannot be changed mid-call.

---

## Public API — `BandwidthRTC`

| Member | Type | Description |
|--------|------|-------------|
| `onStreamAvailable` | `((RtcStream) -> Unit)?` | Remote stream added |
| `onStreamUnavailable` | `((String) -> Unit)?` | Remote stream removed (stream ID) |
| `onReady` | `((ReadyMetadata) -> Unit)?` | Platform ready; carries `endpointId`, `deviceId`, etc. |
| `onRemoteDisconnected` | `(() -> Unit)?` | Deprecated, no longer called: ICE loss is recovered |
| `onLocalAudioLevel` | `((FloatArray) -> Unit)?` | PCM level samples from mic |
| `onRemoteAudioLevel` | `((FloatArray) -> Unit)?` | PCM level samples from remote audio |
| `onError` | `((Throwable) -> Unit)?` | A `BandwidthRTCError` whose `terminal` says whether the session is over (`connect()` could not set it up, it could not be recovered within the recovery window, or a reserved close code 4401/4409 was received) or still up (published streams could not be offered again after a recovery); `errorCode` says which (`CONNECT_FAILED`, `CONNECTION_LOST`, `CONNECTION_CLOSED`, `REPUBLISH_FAILED`) |
| `onStreamRecovered` | `((StreamRecoveredEvent) -> Unit)?` | A remote stream survived a session recovery; its new tracks are in the same `RtcStream` object |
| `onReconnecting` | `(() -> Unit)?` | A lost connection started a recovery (once per loss); calls stay up, actions fail with `NotConnected` until `onReconnected` |
| `onReconnected` | `(() -> Unit)?` | The recovery completed (also when no call came back); after its `onStreamUnavailable`/`onStreamRecovered` calls. A failed recovery ends with `onError` instead |
| `isConnected` | `Boolean` | Current session state |
| `connect(authParams, options?)` | `suspend` | Opens WebSocket + sets up dual PCs |
| `disconnect()` | `suspend` | Tears down everything |
| `publish(audio, alias?)` | `suspend` | Publishes mic audio; returns `RtcStream` |
| `unpublish(stream)` | `suspend` | Removes tracks and renegotiates |
| `setMicEnabled(enabled)` | fun | Mute/unmute mic |
| `setSpeakerphoneOn(enabled)` | fun | Route audio to speaker or earpiece |
| `sendDtmf(tone)` | fun | DTMF via publish PC's audio sender |
| `getCallStats(prev, completion)` | fun | Async `CallStatsSnapshot` callback |
| `requestOutboundConnection(id, type)` | `suspend` | Dial a phone/endpoint |
| `hangupConnection(endpoint, type)` | `suspend` | Hang up a connection |
| `setLogLevel(level)` | fun | Runtime log verbosity |

`RtcOptions` lets callers override the WebSocket URL, ICE servers, ICE transport policy, and audio processing behavior via `AudioProcessingOptions`.

---

## Key types

| Type | Location | Notes |
|------|----------|-------|
| `BandwidthRTCError` | `types/` | `sealed class` — all SDK errors extend this |
| `RtcAuthParams` | `types/` | Just `endpointToken: String` |
| `RtcOptions` | `types/` | Optional overrides for URL, ICE, transport policy, and `audioProcessing` |
| `AudioProcessingOptions` | `types/` | Hardware/software AEC, NS, AGC, highpass filter; audio source, format, sample rates, stereo, low-latency, custom `AudioAttributes` |
| `RtcStream` | `types/` | Wraps `MediaStream`; exposes `streamId`, `mediaTypes`, `alias` |
| `ReadyMetadata` | `types/` | `endpointId`, `deviceId`, `territory`, `region` |
| `CallStatsSnapshot` | `types/` | Packet/byte/jitter/bitrate/RTT/codec snapshot |
| `StreamMetadata` | `types/` | Per-stream metadata from server: `endpointId`, `alias`, `mediaTypes` |
| `MediaType` | `types/` | `AUDIO`, `VIDEO` |
| `EndpointType` | `types/` | `ENDPOINT`, `CALL_ID`, `PHONE_NUMBER` |
| `PeerConnectionType` | `types/` | `PUBLISH`, `SUBSCRIBE` — internal only |

---

## Versioning

The `VERSION` file at the repo root is the **only source of truth** for the version. Gradle reads it at build time:

```kotlin
// bandwidthrtc/build.gradle.kts
version = rootProject.file("VERSION").readText().trim()
```

**Workflow:**

1. Bump `VERSION` on your feature branch (e.g. `1.0.0` → `1.0.1`)
2. Push — CI fails if `VERSION` is not strictly higher than `main`'s
3. Merge PR → CI creates a draft GitHub release tagged `v{VERSION}`
4. Review and publish the release → CI builds the AAR and attaches it as `BandwidthRTC-{VERSION}.aar`

Never hardcode version strings anywhere else in the codebase.

---

## Build commands

```bash
# Compile the library
./gradlew :bandwidthrtc:assembleDebug
./gradlew :bandwidthrtc:assembleRelease

# Run unit tests
./gradlew :bandwidthrtc:testDebugUnitTest
./gradlew :bandwidthrtc:testReleaseUnitTest

# Check for dependency/configuration issues
./gradlew :bandwidthrtc:dependencies
```

**Output artifact:** `bandwidthrtc/build/outputs/aar/bandwidthrtc-release.aar`

---

## Dependencies

| Dependency | Version | Scope |
|------------|---------|-------|
| `kotlinx-coroutines-core` | 1.7.3 | `implementation` |
| `kotlinx-coroutines-android` | 1.7.3 | `implementation` |
| `kotlinx-serialization-json` | 1.6.2 | `implementation` |
| `okhttp3:okhttp` | 4.12.0 | `implementation` |
| `stream-webrtc-android` | 1.3.7 | `api` (re-exported) |
| `junit` | 4.13.2 | `testImplementation` |
| `mockk` | 1.13.8 | `testImplementation` |
| `kotlinx-coroutines-test` | 1.7.3 | `testImplementation` |

`stream-webrtc-android` is exposed as `api` because consumers reference WebRTC types (e.g. `PeerConnection.IceConnectionState`, `MediaStream`).

---

## Toolchain

| Tool | Version |
|------|---------|
| Gradle | 9.0.0 |
| AGP | 8.7.3 |
| Kotlin | 2.0.21 |
| JVM target | 17 |
| `compileSdk` | 34 |
| `minSdk` | 24 (Android 7.0) |

---

## Testing approach

Unit tests live in `bandwidthrtc/src/test/`. The test suite uses:

- **MockK** for mocking WebRTC classes (`PeerConnectionFactory`, `PeerConnection`, `MediaStream`, etc.)
- `mockkStatic` to intercept `PeerConnectionFactory.initialize()` and `PeerConnectionFactory.builder()` so no real native library is loaded
- `testOptions { unitTests.isReturnDefaultValues = true }` so unmocked Android framework calls return safe defaults
- `runTest` from `kotlinx-coroutines-test` for `suspend` function tests

`PeerConnectionManagerInterface` is the seam used to inject a mock into `BandwidthRTC` in tests, avoiding real WebRTC initialization.

---

## Logging

```kotlin
Logger.setLevel(LogLevel.DEBUG)  // OFF, ERROR, WARN, INFO, DEBUG, TRACE
Logger.logCallerInfo = true      // Prepends [ClassName.method] to each message
```

Tag in `logcat`: **`BRTC`**

---

## Android permissions (declared in the library manifest)

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
```

`RECORD_AUDIO` is a dangerous permission — consuming apps must request it at runtime before calling `publish()`.

---

## Gateway

Default WebSocket URL (defined in `SignalingClient.kt`):
```
wss://gateway.pv.prod.global.aws.bandwidth.com/prod/gateway-service/api/v1/endpoints
```

Override via `RtcOptions.websocketUrl`. The client appends query params:
`?client=android&sdkVersion=0.1.0&uniqueId={uuid}&endpointToken={token}`

---

## Common pitfalls

- **`RECORD_AUDIO` not granted** — `publish()` will succeed at the WebRTC layer but produce a silent stream; no exception is thrown. Check permission before publishing.
- **Calling `publish()` before `connect()`** — throws `BandwidthRTCError.NotConnected`.
- **Calling `connect()` twice** — throws `BandwidthRTCError.AlreadyConnected`.
- **Modifying `VERSION` without bumping it** — CI will block the PR build with an error showing the minimum required version.
- **Dual PC ICE** — `waitForPublishIceConnected()` polls indefinitely; if the publish PC never reaches `CONNECTED`/`COMPLETED`, `publish()` will hang. Ensure ICE servers are reachable and `RECORD_AUDIO` permission is granted.

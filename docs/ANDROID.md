# Android/Wear OS integration

The application remains Java/Android Views with its original package, name, audio resources and default peer port 5555. `MainActivity` holds the views, the lifecycle and the sensor opt-in. `PeerConnection` owns the one connection to a peer: it builds the transport for the chosen mode, owns its threads, and reports status text and incoming messages on the main thread. It has no Android types, so `PeerConnectionChecks` runs it on the JVM against real loopback sockets. There is no `StrictMode.permitAll`, no recursive reconnect loop, and no background service.

## Explicit modes

- **Legacy TCP:** UTF-8 newline framing. The OK action preserves the local Wi-Fi IPv4 address plus ` is OK`; unavailable/restricted Wi-Fi information falls back to `0.0.0.0`. This address is payload compatibility, not authenticated identity.
- **Versioned TCP with TLS:** platform trust store and hostname verification, versioned peer controls. Self-signed development servers are not automatically trusted. A compatible provisioned peer is required; the app does not install a CA or bypass validation.
- **Lab UDP:** versioned best-effort session, no encryption or authentication.
- **Continuous adaptive TCP ↔ UDP:** `AdaptiveRuntime` keeps a validated session on one protocol, measures both with echo probes, and hands over when the other is clearly better. Messages sent during a handover use the previous protocol until the peer has validated the new one. After a lost connection it reconnects within a bounded number of attempts, as a new session, and never resends a message whose fate is unknown.
- **Secure adaptive TCP:** enter two hosts and ports. Both candidates use authenticated TLS and ordered delivery. See [runtime bounds and recovery](RUNTIME.md).

- **Secure WebSocket** uses one binary CMW1 envelope per message at `/cmw1`.
- **Paired UDP** uses the [TLS approval and DTLS flow](SECURE-TRANSPORTS.md). One encrypted
  pairing is retained. The watch can reconnect, replace it or forget it.

Incoming messages, session status, default network availability, certificate expiry and
sensor state have separate views. A new connection resets the last message. Runtime
updates leave it visible. The expiry notice changes within 30 days of expiration.

The OK sound means that the message was handed to the network, not that the peer received it. A message that could not be sent is reported as `Send failed` with the reason.

Every cleartext mode requires the unchecked-by-default lab consent control. Switching mode or withdrawing consent disconnects, including while connection setup is in progress. Returning from the background requires an explicit connection action. Sensor capture is separately opt-in.

All versioned transports require a cooperating receiver speaking `WIRE.md` and sharing logical session state. The app defaults to port 5555 for both TCP and UDP. The bundled JVM demo binds ephemeral loopback ports for safe tests and cannot be reached from a physical watch. A LAN deployment needs an explicitly authorized receiver and credential/network provisioning; no public listener is installed by this work.

## Lifecycle and sensor bounds

`PeerConnection` gives each connection a bounded three-thread executor; the adapters own their reader threads. Its callbacks arrive through the main Handler, and those of an ended connection are dropped; default-network callbacks use the Handler overload and report network availability separately from peer validation. This overload is documented in the [Android ConnectivityManager reference](https://developer.android.com/reference/android/net/ConnectivityManager).

The accelerometer sampler copies events, retains only the newest pending sample, and applies a timestamp-based maximum 10 Hz delivery rate (the registration interval alone is only a hint). The Activity also coalesces samples into one pending UI task. Stop/start generations prevent stale samples from crossing lifecycle boundaries. Samples contain sensor monotonic timestamp, type, three values and `m/s^2`, serialized as `SENSOR/1,...` text inside the selected message format. They are not persisted, and local send completion is not peer delivery acknowledgement.

`onPause` stops sampling, closes transports, shuts down worker executors and pauses audio. `onStop` unregisters network callbacks. `onDestroy` releases sensor and media resources. There is no wake lock or permanent screen-on request. The optional accelerometer is discovered at runtime; unavailable hardware is reported. The [Android sensor guide](https://developer.android.com/develop/sensors-and-location/sensors/sensors_overview) describes sensor availability, sample-rate hints and unregistering listeners.

## SDK levels

The app compiles against SDK 36 and targets 35, which Google Play has required of Wear OS apps since 31 August 2026 ([policy](https://support.google.com/googleplay/android-developer/answer/11926878)). Raising the target further changes behavior:

- **36:** Wear OS 6 keeps an app running after the screen dims ([always-on apps](https://developer.android.com/training/wearables/always-on)), so `onPause` would no longer end streaming and sensor sampling with the wrist down.
- **37:** local sockets need the `ACCESS_LOCAL_NETWORK` permission; see `PROTOCOLS.md`.

## Verification

On 2026-12-23 the app was run by hand on Wear OS emulators, against receivers on the host machine.

Round screen, Wear OS 3 (Android 11):

- All four modes in that build connected and delivered the OK message. The UDP, adaptive and TLS sessions also received its echo.
- A TLS server with an untrusted certificate was refused. The same server was accepted once its test CA had been added to the emulator.
- When the peer reset the connection, the screen showed the reason. OK was then refused, without its sound.
- The accelerometer sent 10 samples per second over UDP, and their echoes were not shown as messages.
- Opening another app closed every connection, and returning showed that streaming had been paused.

Square screen, Wear OS 5.1 (Android 15), where the rules for target SDK 35 apply:

- Connecting without a network showed the failure. With one, legacy mode delivered the OK message and displayed a line from the server.
- Turning the screen off closed the connection. With the always-on display enabled, dimming paused and stopped the activity as well.

Not verified: a physical watch, battery use, real radio changes such as Wi-Fi to Bluetooth, a protocol handover on Android, activity recreation, and Wear OS 6. The emulators ran without hardware acceleration, so their timings say nothing about a watch.

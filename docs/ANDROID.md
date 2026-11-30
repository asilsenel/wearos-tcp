# Android/Wear OS integration

The application remains Java/Android Views with its original package, name, audio resources and default peer port 5555. `MainActivity` uses the portable adapters and production `SessionManager`; the historical `TcpClient` source is retained for baseline reference but is no longer instantiated. There is no `StrictMode.permitAll` in the active Activity path, no recursive reconnect loop, and no background service.

## Explicit modes

- **Legacy TCP:** UTF-8 newline framing. The OK action preserves the local Wi-Fi IPv4 address plus ` is OK`; unavailable/restricted Wi-Fi information falls back to `0.0.0.0`. This address is payload compatibility, not authenticated identity.
- **Versioned TCP with TLS:** platform trust store and hostname verification, versioned peer controls. Self-signed development servers are not automatically trusted. A compatible provisioned peer is required; the app does not install a CA or bypass validation.
- **Lab UDP:** versioned best-effort session, no encryption or authentication.
- **TCP/UDP lab evaluation:** three actual TCP echo probes, an explicit validated UDP handover, three UDP probes, and an eligibility/quality evaluation. Retired TCP is excluded from selection despite its historical measurements; only a live route with completed peer validation is eligible. This is a bounded handover experiment, not a working continuous adaptive app controller or concurrent prepared-route selection. A future monitor must prepare and validate alternate candidates before enabling ongoing preference/fault-driven switching. The portable selector's multi-candidate behavior is covered separately by deterministic JVM tests.

Every cleartext mode requires the unchecked-by-default lab consent control. Switching mode or withdrawing consent disconnects, including while connection setup is in progress. Returning from the background requires an explicit connection action. Sensor capture is separately opt-in.

Both versioned protocols require a cooperating receiver speaking `WIRE.md` and sharing logical session state. The app uses port 5555 for both TCP and UDP. The bundled JVM demo binds ephemeral loopback ports for safe tests and cannot be reached from a physical watch. A LAN deployment needs an explicitly authorized receiver and credential/network provisioning; no public listener is installed by this work.

## Lifecycle and sensor bounds

Network I/O uses a bounded three-thread executor and adapter-owned readers. UI/session callbacks use the main Handler; default-network callbacks use the Handler overload and report network availability separately from peer validation. This overload is documented in the [Android ConnectivityManager reference](https://developer.android.com/reference/android/net/ConnectivityManager).

The accelerometer sampler copies events, retains only the newest pending sample, and applies a timestamp-based maximum 10 Hz delivery rate (the registration interval alone is only a hint). The Activity also coalesces samples into one pending UI task. Stop/start generations prevent stale samples from crossing lifecycle boundaries. Samples contain sensor monotonic timestamp, type, three values and `m/s^2`, serialized as `SENSOR/1,...` text inside the selected message format. They are not persisted, and local send completion is not peer delivery acknowledgement.

`onPause` stops sampling, closes transports, shuts down worker executors and pauses audio. `onStop` unregisters network callbacks. `onDestroy` releases sensor and media resources. There is no wake lock or permanent screen-on request. The optional accelerometer is discovered at runtime; unavailable hardware is reported. The [Android sensor guide](https://developer.android.com/develop/sensors-and-location/sensors/sensors_overview) describes sensor availability, sample-rate hints and unregistering listeners.

## Verification boundary

XML syntax and Java resource references were checked. Portable configuration checks do not exercise Android lifecycle, sensors, permissions, audio or rendering. Full APK compilation is blocked by the absent Android SDK; no emulator or physical watch was used. Before release, compile/lint with SDK 33, run pause/resume/recreation/consent race tests, verify TLS trust on device, inspect round/square layouts and measure actual power/network behavior. The existing target SDK 30 is preserved, not certified as meeting current distribution requirements.

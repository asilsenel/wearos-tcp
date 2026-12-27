# Communication core contracts (D3)

Dependency-free Java 8 contracts for Android/JVM consumers live in `communication/src/main/java/dev/wearos/communication`. The original D3 contract milestone preceded transport implementation; current implementations include TCP/TLS, WSS, UDP, paired DTLS, SessionManager and AdaptiveRuntime.

## API

- `ProtocolAdapter`: `configure(CommunicationConfiguration)`, `connect(Endpoint, Listener, Completion)`, `send(MessageEnvelope, Completion)`, `disconnect(Completion)`, `state()`, `capabilities()`, `close()`.
- `CommunicationConfiguration`: explicit `WireMode` (`LEGACY_TCP_NEWLINE`, `VERSIONED_TCP`, `UDP_ENVELOPE`, `VERSIONED_WEBSOCKET`, `DTLS_ENVELOPE`), requested `SecurityMode`, delivery, message bound and queue message/byte bounds.
- `ProtocolCapabilities`: adapter-reported implemented guarantees. Authenticated encryption may be reported only after the transport handshake succeeds; a requested security mode is not evidence of security.
- `MessageEnvelope`: immutable version 1 envelope with session/message IDs, sequence, monotonic creation time and defensively copied bytes. Legacy newline encoding is separate and does not gain envelope semantics.
- `CommunicationPolicy`: hard security, delivery and migration eligibility; `secureDefault()` requires authenticated encryption and disallows insecure modes.
- `NetworkQualitySnapshot`, `SelectionDecision`, `CommunicationError`, `MonotonicClock`: immutable measurements, explainable eligibility/score, stable failure category, and injectable monotonic-time source.
- `PeerValidator`: target validation callback contract. A switching implementation must complete peer hello, nonce-bound probe/echo, and session acknowledgement before changing the active route.

All adapter callbacks may run on adapter-owned threads and must not block. Implementations serialize lifecycle transitions, bound queues, complete each accepted operation exactly once, cancel I/O on `disconnect()`, and make `close()` terminal and idempotent. Callers marshal callbacks to their own UI/serial executor.

## Wire, security, and delivery invariants

`LEGACY_TCP_NEWLINE` preserves the existing UTF-8 text plus newline wire convention. It is session-non-migratable: never transfer its live session transparently to UDP or versioned TCP. A new connection requires application-level restart/reconciliation.

`VERSIONED_TCP` carries versioned envelopes. Authenticated encryption requires the platform trust store and standard `SSLSocket`, with endpoint identification algorithm `HTTPS`; trust or hostname failure is terminal. Test-only trust injection must not be exposed as production configuration. Plain TCP is explicitly insecure lab/LAN configuration and fails `secureDefault()` eligibility. Requested configuration never itself proves encryption; the adapter reports the actual established transport capability.

`UDP_ENVELOPE` is explicitly insecure under this contract and its configured datagram bound is at most 1200 bytes including framing. Only best-effort, unordered delivery is available. The contract does not permit fragmentation, reliable delivery, or ordering claims. Secure policy rejects it. `DTLS_ENVELOPE` is a separate authenticated, unordered mode capped at 1024 encoded CMW1 bytes.

Every message and queue has a positive explicit bound. `MessageEnvelope.maxEncodedBytes` includes the eventual complete serialized frame; the adapter must enforce it after encoding, including every header and framing byte. The model also rejects a minimum-size estimate that already exceeds the bound. Unknown quality measurements use `NaN`. Monotonic timestamps may be any `long` value; elapsed time is measured only with the injected monotonic clock, never wall time. Security, peer validation, required delivery, and migration compatibility are hard eligibility constraints checked before ranking. Capabilities describe implementation facts, not requested configuration.

Before selecting or switching a target, validate peer hello, nonce-bound probe/echo, then session acknowledgement. DNS resolution or socket connection alone is insufficient. Java `InetAddress` resolution can block without a dependable cancellation bound; adapters must perform resolution off UI/caller threads under an explicit timeout strategy. Where no cancellable resolver is available, UI endpoints should be literal IP addresses. Legacy TCP cannot migrate transparently to UDP; versioned sessions still require acknowledged peer/session state before handover. No zero-downtime guarantee is made.

## Worker integration

Adapter workers own sockets, framing, TLS handshake and cleanup. Measurement workers produce `NetworkQualitySnapshot` values and label unavailable metrics `NaN`. Selection workers reject security, delivery, peer, size, and migration mismatches before scoring. Session workers use envelopes only on versioned transports and handle legacy newline as its own non-migratable session. The portable contract harness is `communication/run-contract-checks.sh`.

Mission II adds [AdaptiveRuntime](RUNTIME.md): `start()`, `send(payload, completion)`,
`networkChanged(available)`, immutable `status()`, terminal asynchronous `close()` and
off-UI `awaitTermination`. It owns control/timer executors but not the factory's I/O executor.
Candidate endpoints must support versioned peer controls and echoed runtime probes.
The application payload bound is the smallest candidate frame bound minus 160 reserved
bytes for envelope/probe overhead. Admission failure completes explicitly; it is not replayed.

## Mission III secure configuration extension

`VERSIONED_WEBSOCKET` is a secure-only application framing mode over TLS/TCP. A binary
WebSocket message contains a CMW1 envelope without the TCP length prefix. Its configured
message byte limit applies to encoded CMW1 bytes; bounded WebSocket framing overhead is
separate. This convention matches the session manager's non-TCP envelope accounting.
Transport capability authentication becomes true only after successful TLS and HTTP
upgrade. Session START/RESUME semantics remain owned by SessionManager; no transport
upgrade implicitly validates application identity or commits a handover.

Android secure adaptive TCP uses two host/port configurations with authenticated encryption,
ordered delivery and migration enabled. Lab consent never relaxes this secure mode's floor.

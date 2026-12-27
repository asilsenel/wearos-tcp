# Architecture decisions

## ADR 001 — Preserve Java and isolate a portable communication core

The baseline is a Java Activity and view-coupled TCP client, with no existing sensor pipeline or receiver. Preserve Java and Android Views. A portable Java library allows real loopback tests on the available JDK without requiring an emulator. Android owns widgets, sensor registration and lifecycle. The core owns framing, sockets, measurements, eligibility, selection and logical session transitions.

Alternatives: a Kotlin/Compose rewrite would expand migration scope without evidence; native Rust/Go bindings would add packaging and concurrency boundaries. Both are deferred. The module boundary is reversible and permits future adapters.

## ADR 002 — Keep the legacy wire protocol explicit

Legacy TCP uses UTF-8 lines and preserves the `IP is OK` response on port 5555. It must not silently gain a versioned envelope or claim session continuity with peers that do not implement one. Versioned communication must use an explicit mode and a compatible peer. TCP byte-stream and UDP datagram adapters are distinct configurations; UDP does not acquire reliable or ordered semantics simply by sharing an envelope.

Protocol feasibility research and implementation tests determine the final supported configurations. QUIC, BLE and broker-based protocols require their own endpoint and platform evaluation; an absent adapter is documented as absent.

## ADR 003 — Security and semantics precede scoring

Reject configurations that fail the policy's security, delivery, payload, peer and availability constraints before comparing measured quality. Cleartext legacy TCP remains a compatibility mode; cleartext experiments require explicit lab consent and are not production security. Missing quality is unavailable data, not a hardcoded score. No energy or radio measurements are invented.

Optimization starts with a deterministic, explainable normalized objective and hysteresis/dwell controls. Recovery from a dead source is distinct from optional performance switching. Advanced learning/control algorithms are deferred until requirements and measurements justify their complexity.

## ADR 004 — Bound resources and make transitions observable

Every outgoing queue and frame must have an explicit limit. Sensor acquisition may drop/reject samples under pressure rather than block the UI. Network work belongs on owned workers with close/cancellation semantics. A prepared target must be validated before becoming active; rollback keeps the source when it remains usable. Logical session IDs and sequence numbers do not imply durable exactly-once delivery.

State tables, actual APIs and implementation-specific concurrency guarantees are recorded in CONTRACTS and implementation documentation as components are integrated.

## Verification boundary

Pure Java tests establish local deterministic and loopback behavior. They do not establish on-watch energy, radio handover, Android UI compatibility or physical-device reliability. Those require Android SDK/emulator/device evidence. No hard real-time or commercial-production readiness is claimed.

## ADR 005 — One bounded continuous runtime, fresh recovery sessions

Mission II introduces `AdaptiveRuntime` above the existing estimator, selector and session
manager. One owner serializes configuration evaluation and transitions. One separately
validated measurement session at a time supplies alternative-route evidence; a selected
target is revalidated with RESUME before commit, not promoted from an unrelated probe
session. Configured candidates are capped at four. No new protocol or dependency is added.

Fault recovery deliberately creates a new logical session with bounded exponential retry
and jitter, not an unproven durable resume. Ambiguous messages are never replayed. Security
and configured delivery floors survive upgrades and recovery. See [RUNTIME.md](RUNTIME.md)
for lifecycle, callback bounds and measurement costs.

## Mission III extension

The secure two-route Android mode composes the existing AdaptiveRuntime with two TLS
SocketProtocolAdapter candidates. The selected WSS increment adds an adapter and framing
codec to the same Java8 module; it does not replace the estimator, selector, session manager
or runtime. External EVREN workers are development tools only and introduce no runtime
provider dependency. See PROTOCOL-EXPANSION-III.md for selection evidence and [secure transports](SECURE-TRANSPORTS.md)
for executed quality gates and remaining deployment limitations.

## ADR 006 — Shared transport ownership and separate pairing

`AdapterLifecycle` serializes socket ownership, queue admission, cancellation and callbacks.
TCP and WSS share `TlsConnection`, the raw socket abort path and certificate checks.
`WebSocketUpgrade` and `WebSocketWire` own HTTP negotiation and binary framing.
`ReceiveWindow` evicts the oldest ID when full and retains sequence state across handovers.
`PairingController` cancels pending enrollment when the activity pauses. The vault owns
Android-specific storage. The portable core uses Bouncy Castle only for DTLS and keeps
platform JSSE for TLS. See [secure transports](SECURE-TRANSPORTS.md).

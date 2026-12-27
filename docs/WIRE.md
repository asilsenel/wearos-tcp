# Wire contract

Versioned TCP frames and UDP datagrams use `WireCodec`: big-endian binary `CMW1`, version byte, UTF-8 session and message ID lengths, sequence, monotonic creation time, payload length, then bytes. The adapter’s configured limit applies to the complete encoded frame, including all headers and IDs. IDs are nonempty UTF-8, maximum 255 bytes, and NUL-free. Version is exactly 1. Malformed magic, version, lengths, UTF-8, truncation, or bounds are rejected.

Legacy TCP remains UTF-8 text terminated by one newline. Newline and carriage return are rejected in an outgoing legacy message. It has no envelope/session migration semantics.

Session control is owned by `dev.wearos.communication.session.SessionWire` from the session worker. Adapters transport its reserved control envelopes opaquely; they do not duplicate or interpret hello/probe/resume. Secure switching requires the peer’s explicit nonce and session-bound acknowledgement. No zero-downtime or exactly-once guarantee is made.

On TCP, each versioned frame follows its own length, a 4-byte big-endian integer. UDP needs none, because one datagram is one frame.

Write the length and the frame in a single call, and set `TCP_NODELAY` on both ends. Otherwise Nagle's algorithm holds the second small write until the first is acknowledged, and the receiver may delay that acknowledgement by about 40 ms. Every round trip then takes that much longer, which biases the adaptive mode towards UDP. The same applies to a legacy line and its newline. `LatencyChecks` covers the adapter and both bundled peers.

The bundled `PeerProtocolServer` binds loopback only, limits concurrent sockets, and applies an idle timeout. LAN binding is intentionally absent from its default constructor and requires a future explicit lab-only option. Session control remains owned by `SessionWire` and its bounded volatile resume state.

## End-to-end control sequence

For a new versioned session, the session worker sends `HELLO`, then `PROBE`, then `START`. Each request carries a canonical UUID nonce in its reserved message ID. The peer replies with the same operation and nonce. `START` records the session in bounded volatile state; its ACK sequence is `-1` and does not claim delivery.

For a handover, the worker sends `HELLO`, `PROBE`, then `RESUME`. The request carries the highest received application sequence, or `-1` when none has been received. The peer ACKs only when that session is still present and the requested sequence is acceptable to its volatile state. This is bounded volatile continuity, not durable delivery confirmation. Eviction or an unknown sequence produces `REJECT`, so the caller must reconcile or restart at the application layer.

Data envelopes are echoed with the original session ID, message ID, sequence, timestamp, and payload. Duplicate detection is therefore available to the session worker; the transport does not claim exactly-once delivery. The loopback peer uses one bounded volatile resume table shared by its accepted sockets. It accepts loopback only, limits concurrent sockets to 16, and closes idle sockets after 30 seconds.

For secure TCP, the client creates a standard `SSLSocket`, sets HTTPS endpoint identification, and completes the trust-store handshake before reporting authenticated encryption. The TLS checks generate a temporary JKS certificate for `localhost`, trust only that certificate, verify a successful `localhost` connection, and verify rejection for `127.0.0.1` because the certificate has no matching IP identity. Plain TCP and UDP remain explicit lab/test modes.

The WSS adapter carries one binary CMW1 envelope without a TCP length prefix.
DTLS carries one envelope in each authenticated datagram. The separate TLS enrollment
exchange and its limits are specified in [secure transports](SECURE-TRANSPORTS.md).

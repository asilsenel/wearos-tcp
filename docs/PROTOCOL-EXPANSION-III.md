# Mission III protocol expansion decision

Decision date: 2026-12-01. This extends the historical `PROTOCOLS.md` analysis; it does not replace the original roadmap. Selection is based on integration/testability constraints, not measured speed or battery superiority.

## Candidate comparison

| Candidate / layer | Platform and peer prerequisites | Security / delivery / migration | Dependency, licensing and resource considerations | Decision |
|---|---|---|---|---|
| QUIC transport | Android Cronet exposes HTTP/3; generic JVM QUIC and a compatible peer need a separate selected implementation | TLS-integrated transport; reliable streams; QUIC connection migration is distinct from CMW1 session migration | Native/library footprint and exact artifact licensing must be assessed; no power measurements | Defer generic transport binding; HTTP APIs alone do not establish our envelope adapter |
| QUIC DATAGRAM extension | QUIC implementation and peer both exposing RFC 9221 | Authenticated unreliable datagrams; cannot satisfy an ordered/reliable floor | Same stack prerequisites plus datagram API verification | Defer; not a reliable stream substitute |
| BLE GATT | Android APIs, Bluetooth permissions, physical radio and peripheral/service definition | GATT operations are not the CMW1 session contract; pairing is not a complete application identity/authorization system | Platform APIs; substantial framing/MTU/lifecycle work; physical link and energy testing unavailable | Defer until hardware/peer contract exists |
| MQTT application protocol | Java/Android library and authorized broker/topic peer | TLS can protect broker connection; QoS is not end-to-end CMW1 exactly-once delivery; reconnect/subscription/session semantics differ | Paho supports Java/Android; chosen artifact license/notice/version review still needed; adds broker and topic-routing footprint | Valuable telemetry direction, but broader topology change than this increment |
| WebSocket over TLS application framing | Java8 sockets/JSSE and a local WSS peer; Android min28 APIs | Ordered reliable messages on one connection, server authentication via TLS; CMW1 START/RESUME remains application-owned | Selected bounded implementation adds no third-party runtime library; protocol parsing and masking require security review; TCP head-of-line behavior remains | Selected initial increment: binary CMW1 over WSS on a fixed endpoint path |
| DTLS datagram security | Compatible Android/JVM provider and DTLS peer must be selected and verified | Authenticated datagrams; does not supply ordered reliable delivery; application replay/session handling remains necessary | Provider/version/licensing and retransmission/MTU resource behavior unresolved | Defer instead of claiming UDP is already secure |

All candidates require real peer support. None implies physical-device reliability, lower battery use, zero downtime or transparent lossless migration. Existing project LICENSE/asset provenance remains unresolved; no new license grant is inferred. Current portable module has no third-party runtime dependencies.

## Selected contract and acceptance gates

The WSS increment preserves `ProtocolAdapter`, `MessageEnvelope`, `SessionManager`, estimator, selector and `AdaptiveRuntime` contracts. A versioned WebSocket configuration must require authenticated encryption. Existing TCP adapters must reject this new mode instead of silently interpreting it as TCP framing. No plaintext WebSocket fallback is permitted. One binary WebSocket message contains one bounded CMW1 frame; WebSocket is an application framing layer over TLS/TCP, not a new radio or independent datagram transport.

Acceptance requires a real local TLS upgrade, server certificate/hostname validation, bounded HTTP/frame parsing, masked client frames, invalid-frame rejection, application session negotiation/echo, cleanup and regression checks. Test credentials are ephemeral and not deployment provisioning. The Android UI increment exposes two TLS candidates; a WebSocket UI is outside this increment. Actual implementation limits and executed results are recorded in DELIVERY-III.md after verification.

## Primary references checked in this mission

- [RFC 6455 WebSocket](https://www.rfc-editor.org/rfc/rfc6455): opening handshake, masking, binary/continuation/control frames and TLS usage.
- [Android Cronet](https://developer.android.com/develop/connectivity/cronet): Chromium networking and HTTP/3 support; not proof of a portable raw QUIC adapter.
- [RFC 9221](https://www.rfc-editor.org/rfc/rfc9221): unreliable datagram extension to QUIC.
- [Android BLE overview](https://developer.android.com/develop/connectivity/bluetooth/ble/ble-overview): central-role GATT platform APIs and physical peer requirements.
- [OASIS MQTT 5.0](https://docs.oasis-open.org/mqtt/mqtt/v5.0/os/mqtt-v5.0-os.html) and [Eclipse Paho Java](https://eclipse.dev/paho/clients/java/): publish/subscribe semantics and Java/Android client availability.
- [RFC 9147](https://www.rfc-editor.org/rfc/rfc9147): DTLS 1.3 datagram security, distinct from ordered transport delivery.

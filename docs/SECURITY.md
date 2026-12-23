# Security and redistribution boundaries

## Transport scope

Versioned TCP supports platform/JDK TLS with certificate-chain and endpoint-name verification. This authenticates the server, not automatically the client. The core does not provision certificates, perform pairing, implement authorization, or persist keys. Mutual TLS requires an appropriately configured socket factory and compatible peer; it is not an implemented device identity service.

Legacy newline TCP and versioned UDP are explicitly insecure LAN/test configurations. UDP has no DTLS implementation. A shared peer identifier in the cleartext session handshake is a consistency check, not cryptographic authentication. Do not send sensitive sensor data over these modes outside a trusted, authorized test environment. Session IDs and duplicate filters do not prevent a network attacker from forging cleartext traffic.

Selection must enforce security and delivery requirements before quality scoring. Authenticated sessions must not downgrade to insecure transport during handover. The insecure demo is opt-in and binds its test peers to loopback only. Opening a LAN-accessible receiver, firewall port, or public service is outside this mission's automatic setup.

Frame and queue limits constrain individual connections. They are not a comprehensive denial-of-service defense. The reference peer uses bounded volatile state and is a test receiver, not a production multi-tenant server. There is no durable delivery journal or exactly-once guarantee.

## Device and privacy scope

Accelerometer capture is opt-in and foreground-owned. No health/body sensor permissions or background service are introduced. Behavior on a physical watch and power use still require validation; `ANDROID.md` lists what was run on an emulator. Avoid logging message payloads, credentials, certificates with private keys, or full sensor histories.

TLS regression tests generate temporary certificates using the existing JDK toolchain. These fixtures must not be reused as application credentials. No verification-bypass trust manager is acceptable in production code.

## Dependencies and licensing

The portable communication module adds no third-party runtime dependencies. The app's only third-party dependency is `androidx.wear:wear`, declared in `app/build.gradle`; this work does not certify its vulnerability status. A release needs a current dependency inventory, vulnerability assessment, and license/notice review.

The original README asserted MIT licensing, but no LICENSE/NOTICE file was found in the audited repository. This mission does not create or infer a license grant on the owner's behalf. Existing sound and image assets also require provenance/redistribution confirmation before commercial distribution. Research links and illustrative architecture are not license clearance for prospective protocol libraries.

## Verification

See `REVIEW.md`, `REVIEW-PLATFORM.md` and `TESTING.md` for actual verification and remaining gaps. Passing local JVM tests is not a penetration test, security certification, device validation or production-readiness claim.

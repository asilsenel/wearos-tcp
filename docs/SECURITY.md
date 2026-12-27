# Security and redistribution boundaries

## Transport scope

Versioned TCP supports platform/JDK TLS with certificate-chain and endpoint-name verification. This authenticates the server, not automatically the client. The separate [DTLS enrollment flow](SECURE-TRANSPORTS.md) pairs one device after explicit operator approval. TCP and WSS do not acquire that identity. Mutual TLS requires an appropriately configured socket factory and compatible peer; it is not an implemented device identity service.

Legacy newline TCP and versioned UDP are explicitly insecure LAN/test configurations. The paired DTLS mode uses a different adapter and rejects plaintext. A shared peer identifier in the cleartext session handshake is a consistency check, not cryptographic authentication. Do not send sensitive sensor data over these modes outside a trusted, authorized test environment. Session IDs and duplicate filters do not prevent a network attacker from forging cleartext traffic.

Selection must enforce security and delivery requirements before quality scoring. Authenticated sessions must not downgrade to insecure transport during handover. The insecure demo is opt-in and binds its test peers to loopback only. Opening a LAN-accessible receiver, firewall port, or public service is outside this mission's automatic setup.

The continuous runtime also retains monotonic security and configured-delivery floors
across recovery and successful upgrades. Recovery to a fresh logical session is not a
permission to weaken an authenticated/reliable session. An independent review found
the initial upgrade-floor omission; both initial and handover commits now advance it.
No TLS bypass, new certificate trust root, cloud service or public listener was installed.

Frame and queue limits constrain individual connections. They are not a comprehensive denial-of-service defense. The reference peer uses bounded volatile state and is a test receiver, not a production multi-tenant server. There is no durable delivery journal or exactly-once guarantee.

## Device and privacy scope

Accelerometer capture is opt-in and foreground-owned. No health/body sensor permissions or background service are introduced. Behavior on a physical watch and power use still require validation; `ANDROID.md` lists what was run on an emulator. Avoid logging message payloads, credentials, certificates with private keys, or full sensor histories.

TLS regression tests generate temporary certificates using the existing JDK toolchain. These fixtures must not be reused as application credentials. No verification-bypass trust manager is acceptable in production code.

## Dependencies and licensing

The communication module uses Bouncy Castle TLS, utility and provider artifacts version 1.87 for DTLS. Android also uses `androidx.wear:wear`. The app merges the dependency licenses in its APK. A release needs a current dependency inventory, vulnerability assessment, and license/notice review.

The original README asserted MIT licensing, but no LICENSE/NOTICE file was found in the audited repository. This mission does not create or infer a license grant on the owner's behalf. Existing sound and image assets also require provenance/redistribution confirmation before commercial distribution. Research links and illustrative architecture are not license clearance for prospective protocol libraries.

## Verification

See `REVIEW.md`, `REVIEW-PLATFORM.md` and `TESTING.md` for actual verification and remaining gaps. Passing local JVM tests is not a penetration test, security certification, device validation or production-readiness claim.

## Mission III security audit boundaries

The trust boundary is the configured TLS endpoint and its platform/custom trust store.
HTTPS endpoint identification checks the certificate name, including IP literals. The
core can restrict leaf certificates per endpoint and locally revoke a certificate.
It does not install trust roots. Central CA operations and authorization remain deployment work. An injected socket factory is
trusted application configuration, not data supplied by a remote peer.

HELLO/PROBE/START/RESUME validate protocol version, correlation nonce, session identity,
peer consistency and peer resume state. A shared textual peer ID is not a device
certificate binding. CMW1 peers on alternative routes must share authorized logical
session state; a matching name alone does not establish resumability. TLS authenticates
the server; it does not prove the authenticated server is benign or available.

Session delivery rejects old sequence numbers and remembered duplicate IDs within
bounded volatile state. A malicious authenticated peer can send a high sequence number
or simply stop sending; no availability guarantee against that peer is claimed. A
message with a rewritten sequence is not an exact ciphertext replay. Arbitrarily limiting
forward jumps would also reject legitimate best-effort gaps, so this audit does not
introduce an undocumented jump window. Dedup history is finite, not durable or global;
reconnection/recovery is not an exactly-once delivery mechanism.

Secure and ordered application policies are hard eligibility constraints before quality
scoring. Runtime security and configured-delivery floors survive recovery and upgrades.
The Android secure adaptive mode uses two authenticated ordered TCP candidates and never
adds an insecure candidate. WSS configuration likewise requires authenticated encryption;
TCP and UDP adapters must reject a WebSocket wire mode. Neither interface provisions trust
for self-signed test servers. Test certificates remain temporary local fixtures.

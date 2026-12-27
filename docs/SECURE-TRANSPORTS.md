# Secure transport integration

## Pair one watch

1. Provision a TLS server certificate trusted by the watch for the configured hostname.
   Bind the receiver's TCP and UDP sockets to the same port number. Only open enrollment
   to the intended device during a supervised pairing window.
2. Choose **Paired UDP** on the watch. Enter the host and port and select **Pair via TLS**.
   The watch checks the certificate and hostname before requesting a challenge.
3. On the authorized receiver compare the six digits shown on the intended watch with
   the pending request. Reject unexpected requests. The code identifies the connection.
   The 256-bit secret is generated independently after approval and sent only inside TLS.
4. The client opens DTLS with the new identity and runs the CMW1 session controls.
   Only after ACTIVE does Android save the credential. **Set** reconnects using the same
   host and port. **Forget paired device** deletes the local key and encrypted record.
   To retire a lost watch, revoke its peer record on the receiver as well.

The Java receiver integration points are shown below. The application supplies its TLS
server socket, authenticated operator UI and restricted network binding. The example
serves one session and keeps the credential in memory.

```java
try (SSLSocket accepted = (SSLSocket) enrollmentServer.accept()) {
    accepted.setSoTimeout(60000);
    try (DevicePairing pair = PairingExchange.approve(accepted, operator::confirmWatchCode)) {
        DtlsEchoPeer.serve(boundUdpSocket, pair, 10000);
    }
}
```

For reconnection the receiver must keep a separate protected record per device and use
a fresh bound socket after the old session ends. Treat `exportToken()` as a secret.
Never print it. Revoke the live pairing with `revoke()` and delete saved copies. The
sample peer supports one authenticated connection, START and echo. It rejects RESUME.
It does not provide a multi-tenant registry, a CA, or a public enrollment service.
Rate-limit requests, cap the approval wait and reject mismatched codes on the receiver.

### Wire and storage

The TLS client writes the four bytes PAI1. The receiver sends PAI1 and a big-endian
32-bit number from 0 to 999999. After confirmation it sends byte 1 and 64 base64url
characters encoding a random 16-byte identity and a random 32-byte secret. Denial sends
byte 0. The watch bounds the exchange to 60 seconds. Android stores one AES-GCM record
in its no-backup directory with an AndroidKeyStore key and the host/port as associated
data. Pairing another device replaces that record after successful session setup.

The data path uses Bouncy Castle 1.87 lightweight DTLS 1.2 with
`TLS_ECDHE_PSK_WITH_CHACHA20_POLY1305_SHA256`. The server checks the address cookie
before accepting. One record carries one CMW1 envelope up to 1024 bytes. UDP delivery
is best effort. No downgrade to lab UDP is attempted. The PSK identity travels in the
handshake and is a random identifier, not a human-readable device name.

## TLS certificates

TCP, WSS and enrollment use the platform trust chain and HTTPS host identification.
The watch displays the observed TLS/WSS certificate expiry and a 30-day warning.
By default a valid replacement certificate is accepted at the next handshake.

For managed deployments supply one `CertificatePolicy` instance to the adapters and
enrollment client. Load certificates from an authorized local source. Call
`rotate(endpoint, current, next)` to stage overlap, deploy the replacement on the server,
then call `rotate(endpoint, next)` to retire the old leaf. `revoke(leaf)` blocks that
fingerprint for future handshakes across the policy. Disconnect existing sessions to
apply an emergency change immediately. Reload policy from trusted configuration on
restart. The policy is in memory. It does not issue certificates, contact OCSP servers,
or change platform trust. Use `renewalDue` to schedule administrative renewal.

## WSS

The client upgrades at `/cmw1`. It rejects text, unsolicited extensions and subprotocols,
invalid lengths, masked server records and malformed close payloads. One binary message
contains one CMW1 envelope. The reader bounds the total message size, uses at most 1024
data fragments and shares one deadline across fragments and interleaved ping/pong.
Client output is masked and written as a single buffer per frame. Control writes have
the same watchdog as data. Opening headers are limited to 16 KiB.

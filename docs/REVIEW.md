# Independent V1 security and lifecycle review

Task V1 adds black-box Java 8 executable checks under `communication/src/test/java/dev/wearos/communication/verification/`. The checks use loopback only, bounded waits, daemon acceptor threads, and `finally` cleanup. They cover:

- security truth before and after a TLS handshake attempt;
- total encoded frame and envelope bounds;
- UDP receive remaining alive across an idle timeout;
- close during an in-flight connect remaining `CLOSED` without a late `CONNECTED` callback;
- once-only completion on a failed connect;
- bounded send admission and completion of all accepted/rejected sends.

The security check distinguishes server-authenticated TLS from mutual TLS: successful server TLS does not prove client authentication unless a client certificate is configured and accepted. It also treats the explicit insecure LAN/test mode as insecure and does not infer encryption from capability state before handshake.

## Current outcome

The last completed run of the shared tree passed nine executable suites with:

```text
sh communication/run-checks.sh
PASS: 9 executable check suites
```

The canonical run also reports `PASS: session scenarios=82`. The integration
demo reports validated TCP-to-UDP migration and failed-target rollback with the
active route retained.

The first run exposed a defect in the new UDP test harness, not in the adapter: the check used a peer request path that did not reliably establish the expected return packet. The check was corrected to use the public adapter `send` operation and a loopback peer echo. The corrected run passed. No adapter defect was recorded from this run.

This is the final independent review of the current integrated tree. I1's real
TLS validation checks are separate and are not assessed here.

## SessionManager findings for Volta

These findings are from static review of `communication/src/main/java/dev/wearos/communication/session/SessionManager.java`. No implementation changes were made.

1. **Resolved in the inspected rewrite — send admission and local validation.** The current `send()` constructs and sizes the actual `MessageEnvelope` under the gate, advances the sequence only after admission, and reports local bound failures through the completion path. This is no longer an open finding, but remains covered by the independent bounded-admission check.

2. **Resolved in the inspected rewrite — byte ownership.** Pending sends reserve the computed encoded size and release it through the once-only settled path; close retires routes and settles their pending sends rather than resetting counters independently.

3. **Resolved in the inspected rewrite — setup failure ownership.** Factory creation, null/fresh-adapter validation, configuration, and connect setup are now within the transaction-owned setup path; transaction settlement and route retirement provide the completion/cleanup path. Negative factory/null-adapter tests should still remain in Volta's session suite.

4. **Documented limitation — queued callback ordering.** `HANDOVER.md` explicitly states that the caller executor controls callback ordering/affinity. Historical state/completion notifications may run after close; queued application messages are additionally checked against active-route ownership. Delayed-executor behavior is covered by the session tests.

5. **Removed — handover endpoint ownership.** The rewritten manager keeps the endpoint on the active route and commits the route only after validation; the prior single-endpoint observation no longer applies.

6. **Documented and tested policy — source loss during handover.** Source loss fails the logical session and closes both routes. The manager does not promote a partially validated target or claim healthy rollback to a dead source. `HANDOVER.md` and source-loss scenarios record this conservative limitation.

7. **Documented limitation — caller executor.** A serial executor is required when callback delivery order matters; Android uses its main Handler. The manager's internal effect serialization does not impose ordering on an arbitrary external multithreaded executor.

The former high-severity findings 1–3 are resolved by the current manager and
covered by the 82 session scenarios. No high-severity SessionManager finding is
open in this review. Items 4, 6, and 7 are explicit contract limitations, not
claims of stronger callback-order or source-loss recovery guarantees.

Findings are recorded from actual runs with the exact command, failing check,
state/callback counts, and relevant exception. Tests were not weakened to
accommodate a failing implementation.

## Current V1 test review update

The V1 verification tests were tightened after review. `closeDuringConnectRemainsClosed` now waits for deterministic loopback acceptance before closing and requires exactly one connect completion; it no longer assumes cancellation must reach the peer. `sendAdmissionIsBounded` now uses an actually connected adapter and a peer that accepts but does not read, with configured `maxQueuedMessages=4`; it does not use the adapter's internal semaphore size as the contract. The diagnostic helper now reports the actual `CommunicationError` message.

The full runner now completes all nine executable suites. `PeerChecks` accepts either EOF or TCP reset when an oversized frame is rejected; both indicate that the invalid connection was closed.

The isolated verification task was also run directly with `./gradlew :communication:run_dev_wearos_communication_verification_SecurityLifecycleChecks`. The cancellation check was corrected after review: plain TCP acceptance alone did not prove that `CONNECTED` had not already been emitted. It now uses an authenticated-TLS adapter against a plain loopback server that accepts and sends no handshake bytes, then closes after acceptance. This makes the cancellation point an in-flight TLS handshake; it requires zero `CONNECTED` callbacks and exactly one completion with `CANCELLED` or `CLOSED`. The earlier late-`CONNECTED` observation is withdrawn as a concrete defect because event ordering was not proven.

The current session suite now exercises the requested negative lifecycle cases:
queue completion races, close/cancel races, factory/setup exceptions, null
adapter creation, source-loss handover, stale timers, callback executor
interleavings, and exact byte admission. The earlier report of a late
`CONNECTED` callback remains withdrawn: plain TCP acceptance did not establish
event ordering. The corrected TLS-handshake cancellation test is authoritative.

## Final severity disposition

No high-severity blocker was found in the final independent session/adapter
review. The canonical `run-checks.sh` PASS9 result, 82 session scenarios,
independent security/lifecycle checks, and integration demo outcomes are all
green. This is evidence for the tested Java contracts only; it is not a claim
of complete Android-device, TLS/mTLS interoperability, performance, or native
socket-leak coverage.

## Scope limits

No external systems, public endpoints, production industrial devices, or non-loopback peers were used. The checks do not establish performance, hard real-time behavior, complete TLS/mTLS interoperability, Android device behavior, or absence of all native socket leaks. They are regression checks for the observable Java contracts available in the current adapters.

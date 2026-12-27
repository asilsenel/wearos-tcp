# Testing strategy and execution evidence

Baseline commit: `4fb4d16d0a25a271e1dbc0cf34669290adcdc338`. Baseline source references below refer to that commit. Executable suites live under `communication/src/test/java` and `app/src/test/java`; both the standalone runners and Gradle `check` discover all `*Checks.java` classes explicitly. Gradle's default `test` task alone does not execute these main-method suites.

## Secure transport integration on top of b2fae21

JDK 17 standalone contract checks, all 20 communication suites and both portable app
suites passed. Gradle `assembleDebug lintDebug`, `check` and `:communication:runtimeSoak`
also passed locally. No Android instrumentation or on-watch power results were obtained.
Standalone checks fetch and verify three pinned Bouncy Castle artifacts on first use.

- `WssChecks` uses a temporary localhost TLS receiver. It checks CMW1 negotiation,
  interleaved ping and fragments, one stream write per 1 KiB frame, a total read deadline,
  staged certificate rotation, pin mismatch before HTTP, expiry and local revocation.
- `DtlsChecks` tests successful encrypted session echo, wrong identity and revocation.
  `PeerConnectionChecks` covers TLS enrollment approval and denial and a DTLS session
  with the resulting credential. AndroidKeyStore and the actual views need device tests.
- `RuntimeChecks` verifies probe traffic leaves application goodput unknown and that two
  application responses populate it. `IntelligenceChecks` verifies the separate probe view.
- Loopback soak delivered 1,000 TCP echoes across 20 cycles with no duplicates, no loss
  and no remaining runtime threads. This does not measure WSS or DTLS throughput.
- Android lint reported 0 errors and 19 warnings. Four TrustAllX509TrustManager warnings
  point to the bctls jar. No checks were suppressed. The app does not register BC JSSE
  or replace platform trust. Review dependency warnings before a production release.

## Mission I integration verification (2026-11-30, historical)

The orchestrator ran these targeted Gradle tasks successfully against the integrated source:

```sh
./gradlew :communication:run_dev_wearos_communication_transport_AdapterLifecycleChecks :communication:run_dev_wearos_communication_transport_TlsChecks --no-daemon --console=plain
./gradlew :communication:run_dev_wearos_communication_peer_PeerChecks :communication:run_dev_wearos_communication_verification_SecurityLifecycleChecks --no-daemon --console=plain
```

Final standalone verification passed **9 executable suites**, including **82 session scenarios** and real TCP→UDP transfer plus failed-target rollback followed by a successful source echo. The app's separate portable mode-policy suite also passed:

```sh
sh communication/run-checks.sh
sh app/run-mode-checks.sh
./gradlew :communication:clean :communication:check --no-daemon --console=plain
```

The clean Gradle check passed all nine discovered suites (13 executed tasks in the recorded run). A subsequent standalone run validated the tightened demo rollback assertion and 82-scenario session suite.

Historical failures led to implementation and harness corrections; they are not hidden or counted as successful runs. Final independent reviews found no high-severity residual issue within their inspected scope. See `REVIEW.md` and `REVIEW-PLATFORM.md` for limitations.

`xmllint --noout` accepted the manifest, main layout, and default/round strings. A static Java-to-XML resource-reference check found no missing IDs or strings. Neither check is Android compilation, resource linking, lint, or UI/device verification.

## Suites

| Suite | Main evidence |
|---|---|
| ContractChecks | Immutable payloads, configuration and input bounds |
| IntelligenceChecks | RTT/jitter/loss/goodput, confidence/staleness, clock wrap, constrained scoring, dwell/hysteresis/security |
| AdapterLifecycleChecks | TCP/UDP FIFO and byte bounds, cancellation, executor rejection, stale-send rejection, idle/partial frames, malformed UDP, legacy bytes, reader cleanup |
| TlsChecks | Trusted localhost handshake and payload; wrong hostname and untrusted certificate rejected; a stalled peer cannot outlast the write deadline or block close |
| DeadlineChecks | One total deadline each for slowly arriving frames, name lookup, blocked writes and a held TLS handshake; an unanswered lookup does not hold up other connections |
| LatencyChecks | `TCP_NODELAY` on every TCP connection; echo round trips free of the delayed-acknowledgement penalty |
| TransportChecks | Codec round-trip/malformed input and UDP capabilities |
| PeerChecks | Session controls, peer bounds, close/rejection lifecycle |
| SessionChecks | 82 ownership, transition, negative security, callback, deadline and concurrent-send scenarios |
| SecurityLifecycleChecks | Independent TLS truth, held-handshake close, once completion and connected-send admission |
| RecoveryBudgetChecks | Bounded reconnect attempts, total deadline, backoff limits and clock wrap |
| RuntimeChecks | Switching both ways on measured quality, dwell, policy refusal, recovery after a peer close or a burst of loss, rollback after a refused resume |
| RuntimeImpairmentChecks | Injected jitter, loss and duplicates, an unavailable alternative, candidate rotation, exhausted recovery budget |
| RuntimeSafetyChecks | Encryption and delivery floors, single start, late callbacks, callback overload, sending during a handover |
| IntegrationChecks | Production manager, separate real TCP/UDP measurements, continuity and target-timeout rollback with source echo |
| CommunicationModeChecks (app script) | UI mode configuration/security/consent/migration policy, no Android runtime |
| PeerConnectionChecks (app script) | The app's connection logic against real loopback peers in legacy, session, adaptive and TLS modes; failure reasons; no message reported as sent that was not; nothing reported after disconnect; threads end |
| SecureRuntimeChecks, RecoveryBudgetBoundaryChecks, WebSocketChecks | Secure routes, retry limits and WebSocket framing |

## Mission II verification (historical)

The standalone runner now passes **14 executable suites**, including the preserved
**82 SessionChecks scenarios**, five real-runtime integration scenarios, four additional
loopback impairment scenarios (including configured-candidate rotation), six independent runtime safety cases, recovery-budget
checks and six deadline cases. No suite was disabled to obtain a pass.

| Added suite | Evidence |
|---|---|
| RecoveryBudgetChecks | Seeded exponential jitter, attempt/deadline caps, overflow and signed monotonic wrap |
| RuntimeChecks | Stable hold, gradual TCP degradation → UDP, dwell, changed UDP latency → TCP; reliable-policy rejection; socket reset/new-session echo/no replay; network down/up; burst loss recovery; failed RESUME with source echo |
| RuntimeImpairmentChecks | Scripted jitter/nonconsecutive loss, duplicate application suppression, unavailable alternative, both routes silent and budget exhaustion, configured-candidate rotation |
| RuntimeSafetyChecks | Actual controller secure/ordered upgrade and recovery floor; ineligible initial policy; bounded retries; repeated start; close/late callback; deterministic overload |
| DeadlineChecks | Continuous frame/line trickle, bounded negative DNS lookup, blocked write TIMEOUT, watchdog cancellation/captured socket, held TLS handshake |

Final command set:

```sh
sh communication/run-checks.sh
sh app/run-mode-checks.sh
./gradlew :communication:check :communication:runtimeSoak :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:check -Pandroid.builder.sdkDownload=false --offline --no-daemon --console=plain
```

Android debug APK and `:app:check` succeed. Lint: **0 errors, 15 warnings** (10 unused
resources, one redundant parent, two button-style and two text-localization warnings).
Two locale warnings were fixed using `Locale.ROOT`; existing assets were not deleted.
Old AGP emits an SDK XML schema-version warning against current command-line tools;
no complete dependency upgrade was performed to hide it.

`testDebugUnitTest`/`testReleaseUnitTest` complete but discover **0 JUnit tests**. The
existing main-method application mode suite is explicitly run as `:app:modeChecks`,
now a dependency of `:app:check`. This is portable mode verification, not Android
instrumentation. No device/emulator is attached. Soak results and remaining test gaps
are recorded in [DELIVERY-II.md](DELIVERY-II.md).

## Current Android build

The build uses AGP 9.5.3 and Gradle 9.9.4 on JDK 17 or newer, with compile SDK 36 and target SDK 35. With an Android SDK configured, this builds the APK and runs lint and every suite above:

```sh
./gradlew assembleDebug check
```

It passed on 2026-12-23. Lint reported no errors and 17 warnings, 10 of them about unused resources. Both standalone scripts and `./gradlew :communication:check` work without an Android SDK.

CI runs two jobs on JDK 17. One runs the two standalone scripts. The other builds the APK and runs lint and `check` through Gradle.

There are no automated Android instrumentation tests. `ANDROID.md` lists what was run by hand on emulators and what still needs a physical watch.

## Test layers

1. **Pure unit tests:** exercise message encoding/framing, validation, state transitions, capability eligibility, network metric aggregation, policy decisions, hysteresis, retry limits, and deterministic fallback without Android runtime or live networking. Use fakes and clocks so tests are repeatable.
2. **Adapter contract tests:** run the same lifecycle, send/receive, cancellation, timeout, error, bounds, and resource-closure invariants against each real communication adapter. Verify the legacy TCP line protocol and any newer versioned framing separately; do not infer peer compatibility from compilation.
3. **Local integration tests:** use controlled loopback peers or protocol test servers to verify actual bytes, connection setup, reconnect behavior, ordering/delivery semantics, malformed input handling, and client/server interoperability. Bound all waits and clean up sockets/processes.
4. **Android instrumentation and UI tests:** on supported Wear OS emulators/devices, cover app launch, host entry, connection/status feedback, incoming message rendering, user response, lifecycle transitions, permissions, and resource cleanup. Validate round and square layouts where both are supported.
5. **Network-condition and resilience tests:** inject deterministic latency, jitter, loss, bandwidth constraints, interface changes, peer failure, and recovery. Assert no unbounded queue/thread/retry growth, correct selection eligibility, switching stability, and session/message behavior across transitions.
6. **Security and privacy tests:** verify secure transport/authentication choices where required, endpoint and input validation, secret handling, safe logs, permission minimization, and rejection of configurations that fail mandatory security constraints.
7. **Performance, power, and soak checks:** measure setup/recovery time, latency/jitter, throughput, memory/CPU, queue occupancy, and battery impact on representative hardware. Distinguish measured values from estimates; define workload and device before drawing conclusions.

## Independent reviewer role for the integrated implementation

Assign a reviewer who did not author the implementation being reviewed. The reviewer should inspect the final integrated diff against its contracts and acceptance criteria, then report findings with precise file/line locations and evidence. Review should cover:

- Whether implementation and public claims match: supported configurations must be real and end-to-end, and unsupported/future capabilities must remain labeled as such.
- Compatibility and migration behavior, especially existing TCP port/message conventions and any changed framing or semantics.
- Lifecycle, thread ownership, cancellation, timeouts, bounded buffering/retries, socket/resource cleanup, and failure recovery.
- Security constraints, peer capability/permission assumptions, input validation, and sensitive logging.
- Tests at the relevant layers, reproducibility, and actual commands/results; distinguish blocked checks from passing checks.
- Scope discipline, build configuration, documentation consistency, and regressions to existing user-facing behavior.

The reviewer should classify actionable findings by severity, identify missing evidence, and state whether the integrated change meets its acceptance criteria. The reviewer role is independent verification, not implementation; fixes remain with the implementation owner. A clean review means no unresolved blocking/high-severity findings within the reviewed scope, with limitations and unrun checks stated explicitly.

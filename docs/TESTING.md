# Testing strategy and execution evidence

Baseline commit: `4fb4d16d0a25a271e1dbc0cf34669290adcdc338`. Baseline source references below refer to that commit. New executable suites live under `communication/src/test/java`; both the standalone runner and Gradle `check` discover all `*Checks.java` classes explicitly. Gradle's default `test` task alone does not execute these main-method suites.

## Integration verification (2026-11-30)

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

The clean Gradle check passed all nine discovered suites (13 executed tasks in the recorded run). A subsequent standalone run validated the tightened demo rollback assertion and 82-scenario session suite. CI runs both standalone scripts on JDK 17; hosted CI execution itself has not been observed.

| Suite | Main evidence |
|---|---|
| ContractChecks | Immutable payloads, configuration and input bounds |
| IntelligenceChecks | RTT/jitter/loss/goodput, confidence/staleness, clock wrap, constrained scoring, dwell/hysteresis/security |
| AdapterLifecycleChecks | TCP/UDP FIFO and byte bounds, cancellation, executor rejection, stale-send rejection, idle/partial frames, malformed UDP, legacy bytes, reader cleanup |
| TlsChecks | Trusted localhost handshake and payload; wrong hostname and untrusted certificate rejected |
| TransportChecks | Codec round-trip/malformed input and UDP capabilities |
| PeerChecks | Session controls, peer bounds, close/rejection lifecycle |
| SessionChecks | 82 ownership, transition, negative security, callback, deadline and concurrent-send scenarios |
| SecurityLifecycleChecks | Independent TLS truth, held-handshake close, once completion and connected-send admission |
| IntegrationChecks | Production manager, separate real TCP/UDP measurements, continuity and target-timeout rollback with source echo |
| CommunicationModeChecks (app script) | UI mode configuration/security/consent/migration policy, no Android runtime |

Historical failures led to implementation and harness corrections; they are not hidden or counted as successful runs. Final independent reviews found no high-severity residual issue within their inspected scope. See `REVIEW.md` and `REVIEW-PLATFORM.md` for limitations.

`xmllint --noout` accepted the manifest, main layout, and default/round strings. A static Java-to-XML resource-reference check found no missing IDs or strings. Neither check is Android compilation, resource linking, lint, or UI/device verification.

## Current build status

Java 17.0.16 and the repository Gradle wrapper 7.4 are available in the audited environment. Running `./gradlew :app:assembleDebug` fails before Java compilation because Android SDK location is not configured:

> SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable or by setting the sdk.dir path in the project's local properties file.

The project requests compile SDK 33 (`app/build.gradle:5-8`). Until an Android SDK location and required platform/build tools are available, Android compilation and device/emulator verification are blocked. This is an environment prerequisite failure, not a source compilation result. Do not add a machine-specific SDK path to tracked project files.

The baseline repository had no test source set or test dependencies (`app/build.gradle:29-38`). New JVM suites were introduced during this mission. No Android instrumentation/device results are available.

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

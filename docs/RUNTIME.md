# Continuous adaptive runtime

`runtime/AdaptiveRuntime` composes the existing `QualityEstimator`, `AdaptiveSelector`,
`SessionManager` and real adapters. It does not replace their framing or handshake.

## Ownership and lifecycle

Create one runtime for one foreground logical communication owner, supply 1–4 explicitly
configured versioned candidates, then call `start()`. Repeated start is a no-op.
`close()` is terminal, idempotent and asynchronous; use `awaitTermination` off the UI
thread to verify teardown. Reconnect creates a new runtime. Legacy newline mode stays
outside this controller and keeps its original explicit application path.

The runtime owns a single-thread control executor (128 admitted ordinary operations,
132 queue slots including reserved shutdown capacity) and one timer thread. A coalesced
heartbeat prevents timer backlog. Adapter callbacks enter the control queue; overflow
fails closed rather than silently losing ownership transitions. Application sends can
be rejected under pressure. Caller-provided listeners and adapter factories must return
promptly. Blocking arbitrary caller code cannot be forcibly interrupted safely.

At most one active session and one measurement session exist. An alternative is closed
before requesting migration on the active manager; it is never promoted without
revalidation. SessionManager retains sole ownership of source/target commit and rollback.
Retired manager callbacks are ignored by object identity. The runtime owns no adapter
I/O executor: the caller must also shut down its supplied executor on lifecycle teardown.

States emitted include STOPPED, STARTING, CONNECTING, ACTIVE, DEGRADED, SWITCHING,
RECOVERING, FAILED and STOPPING. All nonterminal transitions execute on the control
thread. Read the immutable `status()` snapshot for active candidate, reason, quality,
last error, attempt count and completed handovers. Listener exceptions are isolated.

## Feedback and eligibility

Defaults are a one-second heartbeat, one outstanding nonce-correlated echo per live
route, 1.5-second probe timeout, three misses before recovery, and five seconds between
alternative connection attempts. Only one alternative is measured at a time, rotating
through eligible candidates. This is explicitly configured candidate enumeration, not
broadcast discovery. The cooperating peer must echo runtime application probes.

Snapshots contain echoed RTT, jitter, timeout fraction and received application goodput.
Only accepted active-session data contributes bytes. A standby receives only probes, so
both sides of a live selection use probe-only estimates. Goodput is a status measurement. Eight observations
are retained per route, with a 30-second freshness window. A new connection/network
change starts fresh measurements. No energy values or protocol preference scores are
fabricated. Default selection retains the existing confidence, hysteresis, dwell,
cooldown and switching-penalty gates. Test constructors can supply shorter timings.

An alternative must finish HELLO/PROBE/START and have fresh measurements and actual
transport capabilities before scoring. The chosen target is then reopened and must
finish HELLO/PROBE/RESUME for the active logical session and peer identity. Rejection
keeps a live source; a failed source causes bounded recovery, not claimed rollback.

Security and configured minimum delivery are monotonic within a runtime. Successful
initial connections **and** upgrades advance those floors. Encrypted/authenticated
traffic cannot fail over to plaintext; reliable/ordered configurations cannot fail over
to best-effort UDP. The Android lab mode deliberately starts both candidates with a
best-effort policy and requires explicit cleartext consent. TLS endpoints can be listed
as separate configurations by core callers; the Android UI currently exposes only one
TLS endpoint, so it cannot demonstrate a two-secure-route optimization scenario.

## Recovery and delivery

Preference migration preserves the manager's logical session when RESUME succeeds.
Fault recovery is different: it closes failed/measurement sessions and creates a **new
logical session**, revalidating capabilities and peer handshake. It cycles only through
policy-compatible configured candidates. Unknown delivery outcomes are never replayed.
SessionManager's bounded duplicate/sequence filter applies within each logical session;
there is no durable journal, gap filling or exactly-once promise across recovery.

Default recovery is limited to six connection attempts and a 30-second outage budget,
with exponential delay (250 ms base, 4 s cap) and seeded-testable 50–100% jitter.
The attempt budget is reset only after ten healthy seconds, preventing rapid successful
connect/fail loops from resetting it indefinitely. A continuously healthy session is not
failed merely because the original outage deadline elapsed. Exhaustion produces FAILED
and requires an explicit new runtime. `networkChanged(false)` closes owned routes;
availability restores reevaluation only within the remaining budget. Availability is not
peer validation and does not imply Internet access or a particular radio.

## Verification boundaries

`RuntimeChecks` and `RuntimeSafetyChecks` exercise the controller, not a manually invoked
selector/handover sequence. Fault injection is application-layer loopback impairment,
not macOS-wide network shaping or real wireless impairment. `:communication:runtimeSoak`
is a separately invoked bounded workload with actual timing/resource output. See the
Mission II delivery report for commands, results and unverified scenarios.

# JVM integration demo

The demo is a headless, local-only integration exercise for the baseline contracts at core commit d30ec99. It composes the production SessionManager, real TCP and UDP adapters, QualityEstimator, and AdaptiveSelector with a real loopback peer. It records measured probe values and selector reasons; it makes no performance-improvement claim.

Run from the repository root:

    ./communication/run-checks.sh

The executable suite includes dev.wearos.communication.demo.IntegrationChecks, which runs versioned TCP session start, separate measured TCP and UDP probes, explicit secure-policy rejection of insecure UDP, peer validation, and a TCP to UDP transition using the same session ID and contiguous message sequence. The transition is an explicit lab action, not a measured optimization or source-fault recovery claim. It then opens an owned loopback UDP target that deliberately never responds, requires a non-null handover error, and verifies rollback with a subsequent source echo and sequence continuity.

The demo requires the explicit --insecure-lab flag. The check suite supplies it. The peer binds only to the loopback address and uses ephemeral ports; it does not expose a public service. This cleartext mode is for local testing only.

The production dev.wearos.communication.session.SessionManager owns HELLO, PROBE, START, RESUME, handover and rollback; the demo supplies adapter factories, listeners and loopback endpoints. The UDP adapter remains best-effort; sequence continuity here is an application/session assertion over the demo peer, not a transport guarantee.

No Android SDK or device is required; this is JVM-only. Run the module check command with:

    sh communication/run-checks.sh

Final run evidence: all nine executable core suites passed, including 82 session scenarios and this production-manager integration demonstration. Echo payloads are compared to the original request. The listener inbox, accepted sockets and peer session table are bounded. This does not establish continuous adaptive app operation, lossless switching, physical network behavior or comparative performance.

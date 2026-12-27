# Session handover

Mission II adds automatic orchestration in [AdaptiveRuntime](RUNTIME.md), without rewriting
this manager. Preference transitions use the same RESUME validation below. Fault recovery
closes failed routes and starts a **new** manager/session; it does not silently replay
uncertain sends or claim durable session resumption after both routes fail.

The production `SessionManager` owns one versioned logical session. Its public API remains compatible with the demo and Android callers:

```java
new SessionManager(factory, clock, scheduler, callbackExecutor, listener, 1024);
manager.start(endpoint, configuration, policy, completion);
manager.handover(endpoint, targetConfiguration, completion);
manager.send(payload, completion);
manager.cancelHandover();
manager.close();
```

The configuration-aware `AdapterFactory` and the legacy no-argument factory constructor remain available. A factory must return a fresh, exclusively owned adapter in `ProtocolAdapter.State.NEW` for each attempt. Returning the source adapter is rejected without reconfiguring or closing it. Previously configured or closed adapters are not accepted as fresh targets. The caller owns the scheduler and callback executor; closing the manager does not shut them down.

## Ownership and execution

There is at most one active source and one establishment transaction. Each transaction owns its candidate adapter, immutable configuration and endpoint, route generation, current operation/nonce, completion-once state and its own timeout token. An established route retains its identity after its transaction ends, including across repeated migrations. Late transaction callbacks, canceled deadlines and retired-route events cannot mutate the current operation.

State and ownership transitions use a private gate. Factory, adapter, scheduler, clock and callback-executor calls run outside that gate. A serial effect pump orders external calls and avoids recursive handshake/send drains when adapters respond synchronously. Factories, adapter methods, executor submission and inline client callbacks must return promptly and must not block waiting for another manager effect. A deadline can change ownership while an external call is blocked, but cleanup and completion delivery wait for that call to return. This manager does not interrupt an arbitrary blocked factory or adapter call.

Callbacks are submitted through the caller's executor. That executor determines execution order and concurrency: a multithreaded executor can reorder state events, messages and completions, and state notifications describe transitions rather than the manager's state at callback execution time. Use a serial executor when delivery order matters. Executor rejection falls back to inline execution, so executor affinity is not guaranteed during rejection. A once guard also handles an executor that runs or queues a callback and then throws. Client callback exceptions are isolated; callers and tests must record outcomes and check them outside callbacks rather than relying on a thrown assertion propagating.

Only application sends are subject to the configured outbound message/byte admission bounds. The caller's executor queue, incoming callback traffic and client work are outside those outbound bounds; choose an appropriate bounded executor and nonblocking listeners for the deployment.

## Establishment and validation

Initial establishment sends `HELLO`, `PROBE`, then `START`. A migration target sends `HELLO`, `PROBE`, then `RESUME`. Control messages use the actual `MessageEnvelope` and `SessionWire` format; the transport adapter owns framing. The transaction deadline is armed before factory/setup/connect can produce synchronous responses.

Each response must be an ACK for the current operation, have its exact fresh nonce and logical session ID, and identify the same peer throughout the transaction and established session. Both successful control-send completion and the matching ACK are required before advancing. A control write failure cannot be overridden by an early ACK. Mismatches, malformed session-control envelopes and peer rejections fail the attempt. A duplicate ACK is harmless while still waiting for that same operation's write completion; an old-operation ACK arriving after advancement rejects the attempt. There is no handshake retransmission or general control reordering recovery.

The manager checks actual adapter capabilities after successful connection, before sending HELLO. Those capabilities must support migration, the configured encoded-message bound, the requested delivery level, the policy's minimum delivery and the required security. Insecure operation requires `allowsInsecureLanOrTest()`. An authenticated encrypted source cannot migrate to an insecure configuration or an adapter lacking authenticated encryption, even under a broad lab policy. Peer-ID matching in an ACK is a continuity check, not an independent authentication mechanism; authenticated identity and encryption rely on the connected adapter's actual security implementation. Legacy newline configurations are ineligible.

Application data from an initial or target route is quarantined until START/RESUME succeeds; it is dropped rather than buffered. The source can still send and receive while a target is being validated. Only the active validated route can deliver application data, and retired-source events are ignored.

## Failure and retirement

A target setup/connect/control rejection, timeout or explicit cancellation settles its transaction once, closes the candidate and retains a source whose route is still alive. Source failure during migration fails the logical session and closes both routes. The manager does not claim successful rollback to a failed source, nor attempt to promote a partially ready target. A later target ACK cannot revive a failed or closed session.

A successful commit installs the target's own configuration and endpoint and closes the retired source, rather than merely disconnecting it. This releases adapters whose reconnectable disconnected state retains an owned reader. Close is terminal and idempotent: it cancels establishment and all pending sends, revokes routing and closes owned adapters.

Adapter `onError(PROTOCOL)` or `onError(RESOURCE_LIMIT)` while the adapter remains CONNECTED is reported as a diagnostic and preserves the route. For example, the UDP adapter drops malformed/oversize datagrams and continues receiving. Such noise during establishment leaves the attempt waiting for a valid ACK or its deadline. A terminal adapter state is fatal; the same diagnostic error reported after the adapter has failed also fails the route. A decoded session-control mismatch is distinct from a dropped transport datagram and rejects its transaction.

## Send bounds and delivery limits

Each admitted application send has its own envelope, original route, completion and byte reservation. Bounds include sends queued for dispatch and those awaiting adapter completion. Versioned wire accounting includes 33 codec header bytes, UTF-8 session/message identifier bytes and payload bytes, plus the 4-byte length prefix for versioned TCP. Both per-frame and total pending-byte limits use that total. Message admission and completion ownership are synchronized; concurrent sends and out-of-order adapter completions cannot transfer one caller's result to another or release the same reservation twice.

An adapter resource-limit send rejection completes that send without failing a healthy route. A fatal send error fails the owned route. On commit, unresolved source sends settle once as CANCELLED and are not replayed on the target; on close, all unresolved sends settle once as CANCELLED. Late adapter callbacks do not alter their results or queue accounting. Cancellation describes local ownership, not proof that bytes were never transmitted or processed remotely. Successful send completion likewise describes adapter completion, not a durable application-level receipt.

The peer's bounded volatile START table controls whether RESUME is accepted. RESUME now carries the session's highest accepted inbound sequence, or -1 if none, rather than an unconditional -1. The value is a receive high-water mark, not a contiguous-delivery acknowledgment or replay request. Peers must tolerate that interpretation. No lossless migration, durable recovery, exactly-once delivery, replay or gap filling is provided.

Incoming application envelopes must match the session ID. The manager suppresses recently seen message IDs and sequences at or below the highest accepted sequence. The bounded seen-ID set is evicted as a whole when full, so an old ID with a newer sequence can be accepted after eviction. Out-of-order lower sequences and missing messages are not recovered. A callback executor may additionally reorder delivery, and queued message callbacks are dropped if their route is no longer active when they execute.

## Verification

`communication/src/test/java/dev/wearos/communication/session/SessionChecks.java` runs the production manager with independent fake adapters, the real SessionWire peer responses and a manually fired scheduler. `SessionTestSupport.java` records callback results for assertions on the test thread. Coverage includes repeated migrations; operation/nonce/session/peer mismatches; setup, connect, capability and control failures; early ACK followed by failed write; cancellation and stale deadlines; source/target failure; policy and actual-capability rejection; unvalidated data; stale source events; recoverable diagnostics; exact TCP/UDP byte limits; 32 concurrent senders; out-of-order and duplicate completions; pending sends on close/commit; callback-executor rejection; and factory/close concurrency.

The isolated Java 8 core/session compile with `-Xlint:all` passed, as did the session executable checks. The full `./communication/run-checks.sh` passed all nine executable suites, including the real TCP/UDP integration demo and failed-target rollback. These are deterministic contract and local loopback checks, not device, sustained-load, real-network loss, energy or Android UI measurements.

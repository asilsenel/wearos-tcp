package dev.wearos.communication.session;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static dev.wearos.communication.session.SessionTestSupport.*;

/** Executable deterministic checks against the production manager and real SessionWire. */
public final class SessionChecks {
    private static int scenarios;

    public static void main(String[] args) throws Exception {
        successAndRepeatedMigrations();
        responseMismatches();
        setupAndControlFailures();
        cancellationAndDeadlines();
        sourceFailureDuringMigration();
        admissionAndCapabilities();
        noUnvalidatedDataAndStaleSource();
        recoverableDiagnostics();
        queueBoundsAndCompletionOwnership();
        concurrentSends();
        closePendingAndLateCallbacks();
        callbackExecutorFailuresAndReentrancy();
        factoryCancellationAndLockFreedom();
        duplicateAndReorderingBehavior();
        System.out.println("PASS: session scenarios=" + scenarios);
    }

    private static void successAndRepeatedMigrations() {
        try (Fixture f = new Fixture()) {
            Adapter previous = f.start();
            check(operations(previous).equals("HELLO PROBE START"), "start protocol");
            Deadline initial = f.timer.latest();
            check(initial.isCancelled(), "synchronous handshake cancels already-armed deadline");
            for (int i = 0; i < 5; i++) {
                Adapter target = f.adapter();
                target.duplicateCompletions = true;
                target.replyBeforeCompletion = i % 2 == 0;
                f.migrate(target).success();
                check(operations(target).equals("HELLO PROBE RESUME"), "handover protocol");
                check(previous.closes == 1, "retired source closed exactly once");
                check(target.closes == 0, "new route remains owned");
                initial.fireDespiteCancellation();
                check(f.manager.state() == SessionManager.State.ACTIVE, "old timer cannot affect new route");
                target.emit(f.data("migration-" + i, i));
                check(f.events.messages.size() == i + 1, "new route remains routable after repeated migration");
                previous = target;
            }
            f.manager.close();
            check(previous.closes == 1, "last route closed");
            f.manager.close();
            check(previous.closes == 1, "idempotent close");
        }
        scenarios++;
    }

    private static String operations(Adapter adapter) {
        StringBuilder result = new StringBuilder();
        for (Write write : adapter.controls) {
            if (result.length() != 0) result.append(' ');
            result.append(SessionWire.parse(write.message).operation);
        }
        return result.toString();
    }

    private static void responseMismatches() {
        for (int mismatch = 0; mismatch < 5; mismatch++) {
            for (boolean migrating : new boolean[] {false, true}) {
                try (Fixture f = new Fixture()) {
                    Adapter source = migrating ? f.start() : null;
                    Adapter candidate = f.adapter();
                    candidate.holdResponses = true;
                    Result result = new Result();
                    if (migrating) f.manager.handover(ENDPOINT, f.configuration, result);
                    else f.manager.start(ENDPOINT, f.configuration, LAB, result);
                    MessageEnvelope request = candidate.latestControl().message;
                    SessionWire.Control control = SessionWire.parse(request);
                    MessageEnvelope response;
                    if (mismatch == 0) {
                        response = SessionWire.reply(SessionWire.request(control.operation, request.getSessionId(),
                                UUID.randomUUID().toString(), -1, 1, 256), "peer", f.peer);
                    } else if (mismatch == 1) {
                        response = SessionWire.reply(SessionWire.request(SessionWire.Operation.PROBE, request.getSessionId(),
                                control.nonce, -1, 1, 256), "peer", f.peer);
                    } else if (mismatch == 2) {
                        MessageEnvelope valid = SessionWire.reply(request, "peer", f.peer);
                        response = new MessageEnvelope(1, "another-session", valid.getMessageId(), 0, 1, valid.getPayload(), 256);
                    } else if (mismatch == 3) {
                        // Initial HELLO sets only transaction-local peer identity; later changes must fail.
                        if (!migrating) {
                            candidate.reply(candidate.latestControl());
                            request = candidate.latestControl().message;
                        }
                        response = SessionWire.reply(request, "impostor", f.peer);
                    } else {
                        response = new MessageEnvelope(1, request.getSessionId(), SessionWire.PREFIX + "broken",
                                0, 1, new byte[8], 256);
                    }
                    candidate.emit(response);
                    result.failure(CommunicationError.Code.PROTOCOL);
                    check(candidate.closes == 1, "mismatched target closed");
                    check(f.manager.state() == (migrating ? SessionManager.State.ACTIVE : SessionManager.State.FAILED),
                            "mismatch has correct rollback/failure");
                    if (source != null) check(source.closes == 0, "healthy source retained");
                    candidate.emit(SessionWire.reply(request, "peer", f.peer));
                    f.timer.latest().fireDespiteCancellation();
                    result.failure(CommunicationError.Code.PROTOCOL);
                }
                scenarios++;
            }
        }
    }

    private static void setupAndControlFailures() {
        // Factory null/throw, configure, connect throw/completion and capability getter failures.
        for (int mode = 0; mode < 7; mode++) {
            for (boolean migrating : new boolean[] {false, true}) {
                try (Fixture f = new Fixture()) {
                    Adapter source = migrating ? f.start() : null;
                    Adapter target = f.adapter();
                    if (mode == 0) f.factory.throwAt = f.factory.calls;
                    if (mode == 1) f.factory.nullAt = f.factory.calls;
                    if (mode == 2) target.throwConfigure = true;
                    if (mode == 3) target.throwConnect = true;
                    if (mode == 4) target.connectError = error(CommunicationError.Code.IO);
                    if (mode == 5) target.throwCapabilities = true;
                    if (mode == 6) target.state = ProtocolAdapter.State.DISCONNECTED;
                    Result result = new Result();
                    if (migrating) f.manager.handover(ENDPOINT, f.configuration, result);
                    else f.manager.start(ENDPOINT, f.configuration, LAB, result);
                    result.failure(mode == 6 ? CommunicationError.Code.INELIGIBLE : CommunicationError.Code.IO);
                    check(target.closes == (mode < 2 ? 0 : 1), "setup cleanup");
                    if (source != null) check(source.closes == 0, "setup failure retains healthy source");
                    check(f.manager.state() == (migrating ? SessionManager.State.ACTIVE : SessionManager.State.FAILED),
                            "setup failure settles state");
                }
                scenarios++;
            }
        }
        for (boolean migrating : new boolean[] {false, true}) {
            SessionWire.Operation[] operations = migrating
                    ? new SessionWire.Operation[] {SessionWire.Operation.HELLO, SessionWire.Operation.PROBE, SessionWire.Operation.RESUME}
                    : new SessionWire.Operation[] {SessionWire.Operation.HELLO, SessionWire.Operation.PROBE, SessionWire.Operation.START};
            for (SessionWire.Operation operation : operations) {
                for (int mode = 0; mode < 3; mode++) {
                    try (Fixture f = new Fixture()) {
                        Adapter source = migrating ? f.start() : null;
                        Adapter target = f.adapter();
                        if (mode == 0) target.throwOperation = operation;
                        if (mode == 1) {
                            target.failOperation = operation;
                            target.replyBeforeCompletion = true; // ACK cannot override a failed write.
                        }
                        if (mode == 2) target.rejectOperation = operation;
                        Result result = new Result();
                        if (migrating) f.manager.handover(ENDPOINT, f.configuration, result);
                        else f.manager.start(ENDPOINT, f.configuration, LAB, result);
                        result.failure(mode == 2 ? CommunicationError.Code.PROTOCOL : CommunicationError.Code.IO);
                        check(target.closes == 1, "failed control target closed once");
                        if (source != null) check(source.closes == 0, "control failure preserves source");
                    }
                    scenarios++;
                }
            }
        }
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            f.factory.adapters.add(source);
            f.migrate(source).failure(CommunicationError.Code.INELIGIBLE);
            check(source.closes == 0 && source.configures == 1, "duplicate factory identity must not touch source");
            check(f.manager.state() == SessionManager.State.ACTIVE, "duplicate factory target rolls back");
        }
        scenarios++;
    }

    private static void cancellationAndDeadlines() {
        for (int mode = 0; mode < 4; mode++) {
            try (Fixture f = new Fixture()) {
                Adapter source = f.start();
                Adapter target = f.adapter();
                target.holdResponses = true;
                Result result = f.migrate(target);
                Deadline stale = f.timer.latest();
                result.pending();
                if (mode == 0) f.manager.cancelHandover();
                if (mode == 1) stale.fire();
                if (mode == 2) target.fail();
                if (mode == 3) {
                    f.manager.close();
                    check(source.closes == 1, "close cancels source too");
                }
                CommunicationError.Code expected = mode == 1 ? CommunicationError.Code.TIMEOUT
                        : mode == 2 ? CommunicationError.Code.IO : CommunicationError.Code.CANCELLED;
                result.failure(expected);
                check(target.closes == 1, "cancel target closes once");
                stale.fireDespiteCancellation();
                target.reply(target.latestControl());
                target.fail();
                result.failure(expected);
                if (mode != 3) {
                    check(source.closes == 0 && f.manager.state() == SessionManager.State.ACTIVE, "cancel preserves source");
                    Adapter next = f.adapter();
                    next.holdResponses = true;
                    Result nextResult = f.migrate(next);
                    stale.fireDespiteCancellation();
                    nextResult.pending();
                    f.manager.cancelHandover();
                    nextResult.failure(CommunicationError.Code.CANCELLED);
                }
            }
            scenarios++;
        }
        for (int mode = 0; mode < 3; mode++) {
            try (Fixture f = new Fixture()) {
                Adapter target = f.adapter();
                target.deferConnect = true;
                if (mode == 1) f.timer.reject = true;
                if (mode == 2) f.timer.immediate = true;
                Result result = new Result();
                f.manager.start(ENDPOINT, f.configuration, LAB, result);
                if (mode == 0) f.timer.latest().fire();
                result.failure(mode == 1 ? CommunicationError.Code.RESOURCE_LIMIT : CommunicationError.Code.TIMEOUT);
                check(f.manager.state() == SessionManager.State.FAILED, "start deadline failure settles state");
                check(target.connects == (mode == 0 ? 1 : 0), "deadline armed before setup");
                if (mode == 0) {
                    target.finishConnect(null);
                    result.failure(CommunicationError.Code.TIMEOUT);
                    check(target.controls.isEmpty(), "late connect cannot send controls");
                }
            }
            scenarios++;
        }
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            f.adapter();
            f.timer.reject = true;
            Result result = new Result();
            f.manager.handover(ENDPOINT, f.configuration, result);
            result.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(source.closes == 0 && f.manager.state() == SessionManager.State.ACTIVE, "handover scheduler rejection rolls back");
        }
        scenarios++;
    }

    private static void sourceFailureDuringMigration() {
        for (boolean targetFirst : new boolean[] {false, true}) {
            try (Fixture f = new Fixture()) {
                Adapter source = f.start();
                Adapter target = f.adapter();
                target.holdResponses = true;
                Result result = f.migrate(target);
                if (targetFirst) target.fail();
                source.fail();
                if (!targetFirst) target.fail();
                result.failure(CommunicationError.Code.IO);
                check(f.manager.state() == SessionManager.State.FAILED, "dead source cannot be a rollback destination");
                check(source.closes == 1 && target.closes == 1, "both failed routes closed once");
                target.reply(target.latestControl());
                check(f.manager.state() == SessionManager.State.FAILED, "late target ACK cannot revive dead session");
            }
            scenarios++;
        }
    }

    private static void admissionAndCapabilities() {
        for (int mode = 0; mode < 7; mode++) {
            try (Fixture f = new Fixture(config(true, 4, 2048), INLINE)) {
                Adapter source = f.start();
                Adapter target = f.adapter();
                target.advertised = mode == 0 ? new ProtocolCapabilities(false, true, true, true, 256)
                        : mode == 1 ? new ProtocolCapabilities(true, false, false, true, 256)
                        : mode == 2 ? new ProtocolCapabilities(true, true, true, false, 256)
                        : mode == 3 ? new ProtocolCapabilities(true, true, true, true, 255)
                        : new ProtocolCapabilities(true, true, true, true, 256);
                Result result = new Result();
                CommunicationConfiguration candidate = mode == 4 ? config(false, 4, 2048) : f.configuration;
                if (mode == 5) {
                    // An ordered configuration requires an actual ordered adapter.
                    candidate = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                            CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                            CommunicationConfiguration.Delivery.ORDERED, 256, 4, 2048);
                    target.advertised = new ProtocolCapabilities(true, true, false, true, 256);
                }
                if (mode == 6) {
                    candidate = new CommunicationConfiguration(CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE,
                            CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                            CommunicationConfiguration.Delivery.RELIABLE, 256, 4, 2048);
                }
                f.manager.handover(ENDPOINT, candidate, result);
                result.failure(CommunicationError.Code.INELIGIBLE);
                check(f.manager.state() == SessionManager.State.ACTIVE && source.closes == 0, "capability failure retains secure source");
                check(target.controls.isEmpty(), "ineligible capability never reaches handshake");
            }
            scenarios++;
        }
        CommunicationPolicy[] policies = {
            new CommunicationPolicy(false, false, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
            new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.ORDERED),
            new CommunicationPolicy(true, false, true, CommunicationConfiguration.Delivery.BEST_EFFORT)
        };
        for (CommunicationPolicy policy : policies) {
            try (Fixture f = new Fixture()) {
                f.adapter();
                Result result = new Result();
                f.manager.start(ENDPOINT, f.configuration, policy, result);
                result.failure(CommunicationError.Code.INELIGIBLE);
                check(f.factory.calls == 0 && f.manager.state() == SessionManager.State.NEW, "policy enforced before factory");
            }
            scenarios++;
        }
        try (Fixture f = new Fixture(config(true, 4, 2048), INLINE)) {
            Adapter adapter = f.adapter();
            adapter.advertised = new ProtocolCapabilities(false, true, true, true, 256);
            Result result = new Result();
            f.manager.start(ENDPOINT, f.configuration, LAB, result);
            result.failure(CommunicationError.Code.INELIGIBLE);
            check(f.manager.state() == SessionManager.State.FAILED, "requested secure start requires actual security even in lab");
        }
        scenarios++;
    }

    private static void noUnvalidatedDataAndStaleSource() {
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            source.emit(f.data("source-first", 0));
            Adapter target = f.adapter();
            target.holdResponses = true;
            Result result = f.migrate(target);
            for (int stage = 0; stage < 3; stage++) {
                target.emit(f.data("unvalidated-" + stage, 100 + stage));
                check(f.events.messages.size() == stage + 1, "target data never delivered before validation");
                source.emit(f.data("source-during-" + stage, stage + 1));
                target.reply(target.latestControl());
            }
            result.success();
            check(source.closes == 1, "commit closes retired source reader");
            source.emit(f.data("stale-source", 1000));
            source.fail();
            target.emit(f.data("new-route", 4));
            check(f.events.messages.size() == 5, "stale source cannot deliver or advance sequence");
            check(f.manager.state() == SessionManager.State.ACTIVE, "stale source failure ignored");
        }
        try (Fixture f = new Fixture()) {
            Adapter initial = f.adapter();
            initial.holdResponses = true;
            Result start = new Result();
            f.manager.start(ENDPOINT, f.configuration, LAB, start);
            initial.emit(f.data("before-start", 999));
            check(f.events.messages.isEmpty(), "initial route also quarantined");
            f.manager.close();
            start.failure(CommunicationError.Code.CANCELLED);
        }
        scenarios += 2;
    }

    private static void recoverableDiagnostics() {
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            source.diagnostic(CommunicationError.Code.PROTOCOL);
            check(f.manager.state() == SessionManager.State.ACTIVE && source.closes == 0, "malformed active packet is diagnostic");
            Adapter target = f.adapter();
            target.holdResponses = true;
            Result result = f.migrate(target);
            target.diagnostic(CommunicationError.Code.PROTOCOL);
            result.pending();
            check(target.closes == 0 && f.manager.state() == SessionManager.State.HANDING_OVER, "handshake noise preserves deadline");
            for (int i = 0; i < 3; i++) target.reply(target.latestControl());
            result.success();
            check(f.events.errors.size() == 2, "diagnostics reported");
            target.state = ProtocolAdapter.State.FAILED;
            target.diagnostic(CommunicationError.Code.PROTOCOL);
            check(f.manager.state() == SessionManager.State.FAILED, "same error is fatal when transport actually failed");
        }
        scenarios++;
    }

    private static void queueBoundsAndCompletionOwnership() {
        try (Fixture f = new Fixture(config(false, 2, 220), INLINE)) {
            Adapter source = f.start();
            source.holdApplications = true;
            Result first = new Result(), second = new Result(), third = new Result();
            f.manager.send(new byte[] {1}, first); // 33 + 36 + 36 + 4 + 1 = 110 bytes.
            f.manager.send(new byte[] {2}, second);
            f.manager.send(new byte[] {3}, third);
            first.pending();
            second.pending();
            third.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(source.applications.size() == 2, "message and byte bounds include inflight");
            source.applications.get(1).finish(error(CommunicationError.Code.RESOURCE_LIMIT));
            second.failure(CommunicationError.Code.RESOURCE_LIMIT);
            first.pending();
            source.applications.get(1).finish(null);
            Result fourth = new Result(), fifth = new Result();
            f.manager.send(new byte[] {4}, fourth);
            f.manager.send(new byte[] {5}, fifth);
            fifth.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(source.applications.size() == 3, "duplicate callbacks cannot release another send's capacity");
            source.applications.get(0).finish(null);
            first.success();
            source.applications.get(2).finish(null);
            fourth.success();
            check(f.manager.state() == SessionManager.State.ACTIVE, "resource rejection does not fail route");
        }
        try (Fixture f = new Fixture(config(false, 5, 219), INLINE)) {
            Adapter source = f.start();
            source.holdApplications = true;
            Result first = new Result(), second = new Result();
            f.manager.send(new byte[] {1}, first);
            f.manager.send(new byte[] {2}, second);
            second.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(source.applications.size() == 1, "TCP framing bytes counted at one-byte boundary");
        }
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            Result exact = new Result(), over = new Result(), missing = new Result();
            f.manager.send(new byte[147], exact); // Full TCP frame exactly 256.
            f.manager.send(new byte[148], over);
            f.manager.send(null, missing);
            exact.success();
            over.failure(CommunicationError.Code.RESOURCE_LIMIT);
            missing.failure(CommunicationError.Code.RESOURCE_LIMIT);
            source.applicationError = error(CommunicationError.Code.RESOURCE_LIMIT);
            Result resource = new Result();
            f.manager.send(new byte[1], resource);
            resource.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(f.manager.state() == SessionManager.State.ACTIVE, "adapter resource rejection preserves connection");
            source.throwApplication = true;
            Result fatal = new Result();
            f.manager.send(new byte[1], fatal);
            fatal.failure(CommunicationError.Code.IO);
            check(f.manager.state() == SessionManager.State.FAILED && source.closes == 1, "send exception fails route and settles owner");
        }
        // UDP has no TCP prefix; use the same stable APIs, not a transport stub.
        CommunicationConfiguration udp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.BEST_EFFORT, 256, 3, 211);
        try (Fixture f = new Fixture(udp, INLINE)) {
            Adapter source = f.start();
            source.holdApplications = true;
            Result first = new Result(), second = new Result();
            f.manager.send(new byte[1], first); // 106 bytes.
            f.manager.send(new byte[1], second);
            second.failure(CommunicationError.Code.RESOURCE_LIMIT);
            check(source.applications.size() == 1, "UDP encoded bytes are bounded without prefix");
        }
        scenarios += 4;
    }

    private static void concurrentSends() throws Exception {
        try (Fixture f = new Fixture(config(false, 16, 1760), INLINE)) {
            Adapter source = f.start();
            source.holdApplications = true;
            final Result[] results = new Result[32];
            final CountDownLatch release = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<Thread>();
            for (int i = 0; i < results.length; i++) {
                final int index = i;
                results[i] = new Result();
                Thread thread = new Thread(new Runnable() {
                    public void run() {
                        try { release.await(); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
                        f.manager.send(new byte[] {(byte) index}, results[index]);
                    }
                });
                threads.add(thread);
                thread.start();
            }
            release.countDown();
            for (Thread thread : threads) { thread.join(2000); check(!thread.isAlive(), "concurrent send did not stall"); }
            check(source.applications.size() == 16, "exact concurrent admission bound");
            boolean[] accepted = new boolean[32];
            for (int i = source.applications.size() - 1; i >= 0; i--) {
                Write write = source.applications.get(i);
                int owner = write.message.getPayload()[0];
                accepted[owner] = true;
                write.finish(owner % 2 == 0 ? null : error(CommunicationError.Code.RESOURCE_LIMIT));
                write.finish(error(CommunicationError.Code.IO)); // Late duplicate must be inert.
                if (owner % 2 == 0) results[owner].success();
                else results[owner].failure(CommunicationError.Code.RESOURCE_LIMIT);
            }
            for (int i = 0; i < results.length; i++) {
                if (!accepted[i]) results[i].failure(CommunicationError.Code.RESOURCE_LIMIT);
                check(results[i].count() == 1, "every concurrent caller owns exactly one completion");
            }
            check(f.manager.state() == SessionManager.State.ACTIVE, "late duplicate fatal completions ignored");
        }
        scenarios++;
    }

    private static void closePendingAndLateCallbacks() {
        for (boolean migrate : new boolean[] {false, true}) {
            try (Fixture f = new Fixture(config(false, 2, 220), INLINE)) {
                Adapter source = f.start();
                source.holdApplications = true;
                Result first = new Result(), second = new Result();
                f.manager.send(new byte[1], first);
                f.manager.send(new byte[1], second);
                Adapter target = migrate ? f.adapter() : null;
                Result handover = null;
                if (migrate) {
                    handover = f.migrate(target);
                    handover.success();
                    check(source.closes == 1, "migration closes source with inflight sends");
                } else {
                    f.manager.close();
                }
                first.failure(CommunicationError.Code.CANCELLED);
                second.failure(CommunicationError.Code.CANCELLED);
                for (Write write : source.applications) { write.finish(null); write.finish(error(CommunicationError.Code.IO)); }
                first.failure(CommunicationError.Code.CANCELLED);
                second.failure(CommunicationError.Code.CANCELLED);
                if (migrate) {
                    Result fresh = new Result();
                    f.manager.send(new byte[1], fresh);
                    fresh.success();
                    check(target.applications.size() == 1, "source writes not replayed and capacity released exactly once");
                }
                f.manager.close();
                check(source.closes == 1, "source closed once despite late callbacks");
                Result closed = new Result();
                f.manager.send(new byte[1], closed);
                closed.failure(CommunicationError.Code.CLOSED);
            }
            scenarios++;
        }
    }

    private static void callbackExecutorFailuresAndReentrancy() {
        for (int mode = 0; mode < 3; mode++) {
            final int behavior = mode;
            final List<Runnable> queued = new ArrayList<Runnable>();
            Executor executor = new Executor() {
                public void execute(Runnable task) {
                    if (behavior == 1) task.run();
                    if (behavior == 2) queued.add(task);
                    throw new RejectedExecutionException("injected callback rejection");
                }
            };
            try (Fixture f = new Fixture(config(), executor)) {
                f.start();
                Result result = new Result();
                f.manager.send(new byte[1], result);
                result.success();
                f.manager.close();
                for (Runnable task : queued) { task.run(); task.run(); }
                result.success();
            }
            scenarios++;
        }
        final SessionManager[] holder = new SessionManager[1];
        final Result result = new Result();
        final AtomicBoolean closeObserved = new AtomicBoolean();
        Timer timer = new Timer();
        Factory factory = new Factory();
        SessionManager.Listener listener = new SessionManager.Listener() {
            public void onStateChanged(SessionManager.State state) {
                if (state == SessionManager.State.CONNECTING) holder[0].close();
                if (state == SessionManager.State.CLOSED) closeObserved.set(true);
                throw new IllegalStateException("client callback failure");
            }
            public void onMessage(MessageEnvelope message) { }
            public void onError(CommunicationError error, SessionManager.Stage stage) { }
        };
        holder[0] = new SessionManager(factory, CLOCK, timer, INLINE, listener, 2);
        holder[0].start(ENDPOINT, config(), LAB, result);
        result.failure(CommunicationError.Code.CANCELLED);
        check(holder[0].state() == SessionManager.State.CLOSED && factory.calls == 0 && closeObserved.get(),
                "reentrant throwing listener cannot strand operation or revive setup");
        timer.shutdownNow();
        scenarios++;
    }

    private static void factoryCancellationAndLockFreedom() throws Exception {
        factoryCancellationAndLockFreedom(false);
        factoryCancellationAndLockFreedom(true);
    }

    private static void factoryCancellationAndLockFreedom(final boolean reusedSource) throws Exception {
        final Timer timer = new Timer();
        final Peer peer = new Peer();
        final Adapter source = new Adapter(peer), target = new Adapter(peer);
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicBoolean lockFree = new AtomicBoolean(true);
        final SessionManager[] holder = new SessionManager[1];
        final int[] calls = {0};
        SessionManager.AdapterFactory factory = new SessionManager.AdapterFactory() {
            public ProtocolAdapter create(CommunicationConfiguration configuration) {
                if (calls[0]++ == 0) return source;
                entered.countDown();
                try { if (!release.await(2, TimeUnit.SECONDS)) lockFree.set(false); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); lockFree.set(false); }
                return reusedSource ? source : target;
            }
        };
        source.onConfigure = new Runnable() {
            public void run() {
                Thread probe = new Thread(new Runnable() { public void run() { holder[0].state(); } });
                probe.start();
                try { probe.join(1000); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                if (probe.isAlive()) lockFree.set(false);
            }
        };
        holder[0] = new SessionManager(factory, CLOCK, timer, new Events());
        Result start = new Result(), migration = new Result();
        holder[0].start(ENDPOINT, config(), LAB, start);
        start.success();
        Thread worker = new Thread(new Runnable() {
            public void run() { holder[0].handover(ENDPOINT, config(), migration); }
        });
        worker.start();
        check(entered.await(2, TimeUnit.SECONDS), "factory entered");
        holder[0].close();
        check(holder[0].state() == SessionManager.State.CLOSED, "close can acquire gate during external factory");
        release.countDown();
        worker.join(2000);
        check(!worker.isAlive() && lockFree.get(), "external calls do not hold gate");
        migration.failure(CommunicationError.Code.CANCELLED);
        check(source.closes == 1 && target.closes == (reusedSource ? 0 : 1) && target.connects == 0,
                "late factory result retired; borrowed source must not be closed twice");
        timer.shutdownNow();
        scenarios++;
    }

    private static void duplicateAndReorderingBehavior() {
        try (Fixture f = new Fixture()) {
            Adapter source = f.start();
            source.emit(f.data("a", 2));
            source.emit(f.data("older", 1));
            source.emit(f.data("a", 3));
            source.emit(f.data("b", 4));
            source.emit(f.data("c", 5));
            source.emit(f.data("a", 6)); // Seen-ID set was evicted as a whole at its bound.
            source.emit(f.data("new-id-old-sequence", 5));
            check(f.events.messages.size() == 4, "bounded ID suppression and monotonic sequence filtering");
            MessageEnvelope foreign = new MessageEnvelope(1, "foreign", "foreign", 1000, 1, new byte[1], 256);
            source.emit(foreign);
            source.emit(f.data("d", 7));
            check(f.events.messages.size() == 5, "foreign session cannot advance receive high-water mark");
        }
        scenarios++;
    }
}

package dev.wearos.communication.session;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns one logical versioned session. The gate protects ownership, never adapter
 * calls or client callbacks. A serial effect pump handles synchronous adapter
 * callbacks without recursion. Dependencies remain caller owned.
 */
public final class SessionManager implements AutoCloseable {
    public enum State { NEW, CONNECTING, ACTIVE, HANDING_OVER, CLOSED, FAILED }
    public enum Stage { SOURCE, TARGET, PEER_HELLO, PEER_PROBE, PEER_SESSION, SEND, CLOSE }
    public interface AdapterFactory { ProtocolAdapter create(CommunicationConfiguration configuration); }
    public interface LegacyAdapterFactory { ProtocolAdapter create(); }
    public interface Listener {
        void onStateChanged(State state);
        void onMessage(MessageEnvelope message);
        void onError(CommunicationError error, Stage stage);
    }
    public interface Completion { void onComplete(CommunicationError error); }

    private final Object gate = new Object();
    private final AdapterFactory factory;
    private final MonotonicClock clock;
    private final ScheduledExecutorService scheduler;
    private final Executor callbacks;
    private final Listener listener;
    private final int maxSeen;
    private final String sessionId = UUID.randomUUID().toString();
    private final ArrayDeque<Runnable> effects = new ArrayDeque<Runnable>();
    private final Set<PendingSend> pending = new LinkedHashSet<PendingSend>();
    private final Set<String> seen = new HashSet<String>();
    private boolean pumping;
    private State state = State.NEW;
    private CommunicationPolicy policy;
    private Route active;
    private Txn transaction;
    private String peerId;
    private long generation;
    private long nextSequence;
    private long highestSequence = -1;
    private long outstandingBytes;

    /** Route identity survives establishment and all subsequent migration attempts. */
    private static final class Route {
        final long generation;
        final CommunicationConfiguration configuration;
        final ProtocolAdapter.Endpoint endpoint;
        ProtocolAdapter adapter;
        boolean live = true;
        boolean validated;
        boolean secure;
        boolean closeQueued;

        Route(long generation, CommunicationConfiguration configuration, ProtocolAdapter.Endpoint endpoint) {
            this.generation = generation;
            this.configuration = configuration;
            this.endpoint = endpoint;
        }
    }

    /** Exactly one establishment operation, completion and deadline token. */
    private static final class Txn {
        final Route route;
        final Route source;
        final boolean migrating;
        final Completion completion;
        ScheduledFuture<?> timeout;
        boolean settled;
        boolean connected;
        String peer;
        Exchange exchange;

        Txn(Route route, Route source, boolean migrating, Completion completion) {
            this.route = route;
            this.source = source;
            this.migrating = migrating;
            this.completion = completion;
        }
    }

    /** Both the successful write and matching peer ACK are required to advance. */
    private static final class Exchange {
        final SessionWire.Operation operation;
        final String nonce = UUID.randomUUID().toString();
        boolean sent;
        boolean acknowledged;
        boolean advanced;

        Exchange(SessionWire.Operation operation) { this.operation = operation; }
    }

    private static final class PendingSend {
        final Route route;
        final MessageEnvelope message;
        final long bytes;
        final Completion completion;
        boolean settled;

        PendingSend(Route route, MessageEnvelope message, long bytes, Completion completion) {
            this.route = route;
            this.message = message;
            this.bytes = bytes;
            this.completion = completion;
        }
    }

    public SessionManager(AdapterFactory factory, MonotonicClock clock, ScheduledExecutorService scheduler,
                          Executor callbacks, Listener listener, int maxSeenMessages) {
        if (factory == null || clock == null || scheduler == null || callbacks == null
                || listener == null || maxSeenMessages < 1) {
            throw new IllegalArgumentException("manager dependencies required");
        }
        this.factory = factory;
        this.clock = clock;
        this.scheduler = scheduler;
        this.callbacks = callbacks;
        this.listener = listener;
        this.maxSeen = maxSeenMessages;
    }

    public SessionManager(final LegacyAdapterFactory factory, MonotonicClock clock,
                          ScheduledExecutorService scheduler, Executor callbacks,
                          Listener listener, int maxSeenMessages) {
        this(adapt(factory), clock, scheduler, callbacks, listener, maxSeenMessages);
    }

    private static AdapterFactory adapt(final LegacyAdapterFactory factory) {
        if (factory == null) throw new IllegalArgumentException("factory required");
        return new AdapterFactory() {
            public ProtocolAdapter create(CommunicationConfiguration configuration) { return factory.create(); }
        };
    }

    public SessionManager(AdapterFactory factory, MonotonicClock clock, ScheduledExecutorService scheduler,
                          Listener listener) {
        this(factory, clock, scheduler, new Executor() {
            public void execute(Runnable task) { task.run(); }
        }, listener, 1024);
    }

    public State state() { synchronized (gate) { return state; } }
    public String sessionId() { return sessionId; }

    public void start(ProtocolAdapter.Endpoint endpoint, CommunicationConfiguration configuration,
                      CommunicationPolicy policy, Completion completion) {
        synchronized (gate) {
            if (state != State.NEW) {
                completeLocked(completion, error(CommunicationError.Code.CLOSED, "session already started"));
            } else if (endpoint == null || !eligible(configuration, policy, false)) {
                completeLocked(completion, error(CommunicationError.Code.INELIGIBLE, "configuration is not eligible"));
            } else {
                this.policy = policy;
                beginLocked(endpoint, configuration, false, completion);
            }
        }
        pump();
    }

    public void handover(ProtocolAdapter.Endpoint endpoint, CommunicationConfiguration configuration,
                         Completion completion) {
        synchronized (gate) {
            if (state != State.ACTIVE) {
                completeLocked(completion, error(CommunicationError.Code.CLOSED, "session is not active"));
            } else if (endpoint == null || !eligible(configuration, policy, true)
                    || (active.secure && configuration.getSecurityMode()
                    != CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED)) {
                completeLocked(completion, error(CommunicationError.Code.INELIGIBLE, "handover violates session policy"));
            } else {
                beginLocked(endpoint, configuration, true, completion);
            }
        }
        pump();
    }

    private void beginLocked(ProtocolAdapter.Endpoint endpoint, CommunicationConfiguration configuration,
                             boolean migrating, Completion completion) {
        final Txn txn = new Txn(new Route(++generation, configuration, endpoint), active, migrating, completion);
        transaction = txn;
        changeStateLocked(migrating ? State.HANDING_OVER : State.CONNECTING);
        effects.add(new Runnable() { public void run() { arm(txn); } });
        effects.add(new Runnable() { public void run() { setup(txn); } });
    }

    private void arm(final Txn txn) {
        synchronized (gate) { if (!currentLocked(txn)) return; }
        try {
            ScheduledFuture<?> future = scheduler.schedule(new Runnable() {
                public void run() {
                    synchronized (gate) {
                        rejectLocked(txn, error(CommunicationError.Code.TIMEOUT, "session operation timed out"),
                                setupStage(txn));
                    }
                    pump();
                }
            }, txn.route.endpoint.getTimeoutMillis(), TimeUnit.MILLISECONDS);
            if (future == null) throw new IllegalStateException("scheduler returned no deadline");
            boolean cancel;
            synchronized (gate) {
                cancel = !currentLocked(txn);
                if (!cancel) txn.timeout = future;
            }
            if (cancel) cancelFuture(future);
        } catch (RuntimeException failure) {
            reject(txn, error(CommunicationError.Code.RESOURCE_LIMIT, "cannot schedule session deadline"), setupStage(txn));
        }
    }

    private void setup(final Txn txn) {
        synchronized (gate) { if (!currentLocked(txn)) return; }
        ProtocolAdapter adapter = null;
        boolean owned = false;
        try {
            adapter = factory.create(txn.route.configuration);
            if (adapter == null) throw new IllegalStateException("factory returned no adapter");
            synchronized (gate) {
                // A reused live source still belongs to the source.
                if (txn.source != null && txn.source.adapter == adapter) {
                    rejectLocked(txn, error(CommunicationError.Code.INELIGIBLE, "factory reused the source adapter"), Stage.TARGET);
                    return;
                }
                txn.route.adapter = adapter;
                owned = true;
                if (!currentLocked(txn)) {
                    retireLocked(txn.route, cancelled("operation ended during factory setup"));
                    return;
                }
            }
            if (adapter.state() != ProtocolAdapter.State.NEW) {
                reject(txn, error(CommunicationError.Code.INELIGIBLE, "factory must return a fresh adapter"), setupStage(txn));
                return;
            }
            adapter.configure(txn.route.configuration);
            synchronized (gate) { if (!currentLocked(txn)) return; }
            adapter.connect(txn.route.endpoint, new AdapterListener(txn.route), new ProtocolAdapter.Completion() {
                public void onComplete(CommunicationError failure) { connected(txn, failure); }
            });
        } catch (RuntimeException failure) {
            reject(txn, error(CommunicationError.Code.IO, "adapter setup failed"), setupStage(txn));
            if (adapter != null && !owned) safeClose(adapter);
        }
    }

    private void connected(final Txn txn, CommunicationError failure) {
        synchronized (gate) {
            if (!currentLocked(txn) || txn.connected) return;
            txn.connected = true;
            if (failure != null) rejectLocked(txn, failure, setupStage(txn));
            else effects.add(new Runnable() { public void run() { validateCapabilities(txn); } });
        }
        pump();
    }

    private void validateCapabilities(Txn txn) {
        synchronized (gate) { if (!currentLocked(txn)) return; }
        try {
            ProtocolCapabilities caps = txn.route.adapter.capabilities();
            ProtocolAdapter.State adapterState = txn.route.adapter.state();
            synchronized (gate) {
                if (!currentLocked(txn)) return;
                CommunicationConfiguration config = txn.route.configuration;
                boolean needsSecure = policy.requiresAuthenticatedEncryption()
                        || config.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                        || (active != null && active.secure);
                if (caps == null || adapterState != ProtocolAdapter.State.CONNECTED
                        || !caps.supportsSessionMigration() || caps.getMaxMessageBytes() < config.getMaxMessageBytes()
                        || !supportsDelivery(caps, config.getDelivery())
                        || !supportsDelivery(caps, policy.getMinimumDelivery())
                        || (needsSecure && !caps.hasAuthenticatedEncryption())
                        || (!caps.hasAuthenticatedEncryption() && !policy.allowsInsecureLanOrTest())) {
                    rejectLocked(txn, error(CommunicationError.Code.INELIGIBLE, "connected adapter violates session policy"), setupStage(txn));
                } else {
                    txn.route.secure = caps.hasAuthenticatedEncryption();
                    controlLocked(txn, SessionWire.Operation.HELLO);
                }
            }
        } catch (RuntimeException failure) {
            reject(txn, error(CommunicationError.Code.IO, "cannot inspect connected adapter"), setupStage(txn));
        }
    }

    private void controlLocked(final Txn txn, SessionWire.Operation operation) {
        final Exchange exchange = new Exchange(operation);
        txn.exchange = exchange;
        effects.add(new Runnable() { public void run() { sendControl(txn, exchange); } });
    }

    private void sendControl(final Txn txn, final Exchange exchange) {
        final long lastReceived;
        synchronized (gate) {
            if (!currentLocked(txn) || txn.exchange != exchange) return;
            lastReceived = highestSequence;
        }
        try {
            MessageEnvelope request = SessionWire.request(exchange.operation, sessionId, exchange.nonce,
                    lastReceived, clock.nanoTime(), txn.route.configuration.getMaxMessageBytes());
            if (encodedBytes(request, txn.route.configuration) > txn.route.configuration.getMaxMessageBytes()) {
                reject(txn, error(CommunicationError.Code.RESOURCE_LIMIT, "control frame exceeds configured bound"), stage(exchange.operation));
                return;
            }
            txn.route.adapter.send(request, new ProtocolAdapter.Completion() {
                public void onComplete(CommunicationError failure) { controlSent(txn, exchange, failure); }
            });
        } catch (RuntimeException failure) {
            reject(txn, error(CommunicationError.Code.IO, "control send failed"), stage(exchange.operation));
        }
    }

    private void controlSent(Txn txn, Exchange exchange, CommunicationError failure) {
        synchronized (gate) {
            if (!currentLocked(txn) || txn.exchange != exchange || exchange.sent) return;
            if (failure != null) rejectLocked(txn, failure, stage(exchange.operation));
            else { exchange.sent = true; advanceLocked(txn, exchange); }
        }
        pump();
    }

    private void controlReceivedLocked(Txn txn, MessageEnvelope message) {
        Exchange exchange = txn.exchange;
        if (exchange == null) return;
        final SessionWire.Control control;
        try { control = SessionWire.parse(message); }
        catch (RuntimeException malformed) {
            rejectLocked(txn, error(CommunicationError.Code.PROTOCOL, "malformed session control"), stage(exchange.operation));
            return;
        }
        if (!sessionId.equals(message.getSessionId()) || control.operation != exchange.operation
                || !exchange.nonce.equals(control.nonce) || control.response != SessionWire.Response.ACK
                || (peerId != null && !peerId.equals(control.peerId))
                || (txn.peer != null && !txn.peer.equals(control.peerId))) {
            rejectLocked(txn, error(CommunicationError.Code.PROTOCOL, "session control response mismatch or rejection"), stage(exchange.operation));
            return;
        }
        txn.peer = control.peerId;
        exchange.acknowledged = true;
        advanceLocked(txn, exchange);
    }

    private void advanceLocked(Txn txn, Exchange exchange) {
        if (!exchange.sent || !exchange.acknowledged || exchange.advanced) return;
        exchange.advanced = true;
        if (exchange.operation == SessionWire.Operation.HELLO) {
            controlLocked(txn, SessionWire.Operation.PROBE);
        } else if (exchange.operation == SessionWire.Operation.PROBE) {
            controlLocked(txn, txn.migrating ? SessionWire.Operation.RESUME : SessionWire.Operation.START);
        } else {
            Route previous = active;
            active = txn.route;
            active.validated = true;
            peerId = txn.peer;
            settleTxnLocked(txn, null);
            changeStateLocked(State.ACTIVE);
            // Retired source writes are never replayed. Delivery may be ambiguous.
            if (previous != null) retireLocked(previous, cancelled("source retired after handover"));
        }
    }

    public void cancelHandover() {
        synchronized (gate) {
            if (transaction != null && transaction.migrating) {
                rejectLocked(transaction, cancelled("handover cancelled"), Stage.TARGET);
            }
        }
        pump();
    }

    public void send(byte[] payload, Completion completion) {
        long now;
        try { now = clock.nanoTime(); }
        catch (RuntimeException failure) {
            synchronized (gate) { completeLocked(completion, error(CommunicationError.Code.IO, "clock failed")); }
            pump();
            return;
        }
        synchronized (gate) {
            if (!routableLocked(active)) {
                completeLocked(completion, error(CommunicationError.Code.CLOSED, "session is not active"));
            } else if (payload == null || pending.size() >= active.configuration.getMaxQueuedMessages()) {
                completeLocked(completion, error(CommunicationError.Code.RESOURCE_LIMIT, "outbound queue full or payload missing"));
            } else {
                try {
                    MessageEnvelope message = new MessageEnvelope(1, sessionId, UUID.randomUUID().toString(),
                            nextSequence, now, payload, active.configuration.getMaxMessageBytes());
                    long bytes = encodedBytes(message, active.configuration);
                    if (bytes > active.configuration.getMaxMessageBytes()
                            || bytes > active.configuration.getMaxQueuedBytes() - outstandingBytes) {
                        completeLocked(completion, error(CommunicationError.Code.RESOURCE_LIMIT, "outbound byte bound exceeded"));
                    } else {
                        final PendingSend send = new PendingSend(active, message, bytes, completion);
                        nextSequence++;
                        pending.add(send);
                        outstandingBytes += bytes;
                        effects.add(new Runnable() { public void run() { sendApplication(send); } });
                    }
                } catch (IllegalArgumentException invalid) {
                    completeLocked(completion, error(CommunicationError.Code.RESOURCE_LIMIT, "encoded frame exceeds configured bound"));
                }
            }
        }
        pump();
    }

    private void sendApplication(final PendingSend send) {
        synchronized (gate) { if (send.settled) return; }
        try {
            send.route.adapter.send(send.message, new ProtocolAdapter.Completion() {
                public void onComplete(CommunicationError failure) { sent(send, failure); }
            });
        } catch (RuntimeException failure) {
            sent(send, error(CommunicationError.Code.IO, "application send failed"));
        }
    }

    private void sent(PendingSend send, CommunicationError failure) {
        synchronized (gate) {
            if (send.settled) return;
            settleSendLocked(send, failure);
            if (failure != null && failure.getCode() != CommunicationError.Code.RESOURCE_LIMIT) {
                routeFailedLocked(send.route, failure, Stage.SEND);
            }
        }
        pump();
    }

    private final class AdapterListener implements ProtocolAdapter.Listener {
        private final Route route;
        AdapterListener(Route route) { this.route = route; }

        public void onMessage(final MessageEnvelope message) {
            synchronized (gate) {
                if (!ownedLocked(route) || message == null) return;
                if (SessionWire.isControl(message)) {
                    if (transaction != null && transaction.route == route) controlReceivedLocked(transaction, message);
                } else if (routableLocked(route) && sessionId.equals(message.getSessionId())
                        && !seen.contains(message.getMessageId()) && message.getSequence() > highestSequence) {
                    if (seen.size() >= maxSeen) seen.clear();
                    seen.add(message.getMessageId());
                    highestSequence = message.getSequence();
                    callbackLocked(new Runnable() {
                        public void run() {
                            synchronized (gate) { if (!routableLocked(route)) return; }
                            listener.onMessage(message);
                        }
                    });
                }
            }
            pump();
        }

        public void onStateChanged(ProtocolAdapter.State next) {
            if (next != ProtocolAdapter.State.FAILED && next != ProtocolAdapter.State.DISCONNECTED
                    && next != ProtocolAdapter.State.CLOSED) return;
            synchronized (gate) {
                routeFailedLocked(route, error(CommunicationError.Code.IO, "adapter connection ended"),
                        route == active ? Stage.SOURCE : Stage.TARGET);
            }
            pump();
        }

        public void onError(final CommunicationError failure) {
            if (failure == null) return;
            synchronized (gate) {
                if (!ownedLocked(route)) return;
                effects.add(new Runnable() { public void run() { adapterError(route, failure); } });
            }
            pump();
        }
    }

    private void adapterError(Route route, CommunicationError failure) {
        synchronized (gate) { if (!ownedLocked(route)) return; }
        ProtocolAdapter.State adapterState;
        try { adapterState = route.adapter.state(); }
        catch (RuntimeException unavailable) { adapterState = ProtocolAdapter.State.FAILED; }
        synchronized (gate) {
            if (!ownedLocked(route)) return;
            Stage stage = route == active ? Stage.SOURCE : Stage.TARGET;
            if (adapterState == ProtocolAdapter.State.CONNECTED
                    && (failure.getCode() == CommunicationError.Code.PROTOCOL
                    || failure.getCode() == CommunicationError.Code.RESOURCE_LIMIT)) {
                notifyErrorLocked(failure, stage); // A malformed UDP datagram is not a dead route.
            } else {
                routeFailedLocked(route, failure, stage);
            }
        }
    }

    private boolean currentLocked(Txn txn) { return transaction == txn && !txn.settled && txn.route.live; }
    private boolean ownedLocked(Route route) {
        return route.live && (route == active || (transaction != null && transaction.route == route));
    }
    private boolean routableLocked(Route route) {
        return route != null && route == active && route.live && route.validated
                && (state == State.ACTIVE || state == State.HANDING_OVER);
    }

    private void reject(Txn txn, CommunicationError failure, Stage stage) {
        synchronized (gate) { rejectLocked(txn, failure, stage); }
        pump();
    }

    private void rejectLocked(Txn txn, CommunicationError failure, Stage stage) {
        if (!currentLocked(txn)) return;
        if (txn.migrating && routableLocked(active)) {
            settleTxnLocked(txn, failure);
            retireLocked(txn.route, failure);
            notifyErrorLocked(failure, stage);
            changeStateLocked(State.ACTIVE);
        } else {
            failLocked(failure, stage);
        }
    }

    private void routeFailedLocked(Route route, CommunicationError failure, Stage stage) {
        if (!ownedLocked(route)) return;
        if (transaction != null && transaction.route == route) rejectLocked(transaction, failure, stage);
        else failLocked(failure, stage); // Source loss during migration fails both.
    }

    private void failLocked(CommunicationError failure, Stage stage) {
        if (state == State.CLOSED || state == State.FAILED) return;
        Route target = transaction == null ? null : transaction.route;
        if (transaction != null) settleTxnLocked(transaction, failure);
        if (active != null) retireLocked(active, failure);
        if (target != null) retireLocked(target, failure);
        active = null;
        notifyErrorLocked(failure, stage);
        changeStateLocked(State.FAILED);
    }

    private void settleTxnLocked(Txn txn, CommunicationError failure) {
        if (txn.settled) return;
        txn.settled = true;
        if (transaction == txn) transaction = null;
        final ScheduledFuture<?> future = txn.timeout;
        txn.timeout = null;
        if (future != null) effects.add(new Runnable() { public void run() { cancelFuture(future); } });
        completeLocked(txn.completion, failure);
    }

    private void settleSendLocked(PendingSend send, CommunicationError failure) {
        if (send.settled) return;
        send.settled = true;
        pending.remove(send);
        outstandingBytes -= send.bytes;
        completeLocked(send.completion, failure);
    }

    private void retireLocked(final Route route, CommunicationError failure) {
        route.live = false;
        for (PendingSend send : pending.toArray(new PendingSend[0])) {
            if (send.route == route) settleSendLocked(send, failure);
        }
        if (route.adapter != null && !route.closeQueued) {
            route.closeQueued = true;
            effects.add(new Runnable() { public void run() { safeClose(route.adapter); } });
        }
    }

    public void close() {
        synchronized (gate) {
            if (state == State.CLOSED) return;
            CommunicationError failure = cancelled("session closed");
            Route target = transaction == null ? null : transaction.route;
            if (transaction != null) settleTxnLocked(transaction, failure);
            if (active != null) retireLocked(active, failure);
            if (target != null) retireLocked(target, failure);
            active = null;
            changeStateLocked(State.CLOSED);
        }
        pump();
    }

    private void changeStateLocked(final State next) {
        state = next;
        callbackLocked(new Runnable() { public void run() { listener.onStateChanged(next); } });
    }

    private void notifyErrorLocked(final CommunicationError failure, final Stage stage) {
        callbackLocked(new Runnable() { public void run() { listener.onError(failure, stage); } });
    }

    private void completeLocked(final Completion completion, final CommunicationError failure) {
        if (completion != null) callbackLocked(new Runnable() {
            public void run() { completion.onComplete(failure); }
        });
    }

    /** Rejection falls back inline; execute-then-throw cannot deliver twice. */
    private void callbackLocked(final Runnable callback) {
        effects.add(new Runnable() {
            public void run() {
                final AtomicBoolean delivered = new AtomicBoolean();
                Runnable once = new Runnable() {
                    public void run() {
                        if (delivered.compareAndSet(false, true)) {
                            try { callback.run(); } catch (Throwable ignored) { /* Isolate client code. */ }
                        }
                    }
                };
                try { callbacks.execute(once); }
                catch (RuntimeException rejected) { once.run(); }
            }
        });
    }

    private void pump() {
        synchronized (gate) {
            if (pumping) return;
            pumping = true;
        }
        for (;;) {
            Runnable effect;
            synchronized (gate) {
                effect = effects.pollFirst();
                if (effect == null) { pumping = false; return; }
            }
            effect.run();
        }
    }

    private static boolean eligible(CommunicationConfiguration configuration, CommunicationPolicy policy, boolean migrating) {
        return configuration != null && policy != null && configuration.isSessionMigratable()
                && (!migrating || policy.allowsSessionMigration())
                && configuration.getDelivery().ordinal() >= policy.getMinimumDelivery().ordinal()
                && (configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                || (!policy.requiresAuthenticatedEncryption() && policy.allowsInsecureLanOrTest()));
    }

    private static boolean supportsDelivery(ProtocolCapabilities caps, CommunicationConfiguration.Delivery delivery) {
        return delivery == CommunicationConfiguration.Delivery.BEST_EFFORT
                || (caps.isReliable() && (delivery != CommunicationConfiguration.Delivery.ORDERED || caps.isOrdered()));
    }

    /** WireCodec v1 has 33 header bytes. TCP adds its 4-byte length prefix. */
    private static long encodedBytes(MessageEnvelope message, CommunicationConfiguration configuration) {
        return 33L + message.getSessionId().getBytes(StandardCharsets.UTF_8).length
                + message.getMessageId().getBytes(StandardCharsets.UTF_8).length + message.getPayload().length
                + (configuration.getWireMode() == CommunicationConfiguration.WireMode.VERSIONED_TCP ? 4L : 0L);
    }

    private static Stage setupStage(Txn txn) { return txn.migrating ? Stage.TARGET : Stage.SOURCE; }
    private static Stage stage(SessionWire.Operation operation) {
        return operation == SessionWire.Operation.HELLO ? Stage.PEER_HELLO
                : operation == SessionWire.Operation.PROBE ? Stage.PEER_PROBE : Stage.PEER_SESSION;
    }
    private static CommunicationError error(CommunicationError.Code code, String message) {
        return new CommunicationError(code, message, null);
    }
    private static CommunicationError cancelled(String message) { return error(CommunicationError.Code.CANCELLED, message); }
    private static void safeClose(ProtocolAdapter adapter) {
        try { adapter.close(); } catch (RuntimeException ignored) { /* Ownership is already revoked. */ }
    }
    private static void cancelFuture(ScheduledFuture<?> future) {
        try { future.cancel(false); } catch (RuntimeException ignored) { /* Token rejects late firing. */ }
    }
}

package dev.wearos.communication.session;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** No sockets, sleeps or timer threads: tests explicitly release every boundary. */
final class SessionTestSupport {
    static final ProtocolAdapter.Endpoint ENDPOINT = new ProtocolAdapter.Endpoint("peer.test", 1234, 100);
    static final Executor INLINE = new Executor() { public void execute(Runnable task) { task.run(); } };
    static final MonotonicClock CLOCK = new MonotonicClock() { public long nanoTime() { return 7; } };
    static final CommunicationPolicy LAB = new CommunicationPolicy(false, true, true,
            CommunicationConfiguration.Delivery.BEST_EFFORT);

    static CommunicationConfiguration config() { return config(false, 32, 16384); }
    static CommunicationConfiguration config(boolean secure, int messages, int bytes) {
        return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                secure ? CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                        : CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.RELIABLE, 256, messages, bytes);
    }
    static CommunicationError error(CommunicationError.Code code) { return new CommunicationError(code, "injected", null); }
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }

    /** Assertions belong on the test thread, never inside possibly isolated callbacks. */
    static final class Result implements SessionManager.Completion {
        private int count;
        private CommunicationError error;
        public synchronized void onComplete(CommunicationError value) { count++; error = value; }
        synchronized void success() { check(count == 1 && error == null, "expected one success, count=" + count); }
        synchronized void failure(CommunicationError.Code code) {
            check(count == 1 && error != null && error.getCode() == code,
                    "expected one " + code + ", count=" + count + ", error=" + (error == null ? null : error.getCode()));
        }
        synchronized void pending() { check(count == 0, "unexpected completion count=" + count); }
        synchronized int count() { return count; }
    }

    static final class Events implements SessionManager.Listener {
        final List<MessageEnvelope> messages = Collections.synchronizedList(new ArrayList<MessageEnvelope>());
        final List<CommunicationError> errors = Collections.synchronizedList(new ArrayList<CommunicationError>());
        final List<SessionManager.State> states = Collections.synchronizedList(new ArrayList<SessionManager.State>());
        public void onStateChanged(SessionManager.State state) { states.add(state); }
        public void onMessage(MessageEnvelope message) { messages.add(message); }
        public void onError(CommunicationError error, SessionManager.Stage stage) { errors.add(error); }
    }

    static final class Deadline extends FutureTask<Void> implements ScheduledFuture<Void> {
        final Runnable action;
        Deadline(Runnable action) { super(action, null); this.action = action; }
        public long getDelay(TimeUnit unit) { return 0; }
        public int compareTo(Delayed other) { return other == this ? 0 : -1; }
        void fire() { run(); }
        void fireDespiteCancellation() { action.run(); }
    }

    static final class Timer extends ScheduledThreadPoolExecutor {
        final List<Deadline> deadlines = new ArrayList<Deadline>();
        boolean reject;
        boolean immediate;
        Timer() { super(1); }
        @Override public ScheduledFuture<?> schedule(Runnable action, long delay, TimeUnit unit) {
            if (reject) throw new RejectedExecutionException("injected timer rejection");
            Deadline deadline = new Deadline(action);
            deadlines.add(deadline);
            if (immediate) deadline.fire();
            return deadline;
        }
        Deadline latest() { return deadlines.get(deadlines.size() - 1); }
    }

    static final class Peer implements SessionWire.ResumeState {
        final Set<String> sessions = new HashSet<String>();
        public void onStart(String sessionId, String peerId) { sessions.add(sessionId); }
        public boolean knowsSession(String sessionId, long sequence) { return sessions.contains(sessionId); }
    }

    static final class Write {
        final MessageEnvelope message;
        final ProtocolAdapter.Completion completion;
        Write(MessageEnvelope message, ProtocolAdapter.Completion completion) {
            this.message = message;
            this.completion = completion;
        }
        void finish(CommunicationError error) { completion.onComplete(error); }
    }

    /** Each route gets its own instance. Only the peer's bounded-session stand-in is shared. */
    static final class Adapter implements ProtocolAdapter {
        final Peer peer;
        final List<Write> controls = Collections.synchronizedList(new ArrayList<Write>());
        final List<Write> applications = Collections.synchronizedList(new ArrayList<Write>());
        volatile State state = State.NEW;
        volatile Listener listener;
        Completion connectCompletion;
        CommunicationConfiguration configuration;
        ProtocolCapabilities advertised;
        String peerId = "peer";
        int closes;
        int connects;
        int configures;
        boolean throwConfigure;
        boolean throwConnect;
        boolean throwCapabilities;
        boolean throwApplication;
        boolean deferConnect;
        boolean holdResponses;
        boolean holdControlWrites;
        boolean replyBeforeCompletion;
        boolean duplicateCompletions;
        boolean holdApplications;
        CommunicationError connectError;
        CommunicationError applicationError;
        SessionWire.Operation throwOperation;
        SessionWire.Operation failOperation;
        SessionWire.Operation rejectOperation;
        Runnable onConfigure;
        Runnable onClose;

        Adapter(Peer peer) { this.peer = peer; }
        public void configure(CommunicationConfiguration value) {
            configures++;
            if (onConfigure != null) onConfigure.run();
            if (throwConfigure) throw new IllegalStateException("injected configure failure");
            configuration = value;
            state = State.CONFIGURED;
        }
        public void connect(Endpoint endpoint, Listener value, Completion completion) {
            connects++;
            listener = value;
            connectCompletion = completion;
            if (throwConnect) throw new IllegalStateException("injected connect failure");
            state = State.CONNECTING;
            if (!deferConnect) finishConnect(connectError);
        }
        void finishConnect(CommunicationError error) {
            state = error == null ? State.CONNECTED : State.FAILED;
            connectCompletion.onComplete(error);
            if (duplicateCompletions) connectCompletion.onComplete(error);
        }
        public void send(MessageEnvelope message, Completion completion) {
            Write write = new Write(message, completion);
            if (!SessionWire.isControl(message)) {
                if (throwApplication) throw new IllegalStateException("injected send failure");
                applications.add(write);
                if (!holdApplications) {
                    completion.onComplete(applicationError);
                    if (duplicateCompletions) completion.onComplete(applicationError);
                }
                return;
            }
            controls.add(write);
            SessionWire.Operation operation = SessionWire.parse(message).operation;
            if (operation == throwOperation) throw new IllegalStateException("injected control send failure");
            CommunicationError failure = operation == failOperation ? error(CommunicationError.Code.IO) : null;
            if (replyBeforeCompletion && !holdResponses) reply(write);
            if (!holdControlWrites) {
                completion.onComplete(failure);
                if (duplicateCompletions) completion.onComplete(failure);
            }
            if (!replyBeforeCompletion && !holdResponses && failure == null) reply(write);
        }
        void reply(Write write) {
            MessageEnvelope request = write.message;
            MessageEnvelope reply = SessionWire.parse(request).operation == rejectOperation
                    ? SessionWire.reject(request, "injected rejection") : SessionWire.reply(request, peerId, peer);
            listener.onMessage(reply);
        }
        Write latestControl() { return controls.get(controls.size() - 1); }
        void emit(MessageEnvelope message) { listener.onMessage(message); }
        void diagnostic(CommunicationError.Code code) { listener.onError(error(code)); }
        void fail() {
            state = State.FAILED;
            listener.onError(error(CommunicationError.Code.IO));
            listener.onStateChanged(State.FAILED);
        }
        public void disconnect(Completion completion) {
            state = State.DISCONNECTED;
            completion.onComplete(null);
        }
        public State state() { return state; }
        public ProtocolCapabilities capabilities() {
            if (throwCapabilities) throw new IllegalStateException("injected capability failure");
            return advertised != null ? advertised : new ProtocolCapabilities(
                    configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                    true, true, true, configuration.getMaxMessageBytes());
        }
        public void close() {
            closes++;
            state = State.CLOSED;
            if (onClose != null) onClose.run();
            if (listener != null) listener.onStateChanged(State.CLOSED);
        }
    }

    static final class Factory implements SessionManager.AdapterFactory {
        final List<Adapter> adapters = new ArrayList<Adapter>();
        int calls;
        int throwAt = -1;
        int nullAt = -1;
        public ProtocolAdapter create(CommunicationConfiguration configuration) {
            int index = calls++;
            if (index == throwAt) throw new IllegalStateException("injected factory failure");
            return index == nullAt ? null : adapters.get(index);
        }
    }

    static final class Fixture implements AutoCloseable {
        final Peer peer = new Peer();
        final Factory factory = new Factory();
        final Timer timer = new Timer();
        final Events events = new Events();
        final SessionManager manager;
        final CommunicationConfiguration configuration;
        Fixture() { this(config(), INLINE); }
        Fixture(CommunicationConfiguration configuration, Executor callbacks) {
            this.configuration = configuration;
            manager = new SessionManager(factory, CLOCK, timer, callbacks, events, 2);
        }
        Adapter adapter() {
            Adapter adapter = new Adapter(peer);
            factory.adapters.add(adapter);
            return adapter;
        }
        Adapter start() {
            Adapter source = adapter();
            Result result = new Result();
            manager.start(ENDPOINT, configuration, LAB, result);
            result.success();
            check(manager.state() == SessionManager.State.ACTIVE, "start active");
            return source;
        }
        Result migrate(Adapter target) {
            check(factory.adapters.contains(target), "registered target");
            Result result = new Result();
            manager.handover(ENDPOINT, configuration, result);
            return result;
        }
        MessageEnvelope data(String id, long sequence) {
            return new MessageEnvelope(1, manager.sessionId(), id, sequence, 1, new byte[] {1}, 256);
        }
        public void close() { manager.close(); timer.shutdownNow(); }
    }

    private SessionTestSupport() { }
}

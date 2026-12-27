package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import dev.wearos.communication.ProtocolAdapter.*;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;

/** The shared connection owner. Socket operations and callbacks run outside the lock. */
abstract class AdapterLifecycle<S> {
    private final Object lock = new Object();
    private final ExecutorService executor;
    private final String readerName;
    private volatile CommunicationConfiguration configuration;
    private volatile Connection<S> current;
    volatile State state = State.NEW;
    private boolean scheduled;
    private Thread reader;
    private Connection<S> announcingConnection;

    AdapterLifecycle(ExecutorService executor, String readerName) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.readerName = readerName;
    }

    abstract void validate(CommunicationConfiguration configuration);
    abstract void open(Connection<S> connection) throws IOException;
    abstract byte[] encode(MessageEnvelope message, CommunicationConfiguration configuration) throws IOException;
    abstract void write(Connection<S> connection, byte[] bytes) throws IOException;
    abstract void read(Connection<S> connection) throws IOException;
    /** Closes the socket at once, failing whatever is blocked on it. Must not block. */
    abstract void abort(S socket);
    /** Ends a connection that is no longer current. Must not block. */
    void dispose(S socket) { abort(socket); }

    /** Aborts the connection unless the operation cancels this in time. */
    final WriteWatchdog<S> watch(Connection<S> connection, long timeoutMillis, String operation) throws IOException {
        S socket = connection.socket;
        return WriteWatchdog.arm(timeoutMillis, socket, () -> {
            connection.expired = error(CommunicationError.Code.TIMEOUT, operation + " timed out", null);
            abort(socket);
        });
    }

    final void configure(CommunicationConfiguration value) {
        Objects.requireNonNull(value, "configuration");
        validate(value);
        synchronized (lock) {
            if (state == State.CLOSED || current != null) throw new IllegalStateException("adapter active or closed");
            configuration = value;
            state = State.CONFIGURED;
        }
    }

    final void connect(Endpoint endpoint, Listener listener, Completion completion) {
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(listener, "listener");
        Once result = new Once(completion);
        CommunicationError failure = null;
        boolean submit = false;
        synchronized (lock) {
            if (state == State.CLOSED) failure = error(CommunicationError.Code.CLOSED, "adapter closed", null);
            else if (configuration == null) failure = error(CommunicationError.Code.INVALID_CONFIGURATION, "not configured", null);
            else if (current != null) failure = error(CommunicationError.Code.INELIGIBLE, "adapter active", null);
            else {
                current = new Connection<>(endpoint, listener, result, configuration);
                state = State.CONNECTING;
                if (!scheduled) { scheduled = true; submit = true; }
            }
        }
        if (failure != null) result.finish(failure);
        if (submit) submitDrain();
    }

    final void send(MessageEnvelope message, Completion completion) {
        Objects.requireNonNull(message, "message");
        Once result = new Once(completion);
        CommunicationError failure = null;
        boolean submit = false;
        synchronized (lock) {
            Connection<S> connection = current;
            if (state == State.CLOSED) failure = error(CommunicationError.Code.CLOSED, "adapter closed", null);
            else if (state != State.CONNECTED || connection == null) {
                failure = error(CommunicationError.Code.INELIGIBLE, "not connected", null);
            } else if (connection.messages >= configuration.getMaxQueuedMessages()
                    || connection.bytes >= configuration.getMaxQueuedBytes()) {
                failure = error(CommunicationError.Code.RESOURCE_LIMIT, "send queue full", null);
            } else {
                try {
                    byte[] bytes = encode(message, configuration);
                    if (bytes.length > configuration.getMaxQueuedBytes() - connection.bytes) {
                        failure = error(CommunicationError.Code.RESOURCE_LIMIT, "send byte limit exceeded", null);
                    } else {
                        connection.queue.addLast(new Send(bytes, result));
                        connection.messages++;
                        connection.bytes += bytes.length;
                        if (!scheduled) { scheduled = true; submit = true; }
                    }
                } catch (IOException | IllegalArgumentException invalid) {
                    failure = error(CommunicationError.Code.PROTOCOL, "invalid outbound message", invalid);
                }
            }
        }
        if (failure != null) result.finish(failure);
        if (submit) submitDrain();
    }

    private void submitDrain() {
        try {
            executor.execute(this::drain);
        } catch (RuntimeException rejected) {
            Connection<S> connection;
            List<Runnable> results;
            CommunicationError failure = error(CommunicationError.Code.RESOURCE_LIMIT,
                    "executor rejected transport work", rejected);
            synchronized (lock) {
                scheduled = false;
                connection = current;
                results = detach(connection, State.FAILED, failure);
            }
            finishDetached(connection, results, State.FAILED, failure);
        }
    }

    private void drain() {
        for (;;) {
            Connection<S> connection;
            Send send = null;
            boolean connecting;
            synchronized (lock) {
                connection = current;
                if (connection == null) { scheduled = false; return; }
                connecting = state == State.CONNECTING;
                if (!connecting) {
                    send = connection.queue.pollFirst();
                    if (send == null) { scheduled = false; return; }
                    connection.writing = send;
                }
            }
            if (connecting) establish(connection);
            else writeOne(connection, send);
        }
    }

    private void establish(Connection<S> connection) {
        try {
            open(connection);
            Runnable connectedResult;
            synchronized (lock) {
                if (current != connection) return;
                if (reader == null) {
                    reader = new Thread(this::readerLoop, readerName);
                    reader.setDaemon(true);
                    reader.start();
                }
                state = State.CONNECTED;
                connectedResult = connection.completion.claim(null);
                connection.announcing = Thread.currentThread();
                announcingConnection = connection;
                lock.notifyAll();
            }
            try {
                if (active(connection)) safeState(connection.listener, State.CONNECTED);
            } finally {
                synchronized (lock) {
                    connection.announcing = null;
                    announcingConnection = null;
                    lock.notifyAll();
                }
            }
            if (connectedResult != null) connectedResult.run();
            synchronized (lock) {
                connection.ready = true;
                lock.notifyAll();
            }
        } catch (IOException | RuntimeException failure) {
            CommunicationError.Code code = failure instanceof SSLException ? CommunicationError.Code.SECURITY
                    : failure instanceof SocketTimeoutException ? CommunicationError.Code.TIMEOUT : CommunicationError.Code.IO;
            fail(connection, State.FAILED, error(code, "connect failed", failure));
        }
    }

    private void writeOne(Connection<S> connection, Send send) {
        try {
            if (!active(connection)) return;
            write(connection, send.bytes);
            Runnable completed = null;
            synchronized (lock) {
                if (current == connection && connection.writing == send) {
                    connection.writing = null;
                    connection.messages--;
                    connection.bytes -= send.bytes.length;
                    completed = send.completion.claim(null);
                }
            }
            if (completed != null) completed.run();
        } catch (IOException | RuntimeException failure) {
            fail(connection, State.FAILED, error(CommunicationError.Code.IO, "send failed", failure));
        }
    }

    private void readerLoop() {
        Connection<S> previous = null;
        for (;;) {
            Connection<S> connection;
            synchronized (lock) {
                while (state != State.CLOSED && (current == null || state != State.CONNECTED
                        || !current.ready || current == previous)) {
                    try { lock.wait(); }
                    catch (InterruptedException interrupted) { if (state == State.CLOSED) return; }
                }
                if (state == State.CLOSED) return;
                connection = current;
                previous = connection;
            }
            try {
                read(connection);
                fail(connection, State.DISCONNECTED, null);
            } catch (IOException | RuntimeException failure) {
                CommunicationError.Code code = failure instanceof SocketTimeoutException
                        ? CommunicationError.Code.TIMEOUT : CommunicationError.Code.PROTOCOL;
                fail(connection, State.FAILED, error(code, "receive failed", failure));
            }
        }
    }

    final boolean publish(Connection<S> connection, S socket) {
        synchronized (lock) {
            if (current == connection) { connection.socket = socket; return true; }
        }
        abort(socket);
        return false;
    }

    final boolean active(Connection<S> connection) { return current == connection && state == State.CONNECTED; }

    final void deliver(Connection<S> connection, MessageEnvelope message) {
        if (active(connection)) try { connection.listener.onMessage(message); } catch (RuntimeException ignored) { }
    }

    final void report(Connection<S> connection, CommunicationError failure) {
        if (active(connection)) safeError(connection.listener, failure);
    }

    private void fail(Connection<S> connection, State next, CommunicationError failure) {
        // An expired deadline closes the socket under the reader and the writer alike. Whichever
        // of them gets here first reports the deadline, not its own "socket closed".
        if (connection.expired != null) { next = State.FAILED; failure = connection.expired; }
        List<Runnable> results;
        CommunicationError completionError = failure != null ? failure
                : error(CommunicationError.Code.CANCELLED, "connection ended", null);
        synchronized (lock) {
            if (current != connection) return;
            results = detach(connection, next, completionError);
        }
        finishDetached(connection, results, next, failure);
    }

    // Called with lock held. Socket closure and callbacks happen after releasing it.
    private List<Runnable> detach(Connection<S> connection, State next, CommunicationError failure) {
        List<Runnable> results = new ArrayList<>();
        if (connection != null) {
            claim(results, connection.completion, failure);
            if (connection.writing != null) claim(results, connection.writing.completion, failure);
            for (Send send : connection.queue) claim(results, send.completion, failure);
            connection.queue.clear();
            connection.writing = null;
            connection.messages = 0;
            connection.bytes = 0;
            connection.secure = false;
        }
        current = null;
        if (state != State.CLOSED) state = next;
        lock.notifyAll();
        return results;
    }

    private static void claim(List<Runnable> results, Once completion, CommunicationError failure) {
        Runnable callback = completion.claim(failure);
        if (callback != null) results.add(callback);
    }

    private void finishDetached(Connection<S> connection, List<Runnable> results, State next, CommunicationError failure) {
        if (connection == null) return;
        if (connection.socket != null) dispose(connection.socket);
        awaitAnnouncement(connection);
        for (Runnable result : results) result.run();
        if (failure != null && failure.getCode() != CommunicationError.Code.CLOSED
                && failure.getCode() != CommunicationError.Code.CANCELLED) safeError(connection.listener, failure);
        safeState(connection.listener, next);
    }

    // Stop waits for an already claimed CONNECTED notification. No callback runs
    // under lock; a callback may reenter stop on its own thread without waiting.
    // This prevents a previous generation's CONNECTED callback starting after stop
    // has returned. As required by ProtocolAdapter, callbacks must not block.
    private void awaitAnnouncement(Connection<S> connection) {
        boolean interrupted = false;
        synchronized (lock) {
            while (connection.announcing != null && connection.announcing != Thread.currentThread()) {
                try { lock.wait(); }
                catch (InterruptedException interruption) { interrupted = true; }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    final void disconnect(Completion completion) {
        Once result = new Once(completion);
        stop(false);
        result.finish(null);
    }

    final void close() { stop(true); }

    private void stop(boolean permanently) {
        Connection<S> connection;
        List<Runnable> results;
        Thread ownedReader;
        Connection<S> announcement;
        State next = permanently ? State.CLOSED : State.DISCONNECTED;
        CommunicationError failure = error(permanently ? CommunicationError.Code.CLOSED
                : CommunicationError.Code.CANCELLED, permanently ? "adapter closed" : "disconnected", null);
        synchronized (lock) {
            connection = current;
            if (state == State.CLOSED) results = new ArrayList<>();
            else results = detach(connection, next, failure);
            ownedReader = reader;
            announcement = announcingConnection;
        }
        if (permanently && ownedReader != null) ownedReader.interrupt();
        finishDetached(connection, results, next, failure);
        if (announcement != null && announcement != connection) awaitAnnouncement(announcement);
    }

    final ProtocolCapabilities capabilities() {
        synchronized (lock) {
            if (configuration == null) return null;
            boolean udp = configuration.isDatagram();
            boolean secure = state == State.CONNECTED && current != null && current.secure;
            return new ProtocolCapabilities(secure, !udp, !udp, configuration.isSessionMigratable(),
                    configuration.getMaxMessageBytes());
        }
    }

    static final class Connection<S> {
        final Endpoint endpoint;
        final Listener listener;
        final Once completion;
        final CommunicationConfiguration configuration;
        final ArrayDeque<Send> queue = new ArrayDeque<>();
        volatile S socket;
        volatile boolean secure;
        volatile CommunicationError expired;
        boolean ready;
        Thread announcing;
        Send writing;
        int messages;
        int bytes;

        Connection(Endpoint endpoint, Listener listener, Once completion, CommunicationConfiguration configuration) {
            this.endpoint = endpoint;
            this.listener = listener;
            this.completion = completion;
            this.configuration = configuration;
        }
    }

    private static final class Send {
        final byte[] bytes;
        final Once completion;
        Send(byte[] bytes, Once completion) { this.bytes = bytes; this.completion = completion; }
    }

    static final class Once {
        private final Completion completion;
        private final AtomicBoolean finished = new AtomicBoolean();
        Once(Completion completion) { this.completion = Objects.requireNonNull(completion, "completion"); }
        void finish(CommunicationError error) {
            Runnable callback = claim(error);
            if (callback != null) callback.run();
        }
        Runnable claim(CommunicationError error) {
            if (!finished.compareAndSet(false, true)) return null;
            return () -> {
                try { completion.onComplete(error); } catch (RuntimeException ignored) { }
            };
        }
    }

    static CommunicationError error(CommunicationError.Code code, String message, Throwable cause) {
        return new CommunicationError(code, message, cause);
    }

    private static void safeState(Listener listener, State state) {
        try { listener.onStateChanged(state); } catch (RuntimeException ignored) { }
    }

    private static void safeError(Listener listener, CommunicationError error) {
        try { listener.onError(error); } catch (RuntimeException ignored) { }
    }
}

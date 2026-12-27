package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * TCP with a bounded FIFO including the write in progress and an independent reader.
 * The caller owns the executor. At most one drain task and one owned reader exist
 * per adapter across reconnects. Callbacks must not block.
 *
 * The endpoint timeout bounds connection setup (DNS, TCP and TLS together), each write,
 * and each incoming frame from its first byte; waiting for a frame to begin is not bounded.
 * An expired deadline ends the connection with TIMEOUT rather than attempting to resume at
 * an ambiguous frame boundary. JVM DNS resolution cannot be interrupted, so an abandoned
 * lookup may still occupy a resolver thread after its deadline.
 *
 * Disconnect and close cancel pending writes and return without waiting for the network, so
 * they are safe on an Android main thread. TLS sends its close_notify in the background.
 *
 * Sends require CONNECTED; disconnect/failure permits another connect with the saved
 * configuration. Admission/rejection and cancellation callbacks may be synchronous.
 * Stop waits for an ongoing CONNECTED notification (unless called by that notification)
 * so it cannot start late after stop returns. Other callbacks already in flight may
 * finish after stop. Application callbacks must not wait for other threads to stop
 * this adapter. Runtime callback exceptions are isolated; VM Errors propagate.
 */
public final class SocketProtocolAdapter implements ProtocolAdapter {
    private final TcpLifecycle lifecycle;

    public SocketProtocolAdapter(ExecutorService executor) {
        this(executor, (SSLSocketFactory) SSLSocketFactory.getDefault());
    }

    public SocketProtocolAdapter(ExecutorService executor, SSLSocketFactory sslFactory) {
        lifecycle = new TcpLifecycle(executor, Objects.requireNonNull(sslFactory, "sslFactory"));
    }

    @Override
    public void configure(CommunicationConfiguration configuration) {
        lifecycle.configure(configuration);
    }

    @Override
    public void connect(Endpoint endpoint, Listener listener, Completion completion) {
        lifecycle.connect(endpoint, listener, completion);
    }

    @Override
    public void send(MessageEnvelope message, Completion completion) {
        lifecycle.send(message, completion);
    }

    @Override
    public void disconnect(Completion completion) {
        lifecycle.disconnect(completion);
    }

    @Override
    public State state() {
        return lifecycle.state;
    }

    @Override
    public ProtocolCapabilities capabilities() {
        return lifecycle.capabilities();
    }

    @Override
    public void close() {
        lifecycle.close();
    }

    /** A TCP connection and, once its handshake has finished, the TLS session layered on it. */
    private static final class TcpLink {
        final Socket tcp = new Socket();
        volatile SSLSocket tls;

        Socket stream() {
            SSLSocket layered = tls;
            return layered == null ? tcp : layered;
        }
    }

    private static final class TcpLifecycle extends Lifecycle<TcpLink> {
        private static final long CLOSE_NOTIFY_MILLIS = 250;
        private static final ThreadPoolExecutor TLS_CLOSER = new ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(16), r -> { Thread t = new Thread(r, "comm-tls-closer"); t.setDaemon(true); return t; },
                new ThreadPoolExecutor.AbortPolicy());
        private final SSLSocketFactory sslFactory;

        TcpLifecycle(ExecutorService executor, SSLSocketFactory sslFactory) {
            super(executor, "comm-tcp-reader");
            this.sslFactory = sslFactory;
        }

        @Override void validate(CommunicationConfiguration configuration) {
            if (configuration.getWireMode() != CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE
                    && configuration.getWireMode() != CommunicationConfiguration.WireMode.VERSIONED_TCP) {
                throw new IllegalArgumentException("TCP configuration required");
            }
            if (configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                    && configuration.getWireMode() != CommunicationConfiguration.WireMode.VERSIONED_TCP) {
                throw new IllegalArgumentException("TLS requires VERSIONED_TCP");
            }
        }

        @Override void open(Connection<TcpLink> connection) throws IOException {
            TcpLink link = new TcpLink();
            if (!publish(connection, link)) return;
            // Publication precedes DNS/connect/handshake so cancellation closes this socket.
            Deadline deadline = Deadline.afterMillis(connection.endpoint.getTimeoutMillis());
            WriteWatchdog<TcpLink> watchdog = watch(connection, deadline.remainingMillis(), "connect");
            try {
                InetSocketAddress address = new InetSocketAddress(Deadline.resolve(connection.endpoint.getHost(), deadline)[0], connection.endpoint.getPort());
                // Every write is a complete frame. Holding it back to coalesce it with a later one
                // (Nagle) only adds the peer's delayed ACK, about 40 ms, to latency and measured RTT.
                link.tcp.setTcpNoDelay(true);
                link.tcp.setSoTimeout((int) Math.min(Integer.MAX_VALUE, deadline.remainingMillis()));
                link.tcp.connect(address, (int) Math.min(Integer.MAX_VALUE, deadline.remainingMillis()));
                if (connection.configuration.getSecurityMode()
                        == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) {
                    link.tls = handshake(link.tcp, connection.endpoint, deadline);
                    connection.secure = true;
                }
            } finally { watchdog.cancel(); }
            link.stream().setSoTimeout(connection.endpoint.getTimeoutMillis());
        }

        private SSLSocket handshake(Socket tcp, Endpoint endpoint, Deadline deadline) throws IOException {
            String host = endpoint.getHost();
            Socket layered = sslFactory.createSocket(tcp, host, endpoint.getPort(), true);
            if (!(layered instanceof SSLSocket)) throw new SSLException("factory did not return a TLS socket");
            SSLSocket tls = (SSLSocket) layered;
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            // Hexadecimal-only DNS labels (e.g. cafe) are still DNS names.
            boolean literal = host.indexOf(':') >= 0 || host.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+");
            if (!literal) parameters.setServerNames(java.util.Collections.<javax.net.ssl.SNIServerName>singletonList(
                    new javax.net.ssl.SNIHostName(host)));
            tls.setSSLParameters(parameters);
            tls.setSoTimeout((int) Math.min(Integer.MAX_VALUE, deadline.remainingMillis()));
            tls.startHandshake();
            return tls;
        }

        @Override byte[] encode(MessageEnvelope message, CommunicationConfiguration configuration) throws IOException {
            int limit = Math.min(configuration.getMaxMessageBytes(), message.getMaxEncodedBytes());
            if (configuration.getWireMode() == CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE) {
                byte[] payload = message.getPayload();
                if ((long) payload.length + 1 > limit) throw new IOException("legacy line exceeds bound");
                return WireCodec.legacyEncode(utf8(payload));
            }
            if (limit <= 4) throw new IOException("frame prefix exceeds bound");
            byte[] frame = WireCodec.encode(message, limit - 4);
            byte[] wire = new byte[frame.length + 4];
            ByteBuffer.wrap(wire).putInt(frame.length).put(frame);
            return wire;
        }

        @Override void write(Connection<TcpLink> connection, byte[] bytes) throws IOException {
            WriteWatchdog<TcpLink> watchdog = watch(connection, connection.endpoint.getTimeoutMillis(), "send");
            try {
                OutputStream output = connection.socket.stream().getOutputStream();
                output.write(bytes);
                output.flush();
            } finally { watchdog.cancel(); }
        }

        @Override void read(Connection<TcpLink> connection) throws IOException {
            Socket socket = connection.socket.stream();
            InputStream input = socket.getInputStream();
            int limit = connection.configuration.getMaxMessageBytes();
            if (connection.configuration.getWireMode() == CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE) {
                ByteArrayOutputStream line = new ByteArrayOutputStream(Math.min(limit, 256));
                Deadline lineDeadline = null;
                while (active(connection)) {
                    if (lineDeadline != null) {
                        int remaining = (int) Math.min(Integer.MAX_VALUE, lineDeadline.remainingMillis());
                        if (remaining <= 0) throw new SocketTimeoutException("line deadline exceeded");
                        socket.setSoTimeout(remaining);
                    }
                    int value;
                    try {
                        value = input.read();
                    } catch (SocketTimeoutException timeout) {
                        if (line.size() == 0) continue;
                        throw timeout;
                    }
                    if (value < 0) {
                        if (line.size() != 0) throw new IOException("truncated legacy line");
                        return;
                    }
                    if (lineDeadline == null) lineDeadline = Deadline.afterMillis(connection.endpoint.getTimeoutMillis());
                    if (value == '\n') {
                        byte[] bytes = line.toByteArray();
                        int size = bytes.length;
                        if (size > 0 && bytes[size - 1] == '\r') size--;
                        byte[] payload = new byte[size];
                        System.arraycopy(bytes, 0, payload, 0, size);
                        String text = utf8(payload);
                        if (text.indexOf('\r') >= 0) throw new IOException("invalid legacy line");
                        deliver(connection, new MessageEnvelope(1, "legacy", "legacy", 0, 0, payload));
                        line.reset();
                        lineDeadline = null;
                        socket.setSoTimeout(connection.endpoint.getTimeoutMillis());
                    } else {
                        // Reserve a wire byte for newline; count UTF-8 bytes, not chars.
                        if (line.size() >= limit - 1) throw new IOException("legacy line exceeds bound");
                        line.write(value);
                    }
                }
            } else {
                byte[] prefix = new byte[4];
                while (active(connection)) {
                    Deadline[] frameDeadline = {null};
                    if (!readFully(input, prefix, true, socket, frameDeadline, connection.endpoint.getTimeoutMillis())) return;
                    int size = ByteBuffer.wrap(prefix).getInt();
                    if (size < 1 || size > limit - 4) throw new IOException("invalid frame length");
                    byte[] frame = new byte[size];
                    readFully(input, frame, false, socket, frameDeadline, connection.endpoint.getTimeoutMillis());
                    // Prefix was already included in admission above. Preserve the
                    // total wire budget on the envelope so forwarding it does not
                    // deduct another prefix from its maximum encoded size.
                    deliver(connection, WireCodec.decode(frame, limit));
                }
            }
        }

        private static boolean readFully(InputStream input, byte[] bytes, boolean idleAllowed, Socket socket,
                                         Deadline[] deadline, int timeoutMillis) throws IOException {
            int offset = 0;
            while (offset < bytes.length) {
                int remaining = deadline[0] == null ? timeoutMillis
                        : (int) Math.min(Integer.MAX_VALUE, deadline[0].remainingMillis());
                socket.setSoTimeout(remaining);
                int count;
                try {
                    count = input.read(bytes, offset, bytes.length - offset);
                } catch (SocketTimeoutException timeout) {
                    if (idleAllowed && offset == 0) continue;
                    throw timeout; // Partial prefix/body timeout closes the whole connection.
                }
                if (count < 0) {
                    if (idleAllowed && offset == 0) return false;
                    throw new EOFException("truncated frame");
                }
                if (deadline[0] == null) deadline[0] = Deadline.afterMillis(timeoutMillis);
                offset += count;
            }
            return true;
        }

        private static String utf8(byte[] bytes) throws CharacterCodingException {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        }

        @Override void abort(TcpLink link) {
            try { link.tcp.close(); } catch (IOException ignored) { }
        }

        /**
         * Closing the TLS socket writes close_notify. That waits for a write in progress, and Android
         * rejects it on the main thread, so it is done elsewhere and cut short if the peer has stalled.
         */
        @Override void dispose(TcpLink link) {
            SSLSocket tls = link.tls;
            if (tls == null) { abort(link); return; }
            try {
                WriteWatchdog<TcpLink> watchdog = WriteWatchdog.arm(CLOSE_NOTIFY_MILLIS, link, () -> abort(link));
                TLS_CLOSER.execute(() -> {
                    try { tls.close(); } catch (IOException | RuntimeException ignored) { } finally { watchdog.cancel(); abort(link); }
                });
            } catch (IOException | RejectedExecutionException saturated) { abort(link); }
        }
    }

    /** Shared lifecycle for TCP/UDP. Callbacks and socket operations run outside lock. */
    static abstract class Lifecycle<S> {
        private final Object lock = new Object();
        private final ExecutorService executor;
        private final String readerName;
        private volatile CommunicationConfiguration configuration;
        private volatile Connection<S> current;
        volatile State state = State.NEW;
        private boolean scheduled;
        private Thread reader;
        private Connection<S> announcingConnection;

        Lifecycle(ExecutorService executor, String readerName) {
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
                boolean udp = configuration.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE;
                boolean secure = state == State.CONNECTED && current != null && current.secure;
                return new ProtocolCapabilities(secure, !udp, !udp, configuration.isSessionMigratable(),
                        configuration.getMaxMessageBytes());
            }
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

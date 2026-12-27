package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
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
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
        this(executor, sslFactory, new CertificatePolicy());
    }

    public SocketProtocolAdapter(ExecutorService executor, SSLSocketFactory sslFactory, CertificatePolicy certificates) {
        lifecycle = new TcpLifecycle(executor, sslFactory, certificates);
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
    static final class TcpLink {
        final Socket tcp = new Socket();
        volatile SSLSocket tls;

        Socket stream() {
            SSLSocket layered = tls;
            return layered == null ? tcp : layered;
        }
    }

    static class TcpLifecycle extends AdapterLifecycle<TcpLink> {
        private static final long CLOSE_NOTIFY_MILLIS = 250;
        private static final ThreadPoolExecutor TLS_CLOSER = new ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(16), r -> { Thread t = new Thread(r, "comm-tls-closer"); t.setDaemon(true); return t; },
                new ThreadPoolExecutor.AbortPolicy());
        private final SSLSocketFactory sslFactory;

        private final CertificatePolicy certificates;

        TcpLifecycle(ExecutorService executor, SSLSocketFactory sslFactory, CertificatePolicy certificates) {
            super(executor, "comm-tcp-reader");
            this.sslFactory = Objects.requireNonNull(sslFactory);
            this.certificates = Objects.requireNonNull(certificates);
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
                    link.tls = TlsConnection.handshake(link.tcp, connection.endpoint, deadline, sslFactory);
                    certificates.verify(connection.endpoint, link.tls.getSession());
                    afterTls(link, connection.endpoint, deadline);
                    deadline.remainingMillis();
                    connection.secure = true;
                }
            } finally { watchdog.cancel(); }
            link.stream().setSoTimeout(connection.endpoint.getTimeoutMillis());
        }

        void afterTls(TcpLink link, Endpoint endpoint, Deadline deadline) throws IOException { }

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

}

package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import dev.wearos.communication.transport.SocketProtocolAdapter.TcpLink;
import java.io.*;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import javax.net.ssl.SSLSocketFactory;

/** One binary CMW1 envelope per message over authenticated WSS at /cmw1. */
public final class WebSocketProtocolAdapter implements ProtocolAdapter {
    private final WsLifecycle lifecycle;

    public WebSocketProtocolAdapter(ExecutorService executor) {
        this(executor, (SSLSocketFactory) SSLSocketFactory.getDefault());
    }

    public WebSocketProtocolAdapter(ExecutorService executor, SSLSocketFactory factory) {
        this(executor, factory, new CertificatePolicy());
    }

    public WebSocketProtocolAdapter(ExecutorService executor, SSLSocketFactory factory, CertificatePolicy policy) {
        lifecycle = new WsLifecycle(executor, factory, policy);
    }

    public void configure(CommunicationConfiguration config) { lifecycle.configure(config); }
    public void connect(Endpoint endpoint, Listener listener, Completion done) { lifecycle.connect(endpoint, listener, done); }
    public void send(MessageEnvelope message, Completion done) { lifecycle.send(message, done); }
    public void disconnect(Completion done) { lifecycle.disconnect(done); }
    public State state() { return lifecycle.state; }
    public ProtocolCapabilities capabilities() { return lifecycle.capabilities(); }
    public void close() { lifecycle.close(); }

    private static final class WsLifecycle extends SocketProtocolAdapter.TcpLifecycle {
        private final SecureRandom random = new SecureRandom();

        WsLifecycle(ExecutorService executor, SSLSocketFactory factory, CertificatePolicy policy) {
            super(executor, factory, policy);
        }

        @Override void validate(CommunicationConfiguration config) {
            if (config.getWireMode() != CommunicationConfiguration.WireMode.VERSIONED_WEBSOCKET
                    || config.getSecurityMode() != CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED)
                throw new IllegalArgumentException("secure WebSocket required");
        }

        @Override void afterTls(TcpLink link, Endpoint endpoint, Deadline deadline) throws IOException {
            WebSocketUpgrade.perform(link.stream(), endpoint, deadline, random);
        }

        @Override byte[] encode(MessageEnvelope message, CommunicationConfiguration config) throws IOException {
            return WireCodec.encode(message, config.getMaxMessageBytes());
        }

        @Override void write(Connection<TcpLink> connection, byte[] bytes) throws IOException {
            sendFrame(connection, WebSocketWire.OPCODE_BINARY, bytes);
        }

        private void sendFrame(Connection<TcpLink> connection, int opcode, byte[] bytes) throws IOException {
            WriteWatchdog<TcpLink> timer = watch(connection, connection.endpoint.getTimeoutMillis(), "WebSocket write");
            try {
                synchronized (connection.socket) {
                    OutputStream out = connection.socket.stream().getOutputStream();
                    WebSocketWire.writeClientFrame(out, opcode, bytes, random);
                    out.flush();
                }
            } finally { timer.cancel(); }
        }

        @Override void read(Connection<TcpLink> connection) throws IOException {
            int limit = connection.configuration.getMaxMessageBytes();
            WebSocketWire.Reader reader = new WebSocketWire.Reader(connection.socket.stream(),
                    connection.endpoint.getTimeoutMillis(), limit);
            while (active(connection)) {
                WebSocketWire.Frame frame = reader.next();
                switch (frame.opcode) {
                    case WebSocketWire.OPCODE_BINARY:
                        deliver(connection, WireCodec.decode(frame.payload, limit));
                        break;
                    case WebSocketWire.OPCODE_PING:
                        sendFrame(connection, WebSocketWire.OPCODE_PONG, frame.payload);
                        break;
                    case WebSocketWire.OPCODE_CLOSE:
                        sendFrame(connection, WebSocketWire.OPCODE_CLOSE, frame.payload);
                        return;
                    case WebSocketWire.OPCODE_PONG: break;
                    default: throw new IOException("unexpected opcode");
                }
            }
        }
    }
}

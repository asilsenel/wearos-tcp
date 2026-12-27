package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import java.io.IOException;
import java.net.DatagramSocket;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import javax.net.ssl.SSLHandshakeException;
import org.bouncycastle.tls.DTLSTransport;
import org.bouncycastle.tls.TlsException;

/** Authenticated best-effort datagrams. No fallback to cleartext or replay of application sends. */
public final class DtlsProtocolAdapter implements ProtocolAdapter {
    private final Owner owner;

    public DtlsProtocolAdapter(ExecutorService io, DevicePairing pair) { owner = new Owner(io, pair); }
    public void configure(CommunicationConfiguration config) { owner.configure(config); }
    public void connect(Endpoint endpoint, Listener listener, Completion done) { owner.connect(endpoint, listener, done); }
    public void send(MessageEnvelope message, Completion done) { owner.send(message, done); }
    public void disconnect(Completion done) { owner.disconnect(done); }
    public State state() { return owner.state; }
    public ProtocolCapabilities capabilities() { return owner.capabilities(); }
    public void close() { owner.close(); }

    private static final class Link {
        final DatagramSocket socket;
        DTLSTransport channel;
        Link() throws IOException { socket = new DatagramSocket(null); }
    }

    private static final class Owner extends AdapterLifecycle<Link> {
        private final DevicePairing pair;
        Owner(ExecutorService io, DevicePairing pair) {
            super(io, "comm-dtls-reader");
            this.pair = Objects.requireNonNull(pair);
        }

        @Override void validate(CommunicationConfiguration config) {
            if (config.getWireMode() != CommunicationConfiguration.WireMode.DTLS_ENVELOPE)
                throw new IllegalArgumentException("DTLS configuration required");
        }

        @Override void open(Connection<Link> c) throws IOException {
            Link link = new Link();
            if (!publish(c, link)) return;
            Deadline deadline = Deadline.afterMillis(c.endpoint.getTimeoutMillis());
            WriteWatchdog<Link> timer = watch(c, deadline.remainingMillis(), "DTLS setup");
            try {
                link.socket.connect(Deadline.resolve(c.endpoint.getHost(), deadline)[0], c.endpoint.getPort());
                link.channel = DtlsChannel.connect(link.socket, pair, (int) deadline.remainingMillis());
                deadline.remainingMillis();
                if (link.channel.getSendLimit() < c.configuration.getMaxMessageBytes())
                    throw new IOException("negotiated datagram size too small");
                if (pair.isRevoked()) throw new SSLHandshakeException("pairing revoked");
                c.secure = true;
            } catch (TlsException failure) {
                SSLHandshakeException error = new SSLHandshakeException("DTLS negotiation failed");
                error.initCause(failure);
                throw error;
            } finally { timer.cancel(); }
        }

        @Override byte[] encode(MessageEnvelope message, CommunicationConfiguration config) throws IOException {
            return WireCodec.encode(message, config.getMaxMessageBytes());
        }

        @Override void write(Connection<Link> c, byte[] data) throws IOException {
            if (pair.isRevoked()) throw new IOException("pairing revoked");
            WriteWatchdog<Link> timer = watch(c, c.endpoint.getTimeoutMillis(), "DTLS send");
            try { c.socket.channel.send(data, 0, data.length); }
            finally { timer.cancel(); }
        }

        @Override void read(Connection<Link> c) throws IOException {
            int limit = c.configuration.getMaxMessageBytes();
            byte[] buffer = new byte[1201];
            while (active(c) && !pair.isRevoked()) {
                int count = c.socket.channel.receive(buffer, 0, buffer.length, 1000);
                if (count < 0) continue;
                if (pair.isRevoked()) return;
                try { deliver(c, WireCodec.decode(Arrays.copyOf(buffer, count), limit)); }
                catch (IOException invalid) {
                    report(c, error(CommunicationError.Code.PROTOCOL, "invalid DTLS envelope", invalid));
                }
            }
        }

        @Override void abort(Link link) { link.socket.close(); }
    }
}

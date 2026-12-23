package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;

/**
 * Connected, peer-filtered best-effort datagrams, without retries or fragmentation.
 * Shares TCP's bounded queue/lifecycle; socket closure cannot interrupt JVM DNS.
 * Callbacks must not block. The supplied executor remains owned by the caller.
 * Malformed/oversized input reports PROTOCOL while remaining CONNECTED. Cancellation,
 * synchronous admission results and CONNECTED notification ordering match TCP.
 */
public final class UdpProtocolAdapter implements ProtocolAdapter {
    private final UdpLifecycle lifecycle;

    public UdpProtocolAdapter(ExecutorService executor) {
        lifecycle = new UdpLifecycle(executor);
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

    private static final class UdpLifecycle extends SocketProtocolAdapter.Lifecycle<DatagramSocket> {
        UdpLifecycle(ExecutorService executor) { super(executor, "comm-udp-reader"); }

        @Override void validate(CommunicationConfiguration configuration) {
            if (configuration.getWireMode() != CommunicationConfiguration.WireMode.UDP_ENVELOPE) {
                throw new IllegalArgumentException("UDP configuration required");
            }
        }

        @Override void open(SocketProtocolAdapter.Connection<DatagramSocket> connection) throws IOException {
            DatagramSocket socket = new DatagramSocket(null);
            if (!publish(connection, socket)) return;
            Deadline deadline = Deadline.afterMillis(connection.endpoint.getTimeoutMillis());
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, deadline.remainingMillis()));
            socket.connect(Deadline.resolve(connection.endpoint.getHost(), deadline)[0], connection.endpoint.getPort());
        }

        @Override byte[] encode(MessageEnvelope message, CommunicationConfiguration configuration) throws IOException {
            return WireCodec.encode(message, configuration.getMaxMessageBytes());
        }

        @Override void write(SocketProtocolAdapter.Connection<DatagramSocket> connection, byte[] bytes) throws IOException {
            DatagramSocket socket = connection.socket;
            WriteWatchdog<DatagramSocket> watchdog = WriteWatchdog.arm(connection.endpoint.getTimeoutMillis(), socket, () -> { connection.timedOut = true; dispose(socket); });
            try { socket.send(new DatagramPacket(bytes, bytes.length)); }
            finally { watchdog.cancel(); }
        }

        @Override void read(SocketProtocolAdapter.Connection<DatagramSocket> connection) throws IOException {
            // Extra byte distinguishes an allowed 1200-byte packet from a truncated oversize packet.
            byte[] buffer = new byte[CommunicationConfiguration.MAX_UDP_DATAGRAM_BYTES + 1];
            while (active(connection)) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    connection.socket.receive(packet);
                } catch (SocketTimeoutException idle) {
                    continue;
                }
                if (!packet.getAddress().equals(connection.socket.getInetAddress())
                        || packet.getPort() != connection.socket.getPort()) continue;
                if (packet.getLength() > connection.configuration.getMaxMessageBytes()) {
                    report(connection, SocketProtocolAdapter.error(CommunicationError.Code.PROTOCOL, "oversized UDP datagram", null));
                    continue;
                }
                byte[] frame = Arrays.copyOfRange(packet.getData(), packet.getOffset(), packet.getOffset() + packet.getLength());
                try {
                    deliver(connection, WireCodec.decode(frame, connection.configuration.getMaxMessageBytes()));
                } catch (IOException | IllegalArgumentException malformed) {
                    report(connection, SocketProtocolAdapter.error(CommunicationError.Code.PROTOCOL, "malformed UDP datagram", malformed));
                }
            }
        }

        @Override void dispose(DatagramSocket socket) { if (socket != null) socket.close(); }
    }
}

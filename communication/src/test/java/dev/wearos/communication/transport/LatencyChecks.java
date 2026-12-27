package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.demo.LoopbackPeer;
import dev.wearos.communication.peer.PeerProtocolServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocketFactory;

/**
 * Nagle's algorithm holds a small segment until the previous one is acknowledged, and the receiver
 * may delay that ACK (40 ms on Linux). Left on, it dominates every TCP round trip measured here.
 */
public final class LatencyChecks {
    /** Far above a loopback round trip, well below the shortest delayed ACK. */
    private static final double MAX_MEDIAN_MILLIS = 20;

    public static void main(String[] args) throws Exception {
        adapterDisablesNagle();
        ExecutorService workers = Executors.newCachedThreadPool();
        try (LoopbackPeer peer = new LoopbackPeer(workers, "latency"); PeerProtocolServer server = new PeerProtocolServer(0, workers, "latency")) {
            peer.start();
            server.start();
            echoIsNotDelayed("LoopbackPeer", peer.tcpPort(), workers);
            echoIsNotDelayed("PeerProtocolServer", server.getPort(), workers);
        } finally { workers.shutdownNow(); }
        System.out.println("LatencyChecks passed");
    }

    private static void adapterDisablesNagle() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CapturingFactory factory = new CapturingFactory();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor, factory);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            adapter.configure(configuration(CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED));
            CompletableFuture<String> connected = new CompletableFuture<>();
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1", server.getLocalPort(), 1000), new Echoes(),
                    error -> connected.complete(String.valueOf(error)));
            connected.get(3, TimeUnit.SECONDS);
            // Plain and TLS connections share the TCP socket that is handed to the TLS factory.
            check(Boolean.TRUE.equals(factory.noDelay), "TCP_NODELAY was not set before the connection was used");
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static void echoIsNotDelayed(String peer, int port, ExecutorService workers) throws Exception {
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(workers);
        Echoes echoes = new Echoes();
        try {
            adapter.configure(configuration(CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST));
            CompletableFuture<String> connected = new CompletableFuture<>();
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1", port, 1000), echoes,
                    error -> connected.complete(error == null ? "" : error.getMessage()));
            check(connected.get(3, TimeUnit.SECONDS).isEmpty(), peer + " did not accept the adapter");
            double[] millis = new double[41];
            for (int i = 0; i < millis.length; i++) {
                long start = System.nanoTime();
                adapter.send(new MessageEnvelope(1, "latency", "m" + i, i, 0, new byte[32], 1196), error -> { });
                check(echoes.received.poll(3, TimeUnit.SECONDS) != null, peer + " did not echo message " + i);
                millis[i] = (System.nanoTime() - start) / 1e6;
            }
            Arrays.sort(millis);
            double median = millis[millis.length / 2];
            System.out.printf(Locale.ROOT, "LATENCY peer=%s medianMs=%.3f%n", peer, median);
            check(median < MAX_MEDIAN_MILLIS, peer + " echo median was " + median + " ms; is Nagle's algorithm on?");
        } finally { adapter.close(); }
    }

    private static CommunicationConfiguration configuration(CommunicationConfiguration.SecurityMode security) {
        return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP, security,
                CommunicationConfiguration.Delivery.RELIABLE, 1200, 4, 4800);
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    private static final class Echoes implements ProtocolAdapter.Listener {
        final BlockingQueue<MessageEnvelope> received = new ArrayBlockingQueue<>(64);
        public void onMessage(MessageEnvelope message) { received.offer(message); }
        public void onStateChanged(ProtocolAdapter.State state) { }
        public void onError(CommunicationError error) { }
    }

    /** Records the option on the connected TCP socket, then refuses to layer TLS on it. */
    private static final class CapturingFactory extends SSLSocketFactory {
        volatile Boolean noDelay;
        @Override public Socket createSocket(Socket tcp, String host, int port, boolean autoClose) throws IOException {
            noDelay = tcp.getTcpNoDelay();
            throw new IOException("captured");
        }
        @Override public Socket createSocket(String host, int port) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(InetAddress host, int port) { throw new UnsupportedOperationException(); }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) { throw new UnsupportedOperationException(); }
        @Override public String[] getDefaultCipherSuites() { return new String[0]; }
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
    }

    private LatencyChecks() { }
}

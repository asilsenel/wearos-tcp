package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;

import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Deterministic transport deadline checks using loopback peers only. */
public final class DeadlineChecks {
    public static void main(String[] args) throws Exception {
        slowDripFrameHasTotalDeadline();
        slowDripLegacyLineHasTotalDeadline();
        dnsDeadlineDoesNotBlockConnectWorker();
        unansweredLookupDoesNotDelayOthers();
        blockedWriteIsClosedByBoundedWatchdog();
        watchdogCancellationAndStaleIdentityAreSafe();
        heldTlsHandshakeHasOverallDeadline();
        System.out.println("DeadlineChecks passed");
    }

    private static void slowDripFrameHasTotalDeadline() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        Events events = new Events();
        try (ServerSocket server = loopbackServer()) {
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 2, 2400));
            Result connected = new Result();
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1", server.getLocalPort(), 120), events, connected);
            try (Socket peer = server.accept()) {
                connected.await(null);
                byte[] frame = WireCodec.encode(new MessageEnvelope(1, "s", "drip", 1, 0, new byte[40], 1200), 1196);
                byte[] wire = new byte[frame.length + 4];
                java.nio.ByteBuffer.wrap(wire).putInt(frame.length).put(frame);
                long start = System.nanoTime();
                try { for (byte value : wire) { peer.getOutputStream().write(value); peer.getOutputStream().flush(); Thread.sleep(25); } }
                catch (java.net.SocketException expected) { }
                await(() -> adapter.state() == ProtocolAdapter.State.FAILED && events.error != null, 2000, "slow-drip frame remained active");
                check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 800, "frame deadline waited for sender to stop");
                check(events.error == CommunicationError.Code.TIMEOUT, "slow-drip frame error was not TIMEOUT");
            }
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static void slowDripLegacyLineHasTotalDeadline() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        Events events = new Events();
        try (ServerSocket server = loopbackServer()) {
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 2, 2400));
            Result connected = new Result();
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1", server.getLocalPort(), 120), events, connected);
            try (Socket peer = server.accept()) {
                connected.await(null);
                long start = System.nanoTime();
                try { for (int i = 0; i < 80; i++) { peer.getOutputStream().write('x'); peer.getOutputStream().flush(); Thread.sleep(25); } }
                catch (java.net.SocketException expected) { }
                await(() -> adapter.state() == ProtocolAdapter.State.FAILED && events.error != null, 2000, "slow-drip line remained active");
                check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 800, "line deadline waited for sender to stop");
                check(events.error == CommunicationError.Code.TIMEOUT, "slow-drip line error was not TIMEOUT");
            }
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static void dnsDeadlineDoesNotBlockConnectWorker() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        try {
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 2, 2400));
            Result result = new Result();
            long start = System.nanoTime();
            adapter.connect(new ProtocolAdapter.Endpoint("deadline-check.invalid", 9, 80), new Events(), result);
            result.awaitFailure();
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1500, "DNS deadline exceeded overall bound");
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    /** The system resolver can take many seconds to give up, and nothing can interrupt it. */
    private static void unansweredLookupDoesNotDelayOthers() throws Exception {
        CountDownLatch answered = new CountDownLatch(1);
        Deadline.DNS.execute(() -> { try { answered.await(); } catch (InterruptedException ignored) { } });
        try { Deadline.resolve("127.0.0.1", Deadline.afterMillis(500)); }
        finally { answered.countDown(); }
    }

    private static void blockedWriteIsClosedByBoundedWatchdog() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        Events events = new Events();
        try (ServerSocket server = loopbackServer()) {
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE, 20_000_000, 1, 25_000_000));
            Result connected = new Result();
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1", server.getLocalPort(), 100), events, connected);
            try (Socket peer = server.accept()) {
                connected.await(null);
                peer.setReceiveBufferSize(1024);
                Result sent = new Result();
                adapter.send(new MessageEnvelope(1, "s", "blocked", 1, 0, new byte[18_000_000], 20_000_000), sent);
                sent.await(CommunicationError.Code.TIMEOUT);
                await(() -> events.error != null, 2000, "blocked write was not reported");
                check(events.error == CommunicationError.Code.TIMEOUT, "blocked write was reported as " + events.error);
            }
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static void watchdogCancellationAndStaleIdentityAreSafe() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        Object original = new Object();
        WriteWatchdog<Object> cancelled = WriteWatchdog.arm(80, original, () -> closed.set(true));
        cancelled.cancel();
        Thread.sleep(140);
        check(!closed.get(), "cancelled watchdog fired");

        try (ServerSocket server = loopbackServer();
             Socket oldSocket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
             Socket replacement = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort());
             Socket acceptedOld = server.accept(); Socket acceptedReplacement = server.accept()) {
            check(acceptedOld.isConnected(), "original connection was not established");
            acceptedReplacement.setSoTimeout(2000);
            WriteWatchdog<Socket> stale = WriteWatchdog.arm(80, oldSocket, () -> closeSocket(oldSocket));
            Thread.sleep(160);
            check(oldSocket.isClosed(), "expired watchdog did not close captured socket");
            check(!replacement.isClosed(), "expired watchdog closed replacement socket");
            replacement.getOutputStream().write(7);
            check(acceptedReplacement.getInputStream().read() == 7, "replacement socket was not usable");
            stale.cancel();
        }
    }

    private static void heldTlsHandshakeHasOverallDeadline() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        Events events = new Events();
        try (ServerSocket server = loopbackServer()) {
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 2, 2400));
            Result connected = new Result();
            long start = System.nanoTime();
            adapter.connect(new ProtocolAdapter.Endpoint("localhost", server.getLocalPort(), 120), events, connected);
            try (Socket held = server.accept()) {
                check(held.isConnected(), "TLS peer was not accepted");
                connected.await(CommunicationError.Code.TIMEOUT);
                await(() -> events.error != null, 2000, "held TLS handshake was not reported");
                check(events.error == CommunicationError.Code.TIMEOUT, "held TLS handshake was reported as " + events.error);
                check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1000, "TLS deadline was not overall");
            }
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static ServerSocket loopbackServer() throws java.io.IOException {
        ServerSocket server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        server.setSoTimeout(2000);
        return server;
    }
    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (java.io.IOException ignored) { }
    }

    private static void await(java.util.function.BooleanSupplier condition, long timeout, String message) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        check(condition.getAsBoolean(), message);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    private static final class Events implements ProtocolAdapter.Listener {
        volatile CommunicationError.Code error;
        public void onStateChanged(ProtocolAdapter.State state) { }
        public void onMessage(MessageEnvelope message) { }
        public void onError(CommunicationError error) { this.error = error.getCode(); }
    }
    private static final class Result implements ProtocolAdapter.Completion {
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile CommunicationError error;
        public void onComplete(CommunicationError error) { this.error = error; done.countDown(); }
        void await(CommunicationError.Code expected) throws Exception {
            check(done.await(2, TimeUnit.SECONDS), "completion did not arrive");
            check((error == null ? null : error.getCode()) == expected, "expected " + expected + " but completed with "
                    + (error == null ? "success" : error.getCode() + " " + error.getMessage()));
        }
        void awaitFailure() throws Exception {
            check(done.await(2, TimeUnit.SECONDS), "completion did not arrive");
            check(error != null && (error.getCode() == CommunicationError.Code.TIMEOUT
                    || error.getCode() == CommunicationError.Code.IO), "unexpected DNS failure");
        }
    }
}

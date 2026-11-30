package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Behavioral loopback checks, with a controlled executor for deterministic queue races. */
public final class AdapterLifecycleChecks {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final long WAIT_MILLIS = 3000;

    public static void main(String[] args) throws Exception {
        for (boolean udp : new boolean[]{false, true}) {
            queuedConnectCancellation(udp);
            rejectedConnect(udp);
            boundedFifoAndClose(udp);
            byteAdmission(udp);
            rejectedSend(udp);
            reconnectCannotSendOldWork(udp);
        }
        tcpSingleThreadIdleAndPartialTimeout();
        udpSingleThreadIdleMalformedOversizeAndPeerFilter();
        framePrefixIsPartOfLimit();
        legacyUtf8BoundAndMalformedInput();
        callbacksOutsideLocksAndIsolated();
        stopOrdersConnectedNotification();
        readersStayBoundedAndTerminate();
    }

    private static void queuedConnectCancellation(boolean udp) throws Exception {
        ManualExecutor executor = new ManualExecutor();
        ProtocolAdapter adapter = adapter(udp, executor);
        try {
            adapter.configure(configuration(udp, 1200, 2, 2400));
            Result cancelled = new Result();
            adapter.connect(endpoint(9, 100), new Events(), cancelled);
            adapter.disconnect(new Result());
            cancelled.expect(CommunicationError.Code.CANCELLED);
            Result closed = new Result();
            adapter.connect(endpoint(9, 100), new Events(), closed);
            check(executor.tasks.size() == 1, "reconnect enqueued another drain");
            adapter.close();
            closed.expect(CommunicationError.Code.CLOSED);
            executor.runAll();
            check(adapter.state() == ProtocolAdapter.State.CLOSED, "queued connect resurrected close");
            check(cancelled.calls.get() == 1 && closed.calls.get() == 1, "cancel completed twice");
        } finally { adapter.close(); executor.shutdownNow(); }
    }

    private static void rejectedConnect(boolean udp) throws Exception {
        ManualExecutor executor = new ManualExecutor();
        executor.shutdown();
        ProtocolAdapter adapter = adapter(udp, executor);
        try {
            adapter.configure(configuration(udp, 1200, 2, 2400));
            Result result = new Result();
            adapter.connect(endpoint(9, 100), new Events(), result);
            result.expect(CommunicationError.Code.RESOURCE_LIMIT);
            check(adapter.state() == ProtocolAdapter.State.FAILED, "rejected connect still active");
            adapter.close();
            check(result.calls.get() == 1, "rejected connect completed twice");
        } finally { adapter.close(); }
    }

    private static void boundedFifoAndClose(boolean udp) throws Exception {
        int wireSize = encodedSize(udp);
        try (Fixture fixture = new Fixture(udp, configuration(udp, 1200, 2, wireSize * 2))) {
            Result first = new Result(), second = new Result(), rejected = new Result();
            fixture.adapter.send(message(1), first);
            fixture.adapter.send(message(2), second);
            fixture.adapter.send(message(3), rejected);
            rejected.expect(CommunicationError.Code.RESOURCE_LIMIT);
            check(fixture.executor.tasks.size() == 1, "sends enqueued multiple executor tasks");
            check(first.calls.get() == 0 && second.calls.get() == 0, "queued send completed early");
            fixture.executor.runAll();
            first.expect(null);
            second.expect(null);
            check(fixture.receive().getSequence() == 1 && fixture.receive().getSequence() == 2, "FIFO order lost");
            Result closedFirst = new Result(), closedSecond = new Result();
            fixture.adapter.send(message(4), closedFirst);
            fixture.adapter.send(message(5), closedSecond);
            fixture.adapter.close();
            closedFirst.expect(CommunicationError.Code.CLOSED);
            closedSecond.expect(CommunicationError.Code.CLOSED);
            fixture.executor.runAll();
            check(closedFirst.calls.get() == 1 && closedSecond.calls.get() == 1, "queued close duplicated completion");
        }
    }

    private static void byteAdmission(boolean udp) throws Exception {
        int size = encodedSize(udp);
        try (Fixture fixture = new Fixture(udp, configuration(udp, 1200, 8, 2 * size - 1))) {
            Result first = new Result(), rejected = new Result();
            fixture.adapter.send(message(1), first);
            fixture.adapter.send(message(2), rejected);
            rejected.expect(CommunicationError.Code.RESOURCE_LIMIT);
            fixture.executor.runAll();
            first.expect(null);
            check(fixture.receive().getSequence() == 1, "byte rejection corrupted accepted frame");
        }
    }

    private static void rejectedSend(boolean udp) throws Exception {
        try (Fixture fixture = new Fixture(udp, configuration(udp, 1200, 2, 2400))) {
            fixture.executor.shutdown();
            Result result = new Result();
            fixture.adapter.send(message(1), result);
            result.expect(CommunicationError.Code.RESOURCE_LIMIT);
            check(fixture.adapter.state() == ProtocolAdapter.State.FAILED, "send rejection left connection active");
            if (!udp) check(fixture.peer.getInputStream().read() == -1, "rejected send leaked TCP socket");
            fixture.adapter.close();
            check(result.calls.get() == 1, "rejected send completed twice");
        }
    }

    private static void reconnectCannotSendOldWork(boolean udp) throws Exception {
        try (Fixture fixture = new Fixture(udp, configuration(udp, 1200, 2, 2400))) {
            Result old = new Result();
            fixture.adapter.send(message(11), old);
            fixture.adapter.disconnect(new Result());
            old.expect(CommunicationError.Code.CANCELLED);
            Result connected = new Result();
            fixture.adapter.connect(endpoint(fixture.port(), 500), fixture.events, connected);
            check(fixture.executor.tasks.size() == 1, "cancelled drain multiplied on reconnect");
            fixture.executor.runAll();
            connected.expect(null);
            if (!udp) {
                check(fixture.peer.getInputStream().read() == -1, "disconnect did not close old socket");
                fixture.peer.close();
                fixture.peer = fixture.server.accept();
                fixture.peer.setSoTimeout((int) WAIT_MILLIS);
            }
            Result fresh = new Result();
            fixture.adapter.send(message(22), fresh);
            fixture.executor.runAll();
            fresh.expect(null);
            check(fixture.receive().getSequence() == 22, "stale send reached replacement socket");
            check(old.calls.get() == 1, "cancelled send completed again after reconnect");
        }
    }

    private static void tcpSingleThreadIdleAndPartialTimeout() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        Events events = new Events();
        try (ServerSocket server = server()) {
            adapter.configure(configuration(false, 1200, 2, 2400));
            Result connected = new Result();
            adapter.connect(endpoint(server.getLocalPort(), 80), events, connected);
            try (Socket peer = server.accept()) {
                peer.setSoTimeout((int) WAIT_MILLIS);
                connected.expect(null);
                Thread.sleep(200); // More than two idle receive timeouts.
                Result sent = new Result();
                adapter.send(message(7), sent);
                sent.expect(null);
                check(readFrame(peer).getSequence() == 7, "single-thread executor could not send");
                writeFrame(peer, message(8));
                await(() -> events.messages.get() == 1, "TCP reader stopped after idle");
                peer.getOutputStream().write(new byte[]{0, 0});
                peer.getOutputStream().flush();
                await(() -> adapter.state() == ProtocolAdapter.State.FAILED, "partial prefix did not timeout");
                await(() -> events.lastError != null, "partial timeout did not report failure");
                check(events.lastError.getCode() == CommunicationError.Code.TIMEOUT, "partial timeout misclassified");
                check(peer.getInputStream().read() == -1, "partial timeout did not close socket");
            }
        } finally { adapter.close(); shutdown(executor); }
    }

    private static void udpSingleThreadIdleMalformedOversizeAndPeerFilter() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        UdpProtocolAdapter adapter = new UdpProtocolAdapter(executor);
        Events events = new Events();
        try (DatagramSocket peer = datagram(); DatagramSocket stranger = datagram()) {
            peer.setSoTimeout((int) WAIT_MILLIS);
            adapter.configure(configuration(true, 1200, 2, 2400));
            Result connected = new Result();
            adapter.connect(endpoint(peer.getLocalPort(), 60), events, connected);
            connected.expect(null);
            Thread.sleep(160);
            Result sent = new Result();
            adapter.send(message(1), sent);
            sent.expect(null);
            DatagramPacket request = new DatagramPacket(new byte[1201], 1201);
            peer.receive(request);
            byte[] valid = WireCodec.encode(message(2), 1200);
            stranger.send(reply(valid, request));
            peer.send(reply(new byte[]{1, 2, 3}, request));
            // A valid 1200-byte prefix plus one byte must be rejected, not truncated/decoded.
            MessageEnvelope maximum = new MessageEnvelope(1, "s", "m", 4, 0, new byte[1165]);
            byte[] oversized = java.util.Arrays.copyOf(WireCodec.encode(maximum, 1200), 1201);
            peer.send(reply(oversized, request));
            peer.send(reply(valid, request));
            await(() -> events.messages.get() >= 1 && events.errors.get() >= 2, "UDP did not isolate malformed/oversized input");
            Thread.sleep(150);
            check(events.messages.get() == 1, "UDP accepted stranger or oversize datagram");
            check(events.errors.get() == 2, "UDP malformed isolation error count");
            check(adapter.state() == ProtocolAdapter.State.CONNECTED, "UDP idle or bad datagram ended connection");
        } finally { adapter.close(); shutdown(executor); }
    }

    private static void framePrefixIsPartOfLimit() throws Exception {
        int wireSize = encodedSize(false);
        try (Fixture fixture = new Fixture(false, configuration(false, wireSize - 1, 2, 2400))) {
            Result result = new Result();
            fixture.adapter.send(message(1), result);
            result.expect(CommunicationError.Code.PROTOCOL);
            check(fixture.executor.tasks.isEmpty(), "oversize frame reached executor");
            new DataOutputStream(fixture.peer.getOutputStream()).writeInt(wireSize - 4);
            fixture.peer.getOutputStream().flush();
            await(() -> fixture.adapter.state() == ProtocolAdapter.State.FAILED, "inbound limit omitted prefix");
            check(fixture.peer.getInputStream().read() == -1, "oversized frame socket leaked");
        }
        try (Fixture fixture = new Fixture(false, configuration(false, wireSize, 2, 2400))) {
            Result result = new Result();
            fixture.adapter.send(message(1), result);
            fixture.executor.runAll();
            result.expect(null);
            check(fixture.receive().getSequence() == 1, "exact wire limit rejected");
            writeFrame(fixture.peer, message(2));
            await(() -> fixture.events.messages.get() == 1, "exact-limit inbound frame rejected");
            Result forwarded = new Result();
            fixture.adapter.send(fixture.events.lastMessage, forwarded);
            fixture.executor.runAll();
            forwarded.expect(null);
            check(fixture.receive().getSequence() == 2, "forwarded envelope lost prefix budget");
        }
    }

    private static void legacyUtf8BoundAndMalformedInput() throws Exception {
        CommunicationConfiguration legacy = new CommunicationConfiguration(
                CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.ORDERED, 5, 2, 20);
        try (Fixture fixture = new Fixture(false, legacy)) {
            Result sent = new Result(), tooLarge = new Result();
            fixture.adapter.send(new MessageEnvelope(1, "s", "m", 0, 0, "€".getBytes(StandardCharsets.UTF_8)), sent);
            fixture.adapter.send(new MessageEnvelope(1, "s", "m", 0, 0, "€€".getBytes(StandardCharsets.UTF_8)), tooLarge);
            tooLarge.expect(CommunicationError.Code.PROTOCOL);
            fixture.executor.runAll();
            sent.expect(null);
            byte[] line = new byte[4];
            new DataInputStream(fixture.peer.getInputStream()).readFully(line);
            check(new String(line, StandardCharsets.UTF_8).equals("€\n"), "legacy UTF-8 changed");
            fixture.peer.getOutputStream().write("€\r\n".getBytes(StandardCharsets.UTF_8));
            fixture.peer.getOutputStream().flush();
            await(() -> fixture.events.messages.get() == 1, "legacy CRLF not decoded");
            fixture.peer.getOutputStream().write(new byte[]{(byte) 0xc0, '\n'});
            fixture.peer.getOutputStream().flush();
            await(() -> fixture.adapter.state() == ProtocolAdapter.State.FAILED, "malformed legacy UTF-8 accepted");
            check(fixture.peer.getInputStream().read() == -1, "malformed line socket leaked");
        }
        try (Fixture fixture = new Fixture(false, legacy)) {
            fixture.peer.getOutputStream().write("ééé\n".getBytes(StandardCharsets.UTF_8));
            fixture.peer.getOutputStream().flush();
            await(() -> fixture.adapter.state() == ProtocolAdapter.State.FAILED, "legacy counted chars instead of bytes");
        }
    }

    private static void callbacksOutsideLocksAndIsolated() throws Exception {
        try (Fixture fixture = new Fixture(false, configuration(false, 1200, 2, 2400))) {
            fixture.events.throwOnMessage = true;
            writeFrame(fixture.peer, message(1));
            writeFrame(fixture.peer, message(2));
            await(() -> fixture.events.messages.get() == 2, "listener exception killed reader");
            AtomicInteger completed = new AtomicInteger();
            fixture.adapter.send(message(3), error -> { completed.incrementAndGet(); throw new IllegalStateException("application callback"); });
            fixture.executor.runAll();
            check(completed.get() == 1 && fixture.receive().getSequence() == 3, "completion exception broke drain");
            Result cancelled = new Result();
            fixture.adapter.send(message(4), error -> {
                Thread other = new Thread(() -> fixture.adapter.disconnect(new Result()), "callback-lock-check");
                other.start();
                try { other.join(1000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                if (other.isAlive()) cancelled.onComplete(SocketProtocolAdapter.error(CommunicationError.Code.IO, "callback held lock", null));
                else cancelled.onComplete(error);
            });
            fixture.adapter.close();
            cancelled.expect(CommunicationError.Code.CLOSED);
            fixture.executor.runAll();
        }
    }

    private static void readersStayBoundedAndTerminate() throws Exception {
        await(() -> readers() == 0, "earlier adapter reader leaked");
        try (Fixture fixture = new Fixture(false, configuration(false, 1200, 2, 2400))) {
            for (int index = 0; index < 12; index++) {
                fixture.adapter.disconnect(new Result());
                fixture.peer.close();
                fixture.adapter.connect(endpoint(fixture.port(), 100), fixture.events, new Result());
                fixture.executor.runAll();
                fixture.peer = fixture.server.accept();
                check(readers() <= 1, "reconnect created unbounded reader threads");
            }
        }
        await(() -> readers() == 0, "close did not terminate owned reader");
    }

    private static void stopOrdersConnectedNotification() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(2);
        AtomicInteger lateConnected = new AtomicInteger();
        Result connected = new Result();
        Thread firstStop = new Thread(() -> { adapter.close(); stopped.countDown(); }, "adapter-first-stop");
        Thread secondStop = new Thread(() -> { adapter.close(); stopped.countDown(); }, "adapter-second-stop");
        try (ServerSocket server = server()) {
            adapter.configure(configuration(false, 1200, 2, 2400));
            adapter.connect(endpoint(server.getLocalPort(), 500), new ProtocolAdapter.Listener() {
                @Override public void onMessage(MessageEnvelope message) { }
                @Override public void onError(CommunicationError error) { }
                @Override public void onStateChanged(ProtocolAdapter.State state) {
                    if (state != ProtocolAdapter.State.CONNECTED) return;
                    entered.countDown();
                    try { release.await(); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    if (stopped.getCount() != 2) lateConnected.incrementAndGet();
                }
            }, connected);
            try (Socket peer = server.accept()) {
                check(entered.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "CONNECTED notification missing");
                firstStop.start();
                await(() -> adapter.state() == ProtocolAdapter.State.CLOSED, "close did not change state");
                secondStop.start();
                check(!stopped.await(50, TimeUnit.MILLISECONDS), "stop returned during old CONNECTED notification");
                release.countDown();
                check(stopped.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "stop did not finish after notification");
                connected.expect(null); // Connect committed before these stops.
                check(lateConnected.get() == 0, "CONNECTED callback continued after stop returned");
                peer.setSoTimeout((int) WAIT_MILLIS);
                check(peer.getInputStream().read() == -1, "notification race leaked socket");
            }
        } finally {
            release.countDown();
            adapter.close();
            firstStop.join(WAIT_MILLIS);
            secondStop.join(WAIT_MILLIS);
            shutdown(executor);
        }
    }

    private static long readers() {
        return Thread.getAllStackTraces().keySet().stream().filter(thread -> thread.isAlive()
                && (thread.getName().equals("comm-tcp-reader") || thread.getName().equals("comm-udp-reader"))).count();
    }

    private static ProtocolAdapter adapter(boolean udp, ExecutorService executor) {
        return udp ? new UdpProtocolAdapter(executor) : new SocketProtocolAdapter(executor);
    }

    private static CommunicationConfiguration configuration(boolean udp, int messageLimit, int count, int bytes) {
        return new CommunicationConfiguration(udp ? CommunicationConfiguration.WireMode.UDP_ENVELOPE
                : CommunicationConfiguration.WireMode.VERSIONED_TCP,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                udp ? CommunicationConfiguration.Delivery.BEST_EFFORT : CommunicationConfiguration.Delivery.ORDERED,
                messageLimit, count, bytes);
    }

    private static MessageEnvelope message(long sequence) { return new MessageEnvelope(1, "s", "m", sequence, 0, new byte[]{42}); }
    private static int encodedSize(boolean udp) throws IOException { return WireCodec.encode(message(1), 1200).length + (udp ? 0 : 4); }
    private static ProtocolAdapter.Endpoint endpoint(int port, int timeout) { return new ProtocolAdapter.Endpoint(LOOPBACK.getHostAddress(), port, timeout); }
    private static ServerSocket server() throws IOException {
        ServerSocket socket = new ServerSocket(0, 8, LOOPBACK);
        socket.setSoTimeout((int) WAIT_MILLIS);
        return socket;
    }
    private static DatagramSocket datagram() throws IOException { return new DatagramSocket(0, LOOPBACK); }
    private static DatagramPacket reply(byte[] bytes, DatagramPacket request) { return new DatagramPacket(bytes, bytes.length, request.getAddress(), request.getPort()); }
    private static void writeFrame(Socket peer, MessageEnvelope message) throws IOException {
        byte[] frame = WireCodec.encode(message, 1200);
        DataOutputStream output = new DataOutputStream(peer.getOutputStream());
        output.writeInt(frame.length);
        output.write(frame);
        output.flush();
    }
    private static MessageEnvelope readFrame(Socket peer) throws IOException {
        DataInputStream input = new DataInputStream(peer.getInputStream());
        int size = input.readInt();
        check(size > 0 && size <= 1196, "bad outbound frame length");
        byte[] frame = new byte[size];
        input.readFully(frame);
        return WireCodec.decode(frame, 1196);
    }

    private static void await(BooleanSupplier condition, String failure) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        check(condition.getAsBoolean(), failure);
    }
    private static void check(boolean condition, String failure) { if (!condition) throw new AssertionError(failure); }
    private static void shutdown(ExecutorService executor) throws InterruptedException { executor.shutdownNow(); check(executor.awaitTermination(3, TimeUnit.SECONDS), "executor did not stop"); }

    private static final class Result implements ProtocolAdapter.Completion {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch ready = new CountDownLatch(1);
        volatile CommunicationError error;
        @Override public void onComplete(CommunicationError value) { error = value; calls.incrementAndGet(); ready.countDown(); }
        void expect(CommunicationError.Code code) throws InterruptedException {
            check(ready.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "completion missing");
            check(calls.get() == 1, "completion count " + calls.get());
            check(code == null ? error == null : error != null && error.getCode() == code,
                    "expected " + code + ", got " + (error == null ? "success" : error.getCode()));
        }
    }

    private static final class Events implements ProtocolAdapter.Listener {
        final AtomicInteger messages = new AtomicInteger(), errors = new AtomicInteger();
        volatile CommunicationError lastError;
        volatile MessageEnvelope lastMessage;
        volatile boolean throwOnMessage;
        @Override public void onMessage(MessageEnvelope message) {
            lastMessage = message;
            messages.incrementAndGet();
            if (throwOnMessage) throw new IllegalStateException("application listener");
        }
        @Override public void onStateChanged(ProtocolAdapter.State state) { }
        @Override public void onError(CommunicationError error) { lastError = error; errors.incrementAndGet(); }
    }

    private static final class Fixture implements AutoCloseable {
        final boolean udp;
        final ManualExecutor executor = new ManualExecutor();
        final ProtocolAdapter adapter;
        final Events events = new Events();
        final ServerSocket server;
        final DatagramSocket datagram;
        Socket peer;
        Fixture(boolean udp, CommunicationConfiguration configuration) throws Exception {
            this.udp = udp;
            server = udp ? null : server();
            datagram = udp ? datagram() : null;
            if (datagram != null) datagram.setSoTimeout((int) WAIT_MILLIS);
            adapter = adapter(udp, executor);
            adapter.configure(configuration);
            Result connected = new Result();
            adapter.connect(endpoint(port(), 500), events, connected);
            executor.runAll();
            connected.expect(null);
            if (!udp) { peer = server.accept(); peer.setSoTimeout((int) WAIT_MILLIS); }
        }
        int port() { return udp ? datagram.getLocalPort() : server.getLocalPort(); }
        MessageEnvelope receive() throws IOException {
            if (!udp) return readFrame(peer);
            DatagramPacket packet = new DatagramPacket(new byte[1201], 1201);
            datagram.receive(packet);
            return WireCodec.decode(java.util.Arrays.copyOf(packet.getData(), packet.getLength()), 1200);
        }
        @Override public void close() throws IOException {
            adapter.close();
            executor.shutdownNow();
            if (peer != null) peer.close();
            if (server != null) server.close();
            if (datagram != null) datagram.close();
        }
    }

    private static final class ManualExecutor extends AbstractExecutorService {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        boolean stopped;
        @Override public void execute(Runnable command) {
            if (stopped) throw new RejectedExecutionException("test executor rejected work");
            tasks.addLast(command);
        }
        void runAll() { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
        @Override public void shutdown() { stopped = true; }
        @Override public List<Runnable> shutdownNow() {
            stopped = true;
            List<Runnable> abandoned = new ArrayList<>(tasks);
            tasks.clear();
            return abandoned;
        }
        @Override public boolean isShutdown() { return stopped; }
        @Override public boolean isTerminated() { return stopped && tasks.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
    }
}

package dev.wearos.communication.verification;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import dev.wearos.communication.transport.UdpProtocolAdapter;
import dev.wearos.communication.transport.WireCodec;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Independent loopback regression checks for security, lifecycle, framing, and admission. */
public final class SecurityLifecycleChecks {
    private static final long WAIT_MILLIS = 2500L;
    private static final CommunicationConfiguration TCP = new CommunicationConfiguration(
            CommunicationConfiguration.WireMode.VERSIONED_TCP,
            CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
            CommunicationConfiguration.Delivery.RELIABLE, 1200, 4, 4800);
    private static final CommunicationConfiguration UDP = new CommunicationConfiguration(
            CommunicationConfiguration.WireMode.UDP_ENVELOPE,
            CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
            CommunicationConfiguration.Delivery.BEST_EFFORT, 1200, 2, 2400);

    public static void main(String[] args) throws Exception {
        securityTruthBeforeTlsConnection();
        oversizedEnvelopeAndFrameAreRejectedLocally();
        udpIdleThenValidReceive();
        closeDuringConnectRemainsClosed();
        failedOperationsCompleteOnce();
        sendAdmissionIsBounded();
    }

    private static void securityTruthBeforeTlsConnection() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        ServerSocket plain = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        AtomicInteger connected = new AtomicInteger();
        AtomicReference<CommunicationError> completionError = new AtomicReference<>();
        try {
            adapter.configure(new CommunicationConfiguration(
                    CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 2, 2400));
            check(!adapter.capabilities().hasAuthenticatedEncryption(), "TLS must not be reported before handshake");
            Thread acceptor = new Thread(() -> acceptAndClose(plain), "security-check-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
            adapter.connect(endpoint(plain.getLocalPort(), 1000), listener(connected, null), completionError::set);
            check(awaitError(completionError), "plaintext peer must not complete secure connect");
            check(connected.get() == 0, "secure adapter reported CONNECTED before TLS authentication");
            check(!adapter.capabilities().hasAuthenticatedEncryption(), "failed TLS connect must not leave secure truth enabled");
        } finally {
            adapter.close();
            close(plain);
            shutdown(executor);
        }
    }

    private static void oversizedEnvelopeAndFrameAreRejectedLocally() throws Exception {
        byte[] payload = new byte[64];
        expectIllegalArgument(() -> new MessageEnvelope(1, "s", "m", 0, 0, payload, 50),
                "envelope constructor accepted payload exceeding its local encoded bound");
        MessageEnvelope message = new MessageEnvelope(1, "session", "message", 1, 0, new byte[80], 1200);
        expectIOException(() -> WireCodec.encode(message, 100),
                "wire codec accepted a frame exceeding the caller's total encoded bound");
        byte[] valid = WireCodec.encode(new MessageEnvelope(1, "s", "m", 1, 0, new byte[1], 1200), 1200);
        expectIOException(() -> WireCodec.decode(valid, valid.length - 1),
                "wire decoder accepted a frame exceeding the receiver's total bound");
    }

    private static void udpIdleThenValidReceive() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        DatagramSocket peer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        UdpProtocolAdapter adapter = new UdpProtocolAdapter(executor);
        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<MessageEnvelope> value = new AtomicReference<>();
        AtomicReference<CommunicationError> failure = new AtomicReference<>();
        try {
            adapter.configure(UDP);
            adapter.connect(endpoint(peer.getLocalPort(), 100), listener(null, value, received, failure), failure::set);
            check(awaitState(adapter, ProtocolAdapter.State.CONNECTED), "UDP did not connect");
            Thread.sleep(150L); // prove a receive timeout does not terminate the loop
            MessageEnvelope expected = new MessageEnvelope(1, "udp", "valid", 7, 0, new byte[]{9, 8}, 1200);
            byte[] wire = WireCodec.encode(expected, 1200);
            AtomicReference<CommunicationError> sendFailure = new AtomicReference<>();
            adapter.send(expected, sendFailure::set);
            DatagramPacket inbound = new DatagramPacket(new byte[1200], 1200);
            peer.setSoTimeout((int) WAIT_MILLIS);
            peer.receive(inbound);
            peer.send(new DatagramPacket(wire, wire.length, inbound.getAddress(), inbound.getPort()));
            check(received.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "UDP valid datagram was not received after idle timeout");
            check(value.get() != null && Arrays.equals(value.get().getPayload(), expected.getPayload()), "UDP payload mismatch");
            check(sendFailure.get() == null, "UDP send failed: " + message(sendFailure.get()));
            check(failure.get() == null, "UDP receive reported unexpected error: " + message(failure.get()));
        } finally {
            adapter.close();
            close(peer);
            shutdown(executor);
        }
    }

    private static void closeDuringConnectRemainsClosed() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        CountDownLatch accepted = new CountDownLatch(1);
        AtomicInteger connected = new AtomicInteger();
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<CommunicationError> completionError = new AtomicReference<>();
        try {
            adapter.configure(new CommunicationConfiguration(
                    CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 4, 4800));
            Thread acceptor = new Thread(() -> { try { Socket s = server.accept(); accepted.countDown(); Thread.sleep(1500L); s.close(); } catch (Exception ignored) {} }, "close-check-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
            adapter.connect(endpoint(server.getLocalPort(), 1000), listener(connected, null), error -> { completions.incrementAndGet(); completionError.set(error); });
            check(accepted.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "connect did not reach loopback peer before cancellation");
            adapter.close();
            check(adapter.state() == ProtocolAdapter.State.CLOSED, "close did not immediately establish CLOSED");
            Thread.sleep(350L);
            check(adapter.state() == ProtocolAdapter.State.CLOSED, "late connect changed CLOSED state");
            check(connected.get() == 0, "CONNECTED callback occurred before TLS handshake cancellation completed");
            check(completions.get() == 1, "connect completion count was " + completions.get());
            check(completionError.get() != null && (completionError.get().getCode() == CommunicationError.Code.CANCELLED || completionError.get().getCode() == CommunicationError.Code.CLOSED),
                    "cancelled TLS connect completed with " + message(completionError.get()));
        } finally {
            adapter.close();
            close(server);
            shutdown(executor);
        }
    }

    private static void failedOperationsCompleteOnce() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        ServerSocket unused = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = unused.getLocalPort();
        unused.close();
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        try {
            adapter.configure(TCP);
            adapter.connect(endpoint(port, 150), listener(null, null, errors), error -> completions.incrementAndGet());
            Thread.sleep(500L);
            check(completions.get() == 1, "failed connect completion count was " + completions.get());
            check(errors.get() <= 1, "failed connect emitted duplicate listener errors: " + errors.get());
        } finally {
            adapter.close();
            shutdown(executor);
        }
    }

    private static void sendAdmissionIsBounded() throws Exception {
        ExecutorService executor = Executors.newCachedThreadPool();
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(executor);
        CountDownLatch accepted = new CountDownLatch(1);
        AtomicInteger completions = new AtomicInteger();
        AtomicInteger resourceErrors = new AtomicInteger();
        try {
            adapter.configure(new CommunicationConfiguration(
                    CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE, 1200, 4, 4800));
            Thread acceptor = new Thread(() -> { try { Socket s = server.accept(); accepted.countDown(); Thread.sleep(1500L); s.close(); } catch (Exception ignored) {} }, "admission-check-acceptor");
            acceptor.setDaemon(true);
            acceptor.start();
            adapter.connect(endpoint(server.getLocalPort(), 1000), listener(null, null), error -> { if (error != null) throw new AssertionError("connect failed: " + error.getMessage()); });
            check(awaitState(adapter, ProtocolAdapter.State.CONNECTED), "adapter was not connected before admission check");
            check(accepted.await(WAIT_MILLIS, TimeUnit.MILLISECONDS), "admission peer was not accepted");
            MessageEnvelope message = new MessageEnvelope(1, "s", "m", 0, 0, new byte[900], 1200);
            for (int i = 0; i < 5; i++) {
                adapter.send(message, error -> { completions.incrementAndGet(); if (error != null && error.getCode() == CommunicationError.Code.RESOURCE_LIMIT) resourceErrors.incrementAndGet(); });
            }
            check(awaitCount(completions, 5), "not every send completed exactly once: " + completions.get());
            check(completions.get() == 5, "send completion count was " + completions.get());
            check(resourceErrors.get() >= 1, "configured maxQueuedMessages=4 did not reject the fifth admitted send");
        } finally {
            adapter.close();
            close(server);
            shutdown(executor);
        }
    }

    private static ProtocolAdapter.Endpoint endpoint(int port, int timeout) { return new ProtocolAdapter.Endpoint("127.0.0.1", port, timeout); }
    private static ProtocolAdapter.Listener listener(AtomicInteger connected, AtomicReference<MessageEnvelope> value) { return listener(connected, value, null, new AtomicReference<CommunicationError>()); }
    private static ProtocolAdapter.Listener listener(AtomicInteger connected, AtomicReference<MessageEnvelope> value, CountDownLatch received, AtomicReference<CommunicationError> failure) {
        return new ProtocolAdapter.Listener() {
            public void onMessage(MessageEnvelope message) { if (value != null) value.set(message); if (received != null) received.countDown(); }
            public void onStateChanged(ProtocolAdapter.State state) { if (state == ProtocolAdapter.State.CONNECTED && connected != null) connected.incrementAndGet(); }
            public void onError(CommunicationError error) { if (failure != null) failure.set(error); }
        };
    }
    private static ProtocolAdapter.Listener listener(AtomicInteger connected, AtomicReference<MessageEnvelope> value, AtomicInteger errors) {
        return new ProtocolAdapter.Listener() {
            public void onMessage(MessageEnvelope message) { if (value != null) value.set(message); }
            public void onStateChanged(ProtocolAdapter.State state) { if (state == ProtocolAdapter.State.CONNECTED && connected != null) connected.incrementAndGet(); }
            public void onError(CommunicationError error) { if (errors != null) errors.incrementAndGet(); }
        };
    }
    private static boolean awaitError(AtomicReference<CommunicationError> error) throws InterruptedException { long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS); while (System.nanoTime() < end && error.get() == null) Thread.sleep(10L); return error.get() != null; }
    private static boolean awaitState(ProtocolAdapter adapter, ProtocolAdapter.State expected) throws InterruptedException { long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS); while (System.nanoTime() < end && adapter.state() != expected) Thread.sleep(10L); return adapter.state() == expected; }
    private static boolean awaitCount(AtomicInteger count, int expected) throws InterruptedException { long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS); while (System.nanoTime() < end && count.get() < expected) Thread.sleep(10L); return count.get() >= expected; }
    private static void acceptAndClose(ServerSocket server) { try { Socket s = server.accept(); s.close(); } catch (IOException ignored) {} }
    private static void await(CountDownLatch latch) { try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    private static void close(AutoCloseable closeable) { try { closeable.close(); } catch (Exception ignored) {} }
    private static void shutdown(ExecutorService executor) { executor.shutdownNow(); try { executor.awaitTermination(1, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
    private static String message(CommunicationError error) { return error == null ? "none" : error.getMessage(); }
    private static void check(boolean condition, String failure) { if (!condition) throw new AssertionError(failure); }
    private static void expectIOException(Throwing action, String failure) throws Exception { try { action.run(); throw new AssertionError(failure); } catch (IOException expected) {} }
    private static void expectIllegalArgument(Throwing action, String failure) throws Exception { try { action.run(); throw new AssertionError(failure); } catch (IllegalArgumentException expected) {} }
    private interface Throwing { void run() throws Exception; }
}

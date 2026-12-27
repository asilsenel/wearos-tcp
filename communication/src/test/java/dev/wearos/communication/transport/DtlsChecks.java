package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import dev.wearos.communication.session.SessionManager;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.*;

public final class DtlsChecks {
    public static void main(String[] args) throws Exception {
        try { DevicePairing.importToken("123456"); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { }
        try (DevicePairing issued = DevicePairing.issue();
             DevicePairing device = DevicePairing.importToken(issued.exportToken());
             DevicePairing other = DevicePairing.issue()) {
            exercise(issued, device, true);
            exercise(issued, other, false);
            issued.revoke();
            exercise(issued, device, false);
        }
        System.out.println("DTLS paired CMW1 echo, wrong device and revocation passed");
    }

    private static void exercise(DevicePairing server, DevicePairing client, boolean valid) throws Exception {
        ExecutorService io = Executors.newCachedThreadPool();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        BlockingQueue<MessageEnvelope> echoes = new LinkedBlockingQueue<>();
        CompletableFuture<CommunicationError> connected = new CompletableFuture<>();
        DtlsProtocolAdapter adapter = new DtlsProtocolAdapter(io, client);
        try (DatagramSocket socket = new DatagramSocket(0, InetAddress.getLoopbackAddress());
             SessionManager manager = new SessionManager(c -> adapter, System::nanoTime, timer, Runnable::run,
                     new SessionManager.Listener() {
                         public void onStateChanged(SessionManager.State state) { }
                         public void onMessage(MessageEnvelope m) { echoes.add(m); }
                         public void onError(CommunicationError e, SessionManager.Stage stage) { }
                     }, 16)) {
            io.submit(() -> {
                try { DtlsEchoPeer.serve(socket, server, 5000); }
                catch (IOException e) { if (valid && !socket.isClosed()) throw new AssertionError(e); }
            });
            CommunicationConfiguration cfg = new CommunicationConfiguration(
                    CommunicationConfiguration.WireMode.DTLS_ENVELOPE,
                    CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                    CommunicationConfiguration.Delivery.BEST_EFFORT, 1024, 4, 4096);
            manager.start(new ProtocolAdapter.Endpoint(socket.getLocalAddress().getHostAddress(), socket.getLocalPort(),
                    valid ? 5000 : 1200), cfg, CommunicationPolicy.secureDefault(), connected::complete);
            CommunicationError result = connected.get(7, TimeUnit.SECONDS);
            if ((result == null) != valid) throw new AssertionError(result == null ? "unexpected connection" : result.getMessage());
            assert adapter.capabilities().hasAuthenticatedEncryption() == valid;
            assert !adapter.capabilities().isOrdered() && !adapter.capabilities().isReliable();
            if (valid) {
                manager.send(new byte[]{3, 7}, e -> { });
                MessageEnvelope echo = echoes.poll(3, TimeUnit.SECONDS);
                assert echo != null && java.util.Arrays.equals(echo.getPayload(), new byte[]{3, 7});
            }
        } finally {
            timer.shutdownNow();
            io.shutdownNow();
            assert io.awaitTermination(4, TimeUnit.SECONDS);
        }
    }
}

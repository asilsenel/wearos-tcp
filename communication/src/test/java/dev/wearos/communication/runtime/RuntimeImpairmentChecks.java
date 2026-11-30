package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.intelligence.AdaptiveSelector;
import dev.wearos.communication.transport.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Application-layer loopback impairment; no system network configuration is changed. */
public final class RuntimeImpairmentChecks {
    public static void main(String[] args) throws Exception {
        jitterLossAndDuplicateEcho(); unavailableAlternative(); simultaneousLossExhaustsBudget(); candidateRotation();
        System.out.println("RuntimeImpairmentChecks passed scenarios=4");
    }
    private static void candidateRotation() throws Exception {
        FaultPeer peer = new FaultPeer(); ExecutorService io = Executors.newFixedThreadPool(4);
        AdaptiveRuntime runtime = null;
        try {
            List<CommunicationConfiguration> configs = Arrays.asList(config(CommunicationConfiguration.WireMode.VERSIONED_TCP),
                    config(CommunicationConfiguration.WireMode.VERSIONED_TCP), config(CommunicationConfiguration.WireMode.VERSIONED_TCP));
            Set<CommunicationConfiguration> observed = Collections.newSetFromMap(new ConcurrentHashMap<CommunicationConfiguration, Boolean>());
            List<AdaptiveRuntime.Candidate> candidates = new ArrayList<>();
            for (int i = 0; i < configs.size(); i++) candidates.add(new AdaptiveRuntime.Candidate("route-" + i, peer.tcpEndpoint(), configs.get(i)));
            runtime = new AdaptiveRuntime(c -> { observed.add(c); return new SocketProtocolAdapter(io); }, System::nanoTime,
                    candidates, new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { }
                        public void onMessage(MessageEnvelope m) { }
                        public void onError(CommunicationError e) { }
                    }, new AdaptiveRuntime.Settings(30, 200, 100, 3, 4, 3000, 40, 150), new AdaptiveSelector(System::nanoTime), new Random(4));
            runtime.start();
            await(() -> observed.size() == 3, 3000, "healthy standby starved third configured candidate");
        } finally {
            if (runtime != null) { runtime.close(); check(runtime.awaitTermination(3, TimeUnit.SECONDS), "rotation teardown"); }
            peer.close(); io.shutdownNow(); io.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
    private static void jitterLossAndDuplicateEcho() throws Exception {
        try (Fixture f = new Fixture(false, false)) {
            f.peer.scriptedImpairment(true); f.peer.duplicateEcho(true); f.runtime.start();
            await(() -> f.runtime.status().quality != null && f.runtime.status().quality.getJitterMillis() > 0
                    && f.runtime.status().quality.getLossFraction() > 0, 4000, "measured jitter and nonconsecutive loss");
            check(f.runtime.status().state != AdaptiveRuntime.State.FAILED, "intermittent impairment killed runtime");
            f.peer.scriptedImpairment(false);
            CompletableFuture<CommunicationError> sent = new CompletableFuture<>();
            f.runtime.send("duplicate-proof".getBytes(StandardCharsets.UTF_8), sent::complete);
            check(sent.get(2, TimeUnit.SECONDS) == null, "send rejected");
            check("duplicate-proof".equals(f.messages.poll(2, TimeUnit.SECONDS)), "missing data echo");
            check(f.messages.poll(250, TimeUnit.MILLISECONDS) == null, "duplicate delivered to application");
        }
    }
    private static void unavailableAlternative() throws Exception {
        try (Fixture f = new Fixture(true, true)) {
            f.runtime.start(); await(() -> ready(f.runtime), 3000, "source ready");
            Thread.sleep(700);
            check("tcp".equals(f.runtime.status().activeId) && ready(f.runtime), "unavailable target displaced source");
            check(f.runtime.status().handovers == 0, "unvalidated target committed");
        }
    }
    private static void simultaneousLossExhaustsBudget() throws Exception {
        try (Fixture f = new Fixture(true, false)) {
            f.runtime.start(); await(() -> ready(f.runtime), 3000, "source ready for loss");
            Thread.sleep(250); // Allow the bounded measurement session to establish.
            f.peer.drop(true);
            await(() -> f.runtime.status().state == AdaptiveRuntime.State.FAILED, 5000, "both peers silent exhaust budget");
            check(f.runtime.status().activeId == null, "failed source retained as active");
            check(f.runtime.status().recoveryAttempts <= 4, "retry budget exceeded");
        }
    }
    private static boolean ready(AdaptiveRuntime r) { return r.status().state == AdaptiveRuntime.State.ACTIVE
            && r.status().quality != null && r.status().quality.getConfidence() >= .1; }
    private static void await(Callable<Boolean> condition, long millis, String message) throws Exception {
        long start = System.nanoTime();
        while (!condition.call() && System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(millis)) Thread.sleep(10);
        check(condition.call(), message);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static final class Fixture implements AutoCloseable {
        final FaultPeer peer = new FaultPeer();
        final DatagramSocket silent = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        final ExecutorService io = Executors.newFixedThreadPool(4);
        final BlockingQueue<String> messages = new ArrayBlockingQueue<>(8);
        final AdaptiveRuntime runtime;
        Fixture(boolean alternative, boolean unavailable) throws Exception {
            List<AdaptiveRuntime.Candidate> candidates = new ArrayList<>();
            candidates.add(new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(), config(CommunicationConfiguration.WireMode.VERSIONED_TCP)));
            if (alternative) candidates.add(new AdaptiveRuntime.Candidate("udp", unavailable
                    ? new ProtocolAdapter.Endpoint("127.0.0.1", silent.getLocalPort(), 150) : peer.udpEndpoint(), config(CommunicationConfiguration.WireMode.UDP_ENVELOPE)));
            runtime = new AdaptiveRuntime(c -> c.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                    ? new UdpProtocolAdapter(io) : new SocketProtocolAdapter(io), System::nanoTime, candidates,
                    new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { }
                        public void onMessage(MessageEnvelope m) { messages.offer(new String(m.getPayload(), StandardCharsets.UTF_8)); }
                        public void onError(CommunicationError e) { }
                    }, new AdaptiveRuntime.Settings(40, 120, 150, 3, 4, 3000, 40, 150),
                    new AdaptiveSelector(System::nanoTime), new Random(99));
        }
        public void close() {
            runtime.close(); peer.close(); silent.close(); io.shutdownNow();
            try { check(runtime.awaitTermination(3, TimeUnit.SECONDS), "runtime teardown"); io.awaitTermination(2, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
        }
    }
    private static CommunicationConfiguration config(CommunicationConfiguration.WireMode mode) {
        return new CommunicationConfiguration(mode, CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
    }
}

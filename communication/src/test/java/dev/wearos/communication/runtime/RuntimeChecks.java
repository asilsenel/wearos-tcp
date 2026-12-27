package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.intelligence.AdaptiveSelector;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import dev.wearos.communication.transport.UdpProtocolAdapter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class RuntimeChecks {
    /**
     * For scenarios that require TCP to win at the start. The first session of a cold JVM on a busy
     * machine can take longer than FaultPeer's default, and the runtime then rightly settles on UDP.
     */
    private static final int COLD_START_MILLIS = 3000;

    public static void main(String[] args) throws Exception {
        FaultPeer peer = new FaultPeer();
        ExecutorService io = Executors.newFixedThreadPool(4);
        final List<AdaptiveRuntime.Status> statuses = new CopyOnWriteArrayList<AdaptiveRuntime.Status>();
        final List<String> messages = new CopyOnWriteArrayList<String>();
        final AtomicLong switchStarted = new AtomicLong();
        AdaptiveRuntime runtime = null;
        try {
            CommunicationConfiguration tcp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 32, 5000);
            CommunicationConfiguration udp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 32, 5000);
            List<AdaptiveRuntime.Candidate> candidates = Arrays.asList(
                    new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(COLD_START_MILLIS), tcp),
                    new AdaptiveRuntime.Candidate("udp", peer.udpEndpoint(COLD_START_MILLIS), udp));
            AdaptiveRuntime.Listener listener = new AdaptiveRuntime.Listener() {
                public void onStatus(AdaptiveRuntime.Status s) {
                    statuses.add(s);
                    if (s.state == AdaptiveRuntime.State.SWITCHING) switchStarted.set(System.nanoTime());
                    if (s.state == AdaptiveRuntime.State.ACTIVE && s.reason.startsWith("handover validated")) {
                        long at = switchStarted.getAndSet(0);
                        if (at != 0) System.out.printf(Locale.ROOT, "RUNTIME handoverTarget=%s validationMs=%.3f%n", s.activeId, (System.nanoTime() - at) / 1e6);
                    }
                }
                public void onMessage(MessageEnvelope m) { messages.add(new String(m.getPayload())); }
                public void onError(CommunicationError e) { }
            };
            AdaptiveRuntime.Settings settings = new AdaptiveRuntime.Settings(30, 250, 100, 3, 6, 5000, 30, 100);
            runtime = new AdaptiveRuntime(new SessionManager.AdapterFactory() {
                public ProtocolAdapter create(CommunicationConfiguration c) {
                    return c.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                            ? new UdpProtocolAdapter(io) : new SocketProtocolAdapter(io);
                }
            }, System::nanoTime, candidates, new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    listener, settings, new AdaptiveSelector(System::nanoTime,
                            new AdaptiveSelector.Weights(3, 2, 4, 1),
                            new AdaptiveSelector.Scales(100, 30, .1, 100_000),
                            30_000_000_000L, .1, .08, 200_000_000L, 0L, .03), new Random(9L));
            final AdaptiveRuntime checkedRuntime = runtime;
            checkedRuntime.start();
            await(() -> activeWithProbes(checkedRuntime, "tcp"), 5000, "stable TCP start and probes");
            check(Double.isNaN(runtime.status().quality.getGoodputBytesPerSecond()), "probes counted as payload");
            sendAndAwait(runtime, "payload-one", messages);
            sendAndAwait(runtime, "payload-two", messages);
            await(() -> checkedRuntime.status().quality.getGoodputBytesPerSecond() > 0, 2000, "application goodput");
            long handovers = runtime.status().handovers;
            Thread.sleep(350);
            check(runtime.status().handovers == handovers && "tcp".equals(runtime.status().activeId), "stable route did not switch");
            for (int delay = 25; delay <= 150; delay += 25) { peer.delay(delay); Thread.sleep(100); }
            await(() -> "udp".equals(checkedRuntime.status().activeId) && checkedRuntime.status().handovers > handovers, 7000, "controller UDP handover");
            sendAndAwait(checkedRuntime, "application-echo", messages);
            check(messages.contains("application-echo"), "application echo continued after handover");
            long udpHandover = runtime.status().handovers;
            Thread.sleep(100);
            check(runtime.status().handovers == udpHandover && "udp".equals(runtime.status().activeId), "dwell was bypassed");
            peer.delay(0); peer.udpDelay(150);
            await(() -> "tcp".equals(checkedRuntime.status().activeId) && checkedRuntime.status().handovers > udpHandover, 5000, "measurements switched back to TCP");
        } finally { if (runtime != null) { runtime.close(); runtime.awaitTermination(3000, TimeUnit.MILLISECONDS); } peer.close(); io.shutdownNow(); }
        reliablePolicyRejects();
        recoveryAfterPeerClose();
        burstDropRecovery();
        failedResumeRollsBack();
        System.out.println("RuntimeChecks passed scenarios=5");
    }
    private static boolean activeWithProbes(AdaptiveRuntime runtime, String id) {
        AdaptiveRuntime.Status s = runtime.status();
        return id.equals(s.activeId) && s.state == AdaptiveRuntime.State.ACTIVE && s.quality != null
                && s.quality.getConfidence() >= .1;
    }
    private static void reliablePolicyRejects() throws Exception {
        FaultPeer peer = new FaultPeer(); ExecutorService io = Executors.newFixedThreadPool(4);
        try {
            CommunicationConfiguration reliable = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.RELIABLE, 512, 16, 4096);
            CommunicationConfiguration udp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
            List<AdaptiveRuntime.Status> seen = new CopyOnWriteArrayList<AdaptiveRuntime.Status>();
            AdaptiveRuntime r = new AdaptiveRuntime(c -> c.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                    ? new UdpProtocolAdapter(io) : new SocketProtocolAdapter(io), System::nanoTime, Arrays.asList(
                    new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(), reliable), new AdaptiveRuntime.Candidate("udp", peer.udpEndpoint(), udp)),
                    new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.RELIABLE), new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { seen.add(s); }
                        public void onMessage(MessageEnvelope m) { }
                        public void onError(CommunicationError e) { }
                    },
                    new AdaptiveRuntime.Settings(30, 250, 100, 3, 3, 1000, 30, 100), new AdaptiveSelector(System::nanoTime), new Random(4));
            r.start(); await(() -> "tcp".equals(r.status().activeId), 5000, "reliable TCP start");
            peer.delay(150); Thread.sleep(1000);
            check(!"udp".equals(r.status().activeId), "reliable policy selected UDP");
            r.close(); check(r.awaitTermination(3000, TimeUnit.MILLISECONDS), "reliable runtime closed");
        } finally { peer.close(); io.shutdownNow(); }
    }
    private static void recoveryAfterPeerClose() throws Exception {
        FaultPeer peer = new FaultPeer(); ExecutorService io = Executors.newFixedThreadPool(3);
        AdaptiveRuntime r = null;
        try {
            CommunicationConfiguration tcp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
            List<AdaptiveRuntime.Status> seen = new CopyOnWriteArrayList<AdaptiveRuntime.Status>();
            List<String> recoveredMessages = new CopyOnWriteArrayList<String>();
            r = new AdaptiveRuntime(c -> new SocketProtocolAdapter(io), System::nanoTime,
                    Collections.singletonList(new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(), tcp)),
                    new CommunicationPolicy(false, true, false, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { seen.add(s); }
                        public void onMessage(MessageEnvelope m) { recoveredMessages.add(new String(m.getPayload())); }
                        public void onError(CommunicationError e) { }
                    }, new AdaptiveRuntime.Settings(30, 250, 100, 2, 3, 1000, 30, 100),
                    new AdaptiveSelector(System::nanoTime), new Random(5));
            final AdaptiveRuntime checked = r;
            checked.start(); await(() -> activeWithProbes(checked, "tcp"), 5000, "recovery test start");
            sendAndAwait(r, "before-reset", recoveredMessages);
            List<String> beforeSessions = peer.sessionIds();
            long recoveryStarted = System.nanoTime();
            peer.resetTcpClients();
            await(() -> hasState(seen, AdaptiveRuntime.State.RECOVERING), 3000, "socket-close RECOVERING status");
            await(() -> activeWithProbes(checked, "tcp"), 5000, "automatic reconnect ACTIVE");
            System.out.printf(Locale.ROOT, "RUNTIME resetToMeasuredActiveMs=%.3f%n", (System.nanoTime() - recoveryStarted) / 1e6);
            List<String> afterSessions = peer.sessionIds();
            check(afterSessions.size() > beforeSessions.size(), "reconnect did not reach peer");
            check(!afterSessions.get(afterSessions.size() - 1).equals(beforeSessions.get(beforeSessions.size() - 1)), "session id was reused");
            check(Collections.frequency(peer.applicationPayloads(), "before-reset") == 1, "old application payload was replayed");
            sendAndAwait(r, "after-reset", recoveredMessages);
            check(Collections.frequency(peer.applicationPayloads(), "after-reset") == 1, "new payload not delivered once");
            int priorStatuses = seen.size();
            int priorSessions = peer.sessionIds().size();
            checked.networkChanged(false);
            await(() -> seen.size() > priorStatuses && currentState(seen) == AdaptiveRuntime.State.RECOVERING
                    && checked.status().activeId == null, 3000, "network-down fresh recovery status");
            checked.networkChanged(true);
            await(() -> activeWithProbes(checked, "tcp") && peer.sessionIds().size() > priorSessions,
                    5000, "network-up fresh automatic recovery");
            sendAndAwait(checked, "after-network", recoveredMessages);
            check(Collections.frequency(peer.applicationPayloads(), "after-network") == 1, "network recovery echo was not once");
        } finally { if (r != null) { r.close(); r.awaitTermination(3000, TimeUnit.MILLISECONDS); } peer.close(); io.shutdownNow(); }
    }
    private static void burstDropRecovery() throws Exception {
        FaultPeer peer = new FaultPeer(); ExecutorService io = Executors.newFixedThreadPool(3); AdaptiveRuntime r = null;
        try {
            CommunicationConfiguration tcp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
            List<String> messages = new CopyOnWriteArrayList<String>();
            r = new AdaptiveRuntime(c -> new SocketProtocolAdapter(io), System::nanoTime,
                    Collections.singletonList(new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(), tcp)),
                    new CommunicationPolicy(false, true, false, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { }
                        public void onMessage(MessageEnvelope m) { messages.add(new String(m.getPayload())); }
                        public void onError(CommunicationError e) { }
                    }, new AdaptiveRuntime.Settings(40, 250, 100, 2, 4, 3000, 30, 100),
                    new AdaptiveSelector(System::nanoTime), new Random(6));
            final AdaptiveRuntime checked = r; checked.start(); await(() -> activeWithProbes(checked, "tcp"), 5000, "burst recovery start");
            List<String> before = peer.sessionIds(); peer.drop(true); Thread.sleep(850); peer.drop(false);
            await(() -> activeWithProbes(checked, "tcp"), 5000, "burst recovery ACTIVE");
            check(peer.sessionIds().size() > before.size(), "burst loss did not create a fresh session");
            sendAndAwait(checked, "after-burst", messages);
            check(Collections.frequency(messages, "after-burst") == 1, "burst recovery echo was not once");
        } finally { if (r != null) { r.close(); r.awaitTermination(3000, TimeUnit.MILLISECONDS); } peer.close(); io.shutdownNow(); }
    }
    private static void failedResumeRollsBack() throws Exception {
        FaultPeer peer = new FaultPeer(); ExecutorService io = Executors.newFixedThreadPool(4); AdaptiveRuntime r = null;
        try {
            CommunicationConfiguration tcp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
            CommunicationConfiguration udp = new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 512, 16, 4096);
            List<AdaptiveRuntime.Status> statuses = new CopyOnWriteArrayList<AdaptiveRuntime.Status>();
            List<String> messages = new CopyOnWriteArrayList<String>();
            r = new AdaptiveRuntime(c -> c.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE
                    ? new UdpProtocolAdapter(io) : new SocketProtocolAdapter(io), System::nanoTime,
                    Arrays.asList(new AdaptiveRuntime.Candidate("tcp", peer.tcpEndpoint(COLD_START_MILLIS), tcp),
                            new AdaptiveRuntime.Candidate("udp", peer.udpEndpoint(COLD_START_MILLIS), udp)),
                    new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
                    new AdaptiveRuntime.Listener() {
                        public void onStatus(AdaptiveRuntime.Status s) { statuses.add(s); }
                        public void onMessage(MessageEnvelope m) { messages.add(new String(m.getPayload())); }
                        public void onError(CommunicationError e) { }
                    }, new AdaptiveRuntime.Settings(40, 250, 100, 3, 4, 3000, 30, 100),
                    new AdaptiveSelector(System::nanoTime, new AdaptiveSelector.Weights(3, 2, 4, 1),
                            new AdaptiveSelector.Scales(100, 30, .1, 100_000), 30_000_000_000L, .1, .08,
                            200_000_000L, 0L, .03), new Random(7));
            final AdaptiveRuntime checked = r; checked.start(); await(() -> activeWithProbes(checked, "tcp"), 5000, "rollback start");
            long handovers = checked.status().handovers; peer.delay(150); peer.rejectResume(true);
            await(() -> hasReason(statuses, "handover rejected"), 7000, "peer RESUME rejection rollback");
            check("tcp".equals(checked.status().activeId) && checked.status().handovers == handovers, "failed target was not rolled back");
            sendAndAwait(checked, "retained-tcp", messages);
            check(Collections.frequency(messages, "retained-tcp") == 1, "retained TCP echo failed after rollback");
        } finally { if (r != null) { r.close(); r.awaitTermination(3000, TimeUnit.MILLISECONDS); } peer.close(); io.shutdownNow(); }
    }
    private static boolean hasReason(List<AdaptiveRuntime.Status> statuses, String text) {
        for (AdaptiveRuntime.Status s : statuses) if (s.reason != null && s.reason.contains(text)) return true;
        return false;
    }
    private static AdaptiveRuntime.State currentState(List<AdaptiveRuntime.Status> statuses) {
        return statuses.get(statuses.size() - 1).state;
    }
    private static boolean hasState(List<AdaptiveRuntime.Status> statuses, AdaptiveRuntime.State state) {
        for (AdaptiveRuntime.Status s : statuses) if (s.state == state) return true;
        return false;
    }
    private static void sendAndAwait(AdaptiveRuntime r, String text, List<String> messages) throws Exception {
        CountDownLatch done = new CountDownLatch(1); AtomicReference<CommunicationError> error = new AtomicReference<CommunicationError>();
        r.send(text.getBytes(), e -> { error.set(e); done.countDown(); });
        check(done.await(3000, TimeUnit.MILLISECONDS), "application send completion"); check(error.get() == null, "application send failed");
        await(() -> messages.contains(text), 3000, "application response");
    }
    private static void await(Callable<Boolean> condition, long timeout, String what) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (System.nanoTime() < end) { if (condition.call()) return; Thread.sleep(20); }
        throw new AssertionError("timeout: " + what);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private RuntimeChecks() { }
}

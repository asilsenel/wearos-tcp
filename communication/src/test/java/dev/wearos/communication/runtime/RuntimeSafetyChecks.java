package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.session.SessionWire;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Independent runtime safety checks; deliberately uses only public runtime/session APIs. */
public final class RuntimeSafetyChecks {
    private static final ProtocolAdapter.Endpoint ENDPOINT = new ProtocolAdapter.Endpoint("fake", 1, 100);
    private static final CommunicationConfiguration INSECURE = config(false, CommunicationConfiguration.Delivery.RELIABLE);
    private static final CommunicationConfiguration SECURE = config(true, CommunicationConfiguration.Delivery.ORDERED);

    public static void main(String[] args) throws Exception {
        secureHandoverFloorSurvivesRecovery();
        policyRejectsUnsafeCandidates();
        recoveryBudgetIsBounded();
        repeatedStartCreatesOneSession();
        closeDuringConnectIgnoresLateCallback();
        callbackOverloadFailsClosed();
        sendDuringHandoverUsesTheSource();
        System.out.println("RuntimeSafetyChecks passed");
    }

    private static void secureHandoverFloorSurvivesRecovery() throws Exception {
        Factory factory = new Factory();
        factory.insecureProbeDelayMillis = 80;
        AdaptiveRuntime runtime = runtime(factory, Arrays.asList(
                new AdaptiveRuntime.Candidate("insecure", ENDPOINT, INSECURE),
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT));
        try {
            runtime.start();
            await(() -> runtime.status().state == AdaptiveRuntime.State.ACTIVE, 1500, "initial active route");
            await(() -> runtime.status().handovers > 0 && "secure".equals(runtime.status().activeId), 5000,
                    "secure handover adapters=" + factory.created.size() + " active=" + runtime.status().activeId
                            + " handovers=" + runtime.status().handovers);
            factory.failSecureActive();
            await(() -> runtime.status().state == AdaptiveRuntime.State.RECOVERING
                    || runtime.status().state == AdaptiveRuntime.State.CONNECTING, 1500, "forced recovery");
            Thread.sleep(300);
            check(factory.noInsecureAfterSecure(), "recovery created insecure adapter after secure floor");
            check(factory.noDeliveryBelowOrderedAfterSecure(), "recovery selected weaker delivery after ordered floor");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    private static void policyRejectsUnsafeCandidates() throws Exception {
        Factory factory = new Factory();
        AdaptiveRuntime runtime = runtime(factory, Collections.singletonList(
                new AdaptiveRuntime.Candidate("insecure", ENDPOINT, INSECURE)),
                new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.ORDERED));
        try {
            runtime.start();
            await(() -> runtime.status().state == AdaptiveRuntime.State.FAILED, 1000, "ineligible policy failure");
            check(factory.created.isEmpty(), "secure policy instantiated an insecure adapter");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    private static void recoveryBudgetIsBounded() throws Exception {
        Factory factory = new Factory(); factory.alwaysFailConnect = true;
        AdaptiveRuntime runtime = runtime(factory, Collections.singletonList(
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.RELIABLE));
        try {
            runtime.start();
            await(() -> runtime.status().state == AdaptiveRuntime.State.FAILED, 1500, "recovery budget exhaustion");
            check(factory.created.size() <= 8, "recovery created more adapters than max attempts");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    private static void repeatedStartCreatesOneSession() throws Exception {
        Factory factory = new Factory();
        AdaptiveRuntime runtime = runtime(factory, Collections.singletonList(
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.BEST_EFFORT));
        try {
            runtime.start(); runtime.start(); runtime.start();
            await(() -> runtime.status().state == AdaptiveRuntime.State.ACTIVE, 1000, "active after repeated start");
            check(factory.created.size() == 1, "repeated start created duplicate session");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    private static void closeDuringConnectIgnoresLateCallback() throws Exception {
        Factory factory = new Factory(); factory.deferConnect = true;
        AdaptiveRuntime runtime = runtime(factory, Collections.singletonList(
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.BEST_EFFORT));
        runtime.start();
        await(() -> !factory.created.isEmpty(), 1000, "adapter creation");
        FakeAdapter adapter = factory.created.get(0);
        runtime.close();
        adapter.finishConnect(null);
        check(runtime.awaitTermination(2000, TimeUnit.MILLISECONDS), "close did not terminate after late connect");
        check(runtime.status().state == AdaptiveRuntime.State.STOPPED, "late connect changed terminal state");
    }

    private static void callbackOverloadFailsClosed() throws Exception {
        Factory factory = new Factory();
        AtomicInteger errors = new AtomicInteger();
        StatusGate gate = new StatusGate();
        AdaptiveRuntime runtime = runtime(factory, Collections.singletonList(
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.BEST_EFFORT),
                errors, gate);
        try {
            runtime.start();
            check(gate.entered.await(1000, TimeUnit.MILLISECONDS), "active status gate entered");
            await(() -> runtime.status().state == AdaptiveRuntime.State.ACTIVE, 1000, "active before overload");
            for (int i = 0; i < 500; i++) runtime.networkChanged(true);
            gate.release.countDown();
            await(() -> runtime.status().state == AdaptiveRuntime.State.FAILED, 2000, "queue overload fail closed");
            check(errors.get() > 0, "overload did not report an error");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    /** The source stays validated until the target commits, so a handover must not refuse messages. */
    private static void sendDuringHandoverUsesTheSource() throws Exception {
        Factory factory = new Factory();
        factory.insecureProbeDelayMillis = 80; // Makes the secure candidate preferable.
        CompletableFuture<String> sent = new CompletableFuture<>();
        AtomicReference<AdaptiveRuntime> owner = new AtomicReference<>();
        AdaptiveRuntime runtime = new AdaptiveRuntime(factory, System::nanoTime, Arrays.asList(
                new AdaptiveRuntime.Candidate("insecure", ENDPOINT, INSECURE),
                new AdaptiveRuntime.Candidate("secure", ENDPOINT, SECURE)),
                new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT),
                new AdaptiveRuntime.Listener() {
                    public void onStatus(AdaptiveRuntime.Status status) {
                        if (status.state != AdaptiveRuntime.State.SWITCHING || factory.deferConnect) return;
                        factory.deferConnect = true; // The target never connects: the handover stays open until its deadline.
                        factory.insecureProbeDelayMillis = 1;
                        owner.get().send("during-handover".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                error -> sent.complete(error == null ? "sent" : error.getCode() + " " + error.getMessage()));
                    }
                    public void onMessage(MessageEnvelope message) { }
                    public void onError(CommunicationError error) { }
                }, new AdaptiveRuntime.Settings(20, 40, 30, 100, 8, 1000, 1, 10),
                new dev.wearos.communication.intelligence.AdaptiveSelector(System::nanoTime), new Random(4));
        owner.set(runtime);
        try {
            runtime.start();
            String result = sent.get(5, TimeUnit.SECONDS);
            check("sent".equals(result), "message sent during a handover ended with: " + result);
            check(factory.payloads("insecure").contains("during-handover"), "message did not use the source route");
        } finally { runtime.close(); runtime.awaitTermination(2000, TimeUnit.MILLISECONDS); factory.close(); }
    }

    private static AdaptiveRuntime runtime(Factory factory, List<AdaptiveRuntime.Candidate> candidates,
                                           CommunicationPolicy policy) {
        return runtime(factory, candidates, policy, new AtomicInteger());
    }

    private static AdaptiveRuntime runtime(Factory factory, List<AdaptiveRuntime.Candidate> candidates,
                                           CommunicationPolicy policy, AtomicInteger errors) {
        return runtime(factory, candidates, policy, errors, null);
    }

    private static AdaptiveRuntime runtime(Factory factory, List<AdaptiveRuntime.Candidate> candidates,
                                           CommunicationPolicy policy, AtomicInteger errors, StatusGate gate) {
        AdaptiveRuntime.Settings settings = new AdaptiveRuntime.Settings(20, 40, 30, 100, 8, 1000, 1, 10);
        return new AdaptiveRuntime(factory, System::nanoTime, candidates, policy,
                new AdaptiveRuntime.Listener() {
                    public void onStatus(AdaptiveRuntime.Status status) {
                        if (gate != null && status.state == AdaptiveRuntime.State.ACTIVE) {
                            gate.entered.countDown();
                            try { gate.release.await(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                        }
                    }
                    public void onMessage(MessageEnvelope message) { }
                    public void onError(CommunicationError error) { errors.incrementAndGet(); }
                }, settings, new dev.wearos.communication.intelligence.AdaptiveSelector(System::nanoTime), new Random(4));
    }

    private static CommunicationConfiguration config(boolean secure, CommunicationConfiguration.Delivery delivery) {
        return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                secure ? CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                        : CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                delivery, 512, 32, 4096);
    }

    private static void await(Callable<Boolean> condition, long timeoutMillis, String label) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) { if (condition.call()) return; Thread.sleep(5); }
        throw new AssertionError("timeout: " + label);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    private static final class Factory implements SessionManager.AdapterFactory {
        final List<FakeAdapter> created = new CopyOnWriteArrayList<>();
        final ScheduledThreadPoolExecutor callbacks = new ScheduledThreadPoolExecutor(1);
        volatile boolean deferConnect, alwaysFailConnect;
        volatile long insecureProbeDelayMillis;
        public ProtocolAdapter create(CommunicationConfiguration configuration) {
            FakeAdapter adapter = new FakeAdapter(configuration, this);
            created.add(adapter); return adapter;
        }
        boolean secureCreated() { for (FakeAdapter a : created) if (a.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) return true; return false; }
        void failSecureActive() { for (FakeAdapter a : created) if (a.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED && a.state == ProtocolAdapter.State.CONNECTED) a.fail(); }
        boolean noInsecureAfterSecure() { boolean secure = false; for (FakeAdapter a : created) { if (a.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) secure = true; if (secure && a.configuration.getSecurityMode() != CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) return false; } return true; }
        boolean noDeliveryBelowOrderedAfterSecure() { boolean ordered = false; for (FakeAdapter a : created) { if (a.configuration.getDelivery() == CommunicationConfiguration.Delivery.ORDERED) ordered = true; if (ordered && a.configuration.getDelivery().ordinal() < CommunicationConfiguration.Delivery.ORDERED.ordinal()) return false; } return true; }
        List<String> payloads(String security) {
            List<String> all = new ArrayList<>();
            for (FakeAdapter a : created)
                if ((a.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) == "secure".equals(security)) all.addAll(a.payloads);
            return all;
        }
        void close() { callbacks.shutdownNow(); }
    }

    private static final class FakeAdapter implements ProtocolAdapter {
        final CommunicationConfiguration configuration; final Factory factory; final String peerId = "trusted-peer";
        volatile State state = State.NEW; volatile Listener listener; volatile Completion connectCompletion; int sends;
        final Queue<String> payloads = new ConcurrentLinkedQueue<>();
        FakeAdapter(CommunicationConfiguration configuration, Factory factory) { this.configuration = configuration; this.factory = factory; }
        public void configure(CommunicationConfiguration ignored) { state = State.CONFIGURED; }
        public void connect(Endpoint endpoint, Listener listener, Completion completion) { this.listener = listener; this.connectCompletion = completion; state = State.CONNECTING; if (!factory.deferConnect) finishConnect(factory.alwaysFailConnect ? new CommunicationError(CommunicationError.Code.IO, "injected", null) : null); }
        void finishConnect(CommunicationError error) { state = error == null ? State.CONNECTED : State.FAILED; if (connectCompletion != null) connectCompletion.onComplete(error); }
        public void send(MessageEnvelope message, Completion completion) {
            sends++;
            if (!SessionWire.isControl(message)) {
                payloads.add(new String(message.getPayload(), java.nio.charset.StandardCharsets.UTF_8));
                long delay = !capabilities().hasAuthenticatedEncryption() ? factory.insecureProbeDelayMillis : 1L;
                factory.callbacks.schedule(() -> {
                    if (state != State.CLOSED && listener != null) listener.onMessage(message);
                    completion.onComplete(null);
                }, delay, TimeUnit.MILLISECONDS);
                return;
            }
            SessionWire.Control control = SessionWire.parse(message).response == SessionWire.Response.REQUEST ? SessionWire.parse(message) : null;
            if (control != null) listener.onMessage(SessionWire.reply(message, peerId, new SessionWire.ResumeState() {
                public void onStart(String sessionId, String peer) { }
                public boolean knowsSession(String sessionId, long sequence) { return true; }
            }));
            completion.onComplete(null);
        }
        public void disconnect(Completion completion) { state = State.DISCONNECTED; completion.onComplete(null); }
        public State state() { return state; }
        public ProtocolCapabilities capabilities() { return new ProtocolCapabilities(configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED, true, true, true, configuration.getMaxMessageBytes()); }
        void fail() { state = State.FAILED; if (listener != null) listener.onStateChanged(State.FAILED); }
        public void close() { state = State.CLOSED; }
    }

    private static final class StatusGate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
    }

    private RuntimeSafetyChecks() { }
}

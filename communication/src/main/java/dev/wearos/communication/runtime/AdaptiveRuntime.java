package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.intelligence.AdaptiveSelector;
import dev.wearos.communication.intelligence.QualityEstimator;
import dev.wearos.communication.session.SessionManager;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Foreground/session-scoped feedback loop. Listener and factory calls must return promptly.
 * Owns its two executors; adapter I/O executor remains caller owned. Close is terminal.
 * Recovery starts a NEW logical session and NEVER replays ambiguous application sends.
 */
public final class AdaptiveRuntime implements AutoCloseable {
    public enum State { STOPPED, STARTING, CONNECTING, ACTIVE, DEGRADED, EVALUATING,
        SWITCHING, RECOVERING, FAILED, STOPPING }
    public interface Listener {
        void onStatus(Status status);
        void onMessage(MessageEnvelope message);
        void onError(CommunicationError error);
    }
    public static final class Candidate {
        public final String id;
        public final ProtocolAdapter.Endpoint endpoint;
        public final CommunicationConfiguration configuration;
        public Candidate(String id, ProtocolAdapter.Endpoint endpoint, CommunicationConfiguration configuration) {
            if (id == null || id.trim().isEmpty() || endpoint == null || configuration == null
                    || !configuration.isSessionMigratable()) throw new IllegalArgumentException("versioned candidate required");
            this.id = id; this.endpoint = endpoint; this.configuration = configuration;
        }
    }
    public static final class Status {
        public final State state;
        public final String activeId, reason, lastError;
        public final NetworkQualitySnapshot quality;
        public final int recoveryAttempts;
        public final long handovers;
        Status(State state, String activeId, String reason, String lastError,
               NetworkQualitySnapshot quality, int recoveryAttempts, long handovers) {
            this.state = state; this.activeId = activeId; this.reason = reason; this.lastError = lastError;
            this.quality = quality; this.recoveryAttempts = recoveryAttempts; this.handovers = handovers;
        }
    }
    public static final class Settings {
        public final long intervalMillis, probeTimeoutMillis, alternativeRetryMillis;
        public final int failureThreshold, maxRecoveryAttempts;
        public final long recoveryDeadlineMillis, baseRecoveryMillis, maxRecoveryMillis;
        public Settings(long intervalMillis, long probeTimeoutMillis, long alternativeRetryMillis,
                        int failureThreshold, int maxRecoveryAttempts, long recoveryDeadlineMillis,
                        long baseRecoveryMillis, long maxRecoveryMillis) {
            if (intervalMillis < 10 || probeTimeoutMillis < 10 || alternativeRetryMillis < intervalMillis
                    || failureThreshold < 1 || maxRecoveryAttempts < 1 || recoveryDeadlineMillis < 1
                    || baseRecoveryMillis < 1 || maxRecoveryMillis < baseRecoveryMillis
                    || intervalMillis > 60000 || probeTimeoutMillis > 60000 || alternativeRetryMillis > 600000
                    || recoveryDeadlineMillis > 3600000 || maxRecoveryMillis > recoveryDeadlineMillis)
                throw new IllegalArgumentException("invalid runtime bounds");
            this.intervalMillis = intervalMillis; this.probeTimeoutMillis = probeTimeoutMillis;
            this.alternativeRetryMillis = alternativeRetryMillis; this.failureThreshold = failureThreshold;
            this.maxRecoveryAttempts = maxRecoveryAttempts; this.recoveryDeadlineMillis = recoveryDeadlineMillis;
            this.baseRecoveryMillis = baseRecoveryMillis; this.maxRecoveryMillis = maxRecoveryMillis;
        }
        public static Settings defaults() { return new Settings(1000, 1500, 5000, 3, 6, 30000, 250, 4000); }
    }

    private static final AtomicInteger IDS = new AtomicInteger();
    private final SessionManager.AdapterFactory factory;
    private final MonotonicClock clock;
    private final List<Candidate> candidates;
    private final CommunicationPolicy policy;
    private final Listener listener;
    private final Settings settings;
    private final AdaptiveSelector selector;
    private final RecoveryBudget recovery;
    private final ThreadPoolExecutor control;
    private final ScheduledThreadPoolExecutor timers;
    private final Semaphore admissions = new Semaphore(128);
    private final AtomicBoolean closing = new AtomicBoolean(), tickQueued = new AtomicBoolean();
    private final String probePrefix = "__RUNTIME_PROBE_" + UUID.randomUUID() + ":";
    private final int maxPayload;
    private volatile boolean overloaded;
    private volatile Status status = new Status(State.STOPPED, null, "not started", null, null, 0, 0);
    private ScheduledFuture<?> heartbeat;
    private Route active, alternative;
    private boolean started, transitioning, networkAvailable = true, secureFloor, budgetActive;
    private CommunicationConfiguration.Delivery deliveryFloor;
    private int candidateCursor;
    private long recoveryDue, recoveryDelayMillis, alternateDue, stableSince, handovers, probeSequence;
    private String lastError;
    private final Map<String, Long> retryAfter = new HashMap<>();

    private final class Route {
        Candidate candidate;
        SessionManager manager;
        ProtocolAdapter adapter, pendingAdapter;
        QualityEstimator quality = newEstimator();
        boolean ready;
        String probe;
        long probeAt;
        final long preparedAt = clock.nanoTime();
        int misses;
        Route(Candidate candidate) { this.candidate = candidate; }
    }

    public AdaptiveRuntime(SessionManager.AdapterFactory factory, MonotonicClock clock,
                           List<Candidate> candidates, CommunicationPolicy policy, Listener listener) {
        this(factory, clock, candidates, policy, listener, Settings.defaults(), new AdaptiveSelector(clock), new Random());
    }
    public AdaptiveRuntime(SessionManager.AdapterFactory factory, MonotonicClock clock,
                           List<Candidate> candidates, CommunicationPolicy policy, Listener listener,
                           Settings settings, AdaptiveSelector selector, Random random) {
        if (factory == null || clock == null || candidates == null || policy == null || listener == null
                || settings == null || selector == null || random == null || candidates.isEmpty() || candidates.size() > 4)
            throw new IllegalArgumentException("runtime dependencies and 1..4 candidates required");
        Set<String> ids = new HashSet<>(); int bound = Integer.MAX_VALUE;
        for (Candidate c : candidates) {
            if (c == null || !ids.add(c.id)) throw new IllegalArgumentException("unique candidates required");
            bound = Math.min(bound, c.configuration.getMaxMessageBytes() - 160);
        }
        if (bound < 64) throw new IllegalArgumentException("candidate frame too small for runtime probes");
        this.factory = factory; this.clock = clock; this.candidates = Collections.unmodifiableList(new ArrayList<>(candidates));
        this.policy = policy; this.listener = listener; this.settings = settings; this.selector = selector; this.maxPayload = bound;
        this.deliveryFloor = policy.getMinimumDelivery(); this.secureFloor = policy.requiresAuthenticatedEncryption();
        recovery = new RecoveryBudget(settings.maxRecoveryAttempts, settings.recoveryDeadlineMillis,
                settings.baseRecoveryMillis, settings.maxRecoveryMillis, random);
        String name = "adaptive-runtime-" + IDS.incrementAndGet();
        control = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(132), daemon(name));
        timers = new ScheduledThreadPoolExecutor(1, daemon(name + "-timer"));
        timers.setRemoveOnCancelPolicy(true);
    }
    private static ThreadFactory daemon(String name) { return task -> { Thread t = new Thread(task, name); t.setDaemon(true); return t; }; }
    private QualityEstimator newEstimator() { return new QualityEstimator(clock, 8, 30_000_000_000L, .5); }
    public Status status() { return status; }

    public void start() { submit(() -> {
        if (started || closing.get()) return;
        started = true; recovery.reset(clock.nanoTime()); budgetActive = true;
        recoveryDue = clock.nanoTime(); alternateDue = recoveryDue;
        publish(State.STARTING, "starting configured candidates");
        heartbeat = timers.scheduleWithFixedDelay(this::queueTick, 0, settings.intervalMillis, TimeUnit.MILLISECONDS);
    }); }
    private boolean submit(Runnable task) {
        if (closing.get() || !admissions.tryAcquire()) return false;
        try { control.execute(() -> { try { task.run(); } catch (RuntimeException failure) {
            if (!closing.get()) fail(error(CommunicationError.Code.IO, "runtime operation failed", failure));
        } finally { admissions.release(); } }); return true; }
        catch (RejectedExecutionException rejected) { admissions.release(); return false; }
    }
    private void event(Runnable event) {
        if (!submit(() -> { if (!closing.get()) event.run(); }) && !closing.get()) overloaded = true;
    }
    private void queueTick() {
        if (closing.get() || !tickQueued.compareAndSet(false, true)) return;
        if (!submit(() -> { tickQueued.set(false); if (!closing.get()) tick(); })) tickQueued.set(false);
    }
    public void networkChanged(boolean available) { event(() -> {
        if (!started || status.state == State.FAILED) return;
        networkAvailable = available;
        if (!available) { recover("network unavailable"); return; }
        if (active != null) { active.quality = newEstimator(); active.probe = null; }
        discardAlternative(); alternateDue = clock.nanoTime();
        tick();
    }); }
    public void send(byte[] payload, SessionManager.Completion completion) {
        Objects.requireNonNull(completion, "completion");
        if (payload == null || payload.length > maxPayload) { complete(completion, error(CommunicationError.Code.RESOURCE_LIMIT, "payload exceeds runtime candidate bound", null)); return; }
        byte[] copy = payload.clone();
        if (!submit(() -> {
            if (closing.get() || active == null || !active.ready) {
                complete(completion, error(CommunicationError.Code.CLOSED, "no active runtime route", null)); return;
            }
            // During a handover the session still sends on the validated source. If the target
            // commits before that write finishes, it completes as CANCELLED and is not replayed.
            active.manager.send(copy, completion);
        })) complete(completion, error(closing.get() ? CommunicationError.Code.CLOSED : CommunicationError.Code.RESOURCE_LIMIT, "runtime unavailable or queue full", null));
    }
    private static void complete(SessionManager.Completion c, CommunicationError error) { try { c.onComplete(error); } catch (RuntimeException ignored) { } }

    private void tick() {
        if (!started || status.state == State.FAILED || closing.get()) return;
        if (overloaded) { fail(error(CommunicationError.Code.RESOURCE_LIMIT, "runtime callback queue overflow", null)); return; }
        long now = clock.nanoTime();
        if (budgetActive && (active == null || !active.ready) && recovery.expired(now)) { fail(error(CommunicationError.Code.TIMEOUT, "recovery deadline exhausted", null)); return; }
        if (active == null) {
            if (networkAvailable && due(now, recoveryDue)) connectNext();
            return;
        }
        if (!active.ready) return;
        if (budgetActive && now - stableSince >= 10_000_000_000L && active.misses == 0) budgetActive = false;
        probe(active, now);
        if (active == null || transitioning) return;
        if (alternative != null && alternative.ready) probe(alternative, now);
        if (active == null || transitioning) return;
        evaluate();
        // A healthy but unpreferred standby must not starve the third/fourth candidate.
        long residencyMillis = Math.max(settings.alternativeRetryMillis,
                settings.intervalMillis * 8 + settings.probeTimeoutMillis);
        if (!transitioning && candidates.size() > 2 && alternative != null && alternative.ready
                && now - alternative.preparedAt >= TimeUnit.MILLISECONDS.toNanos(residencyMillis))
            discardAlternative();
        if (alternative == null && !transitioning && policy.allowsSessionMigration() && due(now, alternateDue)) prepareAlternative(now);
    }
    private static boolean due(long now, long at) { return now - at >= 0; }
    private boolean allowed(Candidate c) {
        CommunicationConfiguration cfg = c.configuration;
        if ((secureFloor || policy.requiresAuthenticatedEncryption()) && cfg.getSecurityMode() != CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) return false;
        if (cfg.getSecurityMode() == CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST && !policy.allowsInsecureLanOrTest()) return false;
        return cfg.getDelivery().ordinal() >= deliveryFloor.ordinal();
    }
    private void connectNext() {
        Candidate next = null;
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(Math.floorMod(candidateCursor++, candidates.size()));
            if (allowed(c)) { next = c; break; }
        }
        if (next == null) { fail(error(CommunicationError.Code.INELIGIBLE, "no policy-compatible recovery candidate", null)); return; }
        long delay = recovery.nextDelayMillis(clock.nanoTime());
        if (delay < 0) { fail(error(CommunicationError.Code.TIMEOUT, "recovery retry budget exhausted", null)); return; }
        recoveryDelayMillis = delay;
        Route route = new Route(next); active = route;
        publish(State.CONNECTING, "validating " + next.id + " (new logical session; no replay)");
        establish(route, false);
    }
    private void establish(Route route, boolean standby) {
        route.manager = new SessionManager(config -> {
            ProtocolAdapter adapter = factory.create(config); route.pendingAdapter = adapter; return adapter;
        }, clock, timers, Runnable::run, new SessionManager.Listener() {
            public void onStateChanged(SessionManager.State state) { event(() -> {
                if (state != SessionManager.State.FAILED) return;
                if (route == active) recover("active session failed");
                else if (route == alternative) discardAlternative();
            }); }
            public void onMessage(MessageEnvelope message) { event(() -> received(route, message)); }
            public void onError(CommunicationError error, SessionManager.Stage stage) { event(() -> {
                if (route == active || route == alternative) report(error);
            }); }
        }, 256);
        route.manager.start(route.candidate.endpoint, route.candidate.configuration, effectivePolicy(), failure -> event(() -> {
            if (route != active && route != alternative) return;
            if (failure != null) {
                report(failure);
                if (route == active) recover("connection/peer validation failed"); else discardAlternative();
                return;
            }
            route.adapter = route.pendingAdapter; route.ready = true;
            if (!standby) {
                advanceFloors(route);
                stableSince = clock.nanoTime(); selector.recordSwitch(route.candidate.id);
                // Deadline bounds the outage, not the following healthy session. Retry count
                // is retained until ten stable seconds to bound rapid connect/fail cycles.
                publish(State.ACTIVE, "validated; measuring active route");
            }
            probe(route, clock.nanoTime());
        }));
    }
    private CommunicationPolicy effectivePolicy() {
        return new CommunicationPolicy(secureFloor, !secureFloor && policy.allowsInsecureLanOrTest(), policy.allowsSessionMigration(), deliveryFloor);
    }
    private void prepareAlternative(long now) {
        alternateDue = now + TimeUnit.MILLISECONDS.toNanos(settings.alternativeRetryMillis);
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(Math.floorMod(candidateCursor++, candidates.size()));
            Long after = retryAfter.get(c.id);
            if (c.id.equals(active.candidate.id) || !allowed(c) || (after != null && !due(now, after))) continue;
            alternative = new Route(c);
            establish(alternative, true);
            break;
        }
    }
    private void probe(Route route, long now) {
        if (route != active && route != alternative) return;
        if (route.probe != null) {
            if (now - route.probeAt < TimeUnit.MILLISECONDS.toNanos(settings.probeTimeoutMillis)) return;
            route.quality.timeout(route.probe); route.probe = null; route.misses++;
            if (route.misses >= settings.failureThreshold) {
                if (route == active) recover("active probe timeout threshold"); else discardAlternative();
                return;
            }
        }
        if (route.manager.state() != SessionManager.State.ACTIVE) return;
        String nonce = probePrefix + (++probeSequence);
        route.probe = nonce; route.probeAt = now; route.quality.beginProbe(nonce);
        route.manager.send(nonce.getBytes(StandardCharsets.UTF_8), failure -> event(() -> {
            if (failure == null || (route != active && route != alternative) || !nonce.equals(route.probe)) return;
            route.quality.timeout(nonce); route.probe = null; route.misses++;
            report(failure);
            if (route.misses >= settings.failureThreshold) {
                if (route == active) recover("probe send failed"); else discardAlternative();
            }
        }));
    }
    private void received(Route route, MessageEnvelope message) {
        if ((route != active && route != alternative) || !route.ready) return;
        byte[] payload = message.getPayload();
        String value = new String(payload, StandardCharsets.UTF_8);
        if (value.startsWith(probePrefix)) {
            if (value.equals(route.probe) && route.quality.echo(value)) {
                route.probe = null; route.misses = 0;
            }
            return;
        }
        if (route != active) return;
        // SessionManager already rejected controls, stale routes and duplicates.
        if (payload.length > 0) route.quality.deliveredBytes(payload.length);
        try { listener.onMessage(message); } catch (RuntimeException ignored) { }
    }
    private AdaptiveSelector.Candidate measured(Route r) {
        return new AdaptiveSelector.Candidate(r.candidate.id, r.candidate.configuration, r.adapter.capabilities(),
                r.ready && r.manager.state() == SessionManager.State.ACTIVE, networkAvailable, r.quality.probeEstimate().getSnapshot());
    }
    private void evaluate() {
        if (active == null || !active.ready || transitioning) return;
        List<AdaptiveSelector.Candidate> measured = new ArrayList<>(); measured.add(measured(active));
        if (alternative != null && alternative.ready) measured.add(measured(alternative));
        AdaptiveSelector.Result choice = selector.select(measured, effectivePolicy(), maxPayload + 160, active.candidate.id, false);
        String selected = choice.getSelectedId();
        if (alternative != null && alternative.ready && alternative.candidate.id.equals(selected)) {
            handover(alternative.candidate); return;
        }
        publish(active.misses > 0 || selected == null ? State.DEGRADED : State.ACTIVE, choice.getReason());
    }
    private void handover(Candidate target) {
        final Route source = active;
        // Measurement session is not silently promoted: revalidate target against the
        // active session's peer ID + nonce + RESUME acknowledgement in SessionManager.
        discardAlternative(); transitioning = true;
        publish(State.SWITCHING, "measured preference: validating " + target.id);
        source.manager.handover(target.endpoint, target.configuration, failure -> event(() -> {
            if (active != source) return;
            transitioning = false;
            if (failure != null) {
                report(failure); retryAfter.put(target.id, clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.alternativeRetryMillis));
                if (source.manager.state() == SessionManager.State.ACTIVE) publish(State.ACTIVE, "handover rejected; source retained");
                else recover("handover and source failed");
                return;
            }
            source.adapter = source.pendingAdapter; source.candidate = target;
            source.quality = newEstimator(); source.probe = null; source.misses = 0;
            advanceFloors(source);
            selector.recordSwitch(target.id); handovers++;
            publish(State.ACTIVE, "handover validated; no ambiguous messages replayed");
        }));
    }
    private void recover(String reason) {
        if (status.state == State.FAILED || closing.get()) return;
        if (!budgetActive) { recovery.reset(clock.nanoTime()); budgetActive = true; }
        discardAlternative();
        if (active != null) { Route old = active; active = null; old.manager.close(); }
        transitioning = false;
        recoveryDue = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(recoveryDelayMillis);
        publish(State.RECOVERING, reason + "; bounded reconnect, no replay");
    }
    private void advanceFloors(Route route) {
        secureFloor |= route.adapter.capabilities().hasAuthenticatedEncryption();
        if (route.candidate.configuration.getDelivery().ordinal() > deliveryFloor.ordinal())
            deliveryFloor = route.candidate.configuration.getDelivery();
    }
    private void discardAlternative() {
        if (alternative != null) {
            Route old = alternative; alternative = null;
            retryAfter.put(old.candidate.id, clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.alternativeRetryMillis));
            old.manager.close();
        }
    }
    private void fail(CommunicationError error) {
        report(error); discardAlternative();
        if (active != null) { Route old = active; active = null; old.manager.close(); }
        transitioning = false; publish(State.FAILED, error.getMessage());
        if (heartbeat != null) heartbeat.cancel(false);
    }
    private void report(CommunicationError error) {
        lastError = error.getCode() + ": " + error.getMessage();
        try { listener.onError(error); } catch (RuntimeException ignored) { }
    }
    private void publish(State state, String reason) {
        status = new Status(state, active == null ? null : active.candidate.id, reason, lastError,
                active == null ? null : active.quality.estimate().getSnapshot(), recovery.attempts(), handovers);
        try { listener.onStatus(status); } catch (RuntimeException ignored) { }
    }
    private static CommunicationError error(CommunicationError.Code code, String message, Throwable cause) { return new CommunicationError(code, message, cause); }

    /** Idempotent asynchronous close; queued sends settle before owned executors terminate. */
    @Override public void close() {
        if (!closing.compareAndSet(false, true)) return;
        // Ordinary work has at most 128 admissions; the queue reserves room for this terminal command.
        control.execute(() -> {
            publish(State.STOPPING, "stopping");
            if (heartbeat != null) heartbeat.cancel(false);
            discardAlternative();
            if (active != null) { Route old = active; active = null; old.manager.close(); }
            timers.shutdownNow(); publish(State.STOPPED, "closed; create a new runtime to restart");
            control.shutdown();
        });
    }
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        long start = System.nanoTime(), budget = unit.toNanos(timeout);
        if (!control.awaitTermination(timeout, unit)) return false;
        return timers.awaitTermination(Math.max(0, budget - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
    }
}

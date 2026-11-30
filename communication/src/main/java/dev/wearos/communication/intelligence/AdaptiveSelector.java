package dev.wearos.communication.intelligence;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.NetworkQualitySnapshot;
import dev.wearos.communication.ProtocolCapabilities;
import dev.wearos.communication.SelectionDecision;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Recommends among already prepared routes; never commits a session handover. */
public final class AdaptiveSelector {
    private final MonotonicClock clock;
    private final Weights weights;
    private final Scales scales;
    private final long maxAgeNanos, minDwellNanos, cooldownNanos;
    private final double minConfidence, hysteresis, switchCost;
    private long lastSwitchNanos;
    private boolean hasSwitch;
    private String lastCommittedId;

    public AdaptiveSelector(MonotonicClock clock) {
        this(clock, new Weights(3, 2, 4, 1), new Scales(100, 30, .1, 100_000),
                30_000_000_000L, .1, .08, 10_000_000_000L, 5_000_000_000L, .03);
    }

    public AdaptiveSelector(MonotonicClock clock, Weights weights, Scales scales, long maxAgeNanos,
                            double minConfidence, double hysteresis, long minDwellNanos,
                            long cooldownNanos, double switchCost) {
        if (clock == null || weights == null || scales == null) throw new NullPointerException("selector dependency");
        if (maxAgeNanos <= 0 || minDwellNanos < 0 || cooldownNanos < 0 || !unit(minConfidence)
                || !unit(hysteresis) || !unit(switchCost)) throw new IllegalArgumentException("invalid selector controls");
        this.clock = clock; this.weights = weights; this.scales = scales; this.maxAgeNanos = maxAgeNanos;
        this.minConfidence = minConfidence; this.hysteresis = hysteresis;
        this.minDwellNanos = minDwellNanos; this.cooldownNanos = cooldownNanos; this.switchCost = switchCost;
    }

    /** activeFault bypasses preference timing only; eligibility remains mandatory. */
    public synchronized Result select(List<Candidate> candidates, CommunicationPolicy policy, int encodedMessageBytes,
                                      String activeId, boolean activeFault) {
        if (candidates == null || policy == null) throw new NullPointerException("selection input");
        if (encodedMessageBytes < 0) throw new IllegalArgumentException("negative encoded message size");
        long now = clock.nanoTime();
        ArrayList<SelectionDecision> decisions = new ArrayList<>();
        ArrayList<SelectionDecision> eligible = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Candidate active = null;
        for (Candidate c : candidates) {
            if (c == null) throw new NullPointerException("candidate");
            if (!ids.add(c.id)) throw new IllegalArgumentException("duplicate candidate id: " + c.id);
            if (c.id.equals(activeId)) active = c;
        }
        for (Candidate c : candidates) {
            String rejection = reject(c, active, activeId, policy, encodedMessageBytes, now);
            SelectionDecision d = rejection == null
                    ? new SelectionDecision(true, c.id, "eligible", score(c.quality))
                    : new SelectionDecision(false, c.id, rejection, Double.NaN);
            decisions.add(d);
            if (d.isEligible() && !(activeFault && c.id.equals(activeId))) eligible.add(d);
        }
        if (eligible.isEmpty()) return new Result(null, "unknown: no eligible prepared route", decisions);
        Collections.sort(eligible, (a, b) -> {
            int byScore = Double.compare(b.getScore(), a.getScore());
            return byScore != 0 ? byScore : a.getConfigurationId().compareTo(b.getConfigurationId());
        });
        SelectionDecision best = eligible.get(0);
        SelectionDecision current = null;
        for (SelectionDecision d : eligible) if (d.getConfigurationId().equals(activeId)) current = d;
        if (current == null || best == current) return new Result(best.getConfigurationId(),
                activeFault ? "fault recovery: eligible fallback" : "best eligible route", decisions);
        if (!activeFault) {
            if (hasSwitch && lastCommittedId != null && lastCommittedId.equals(activeId)) {
                long elapsed = now - lastSwitchNanos;
                if (elapsed < 0 || elapsed < minDwellNanos || elapsed < cooldownNanos)
                    return new Result(activeId, "minimum dwell or cooldown", decisions);
            }
            if (best.getScore() < current.getScore() + hysteresis + switchCost)
                return new Result(activeId, "hysteresis and switch cost", decisions);
        }
        return new Result(best.getConfigurationId(), activeFault ? "fault recovery: eligible fallback" : "quality preference", decisions);
    }

    /** Record only a completed selection/handover, after the session manager has acknowledged it. */
    public synchronized void recordSwitch(String id) {
        if (id == null || id.trim().isEmpty()) throw new IllegalArgumentException("committed id required");
        lastCommittedId = id; lastSwitchNanos = clock.nanoTime(); hasSwitch = true;
    }

    private String reject(Candidate c, Candidate active, String activeId, CommunicationPolicy policy, int bytes, long now) {
        if (!c.networkAvailable) return "network unavailable";
        if (!c.peerValidated) return "peer not validated";
        if (policy.requiresAuthenticatedEncryption() && !c.capabilities.hasAuthenticatedEncryption()) return "authenticated encryption unavailable";
        if (c.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST
                && !policy.allowsInsecureLanOrTest()) return "insecure mode not permitted";
        if (c.configuration.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                && !c.capabilities.hasAuthenticatedEncryption()) return "requested security unproven";
        if (policy.getMinimumDelivery() == CommunicationConfiguration.Delivery.RELIABLE && !c.capabilities.isReliable()) return "reliability unavailable";
        if (policy.getMinimumDelivery() == CommunicationConfiguration.Delivery.ORDERED && !c.capabilities.isOrdered()) return "ordering unavailable";
        if (c.configuration.getDelivery() == CommunicationConfiguration.Delivery.RELIABLE && !c.capabilities.isReliable()) return "configured reliability unproven";
        if (c.configuration.getDelivery() == CommunicationConfiguration.Delivery.ORDERED && !c.capabilities.isOrdered()) return "configured ordering unproven";
        if (bytes > c.configuration.getMaxMessageBytes() || bytes > c.capabilities.getMaxMessageBytes()
                || bytes > c.configuration.getMaxQueuedBytes()) return "payload or queue byte bound exceeded";
        if (c.configuration.getMaxQueuedMessages() < 1 || c.configuration.getMaxQueuedBytes() < 1) return "resource bounds unavailable";
        if (activeId != null && !activeId.equals(c.id)) {
            if (active != null && active.capabilities.hasAuthenticatedEncryption()
                    && !c.capabilities.hasAuthenticatedEncryption())
                return "authenticated session cannot silently downgrade";
            if (!policy.allowsSessionMigration()) return "session migration forbidden";
            if (active == null || !active.configuration.isSessionMigratable() || !active.capabilities.supportsSessionMigration()
                    || !c.configuration.isSessionMigratable() || !c.capabilities.supportsSessionMigration()) return "session migration unsupported";
        }
        if (c.quality == null) return "missing quality";
        long age = now - c.quality.getObservedAtNanos();
        if (age < 0 || age > maxAgeNanos) return "stale or future quality";
        if (c.quality.getConfidence() < minConfidence) return "low confidence";
        if (Double.isNaN(c.quality.getRttMillis()) && Double.isNaN(c.quality.getJitterMillis())
                && Double.isNaN(c.quality.getLossFraction()) && Double.isNaN(c.quality.getGoodputBytesPerSecond()))
            return "missing measurements";
        return null;
    }

    private double score(NetworkQualitySnapshot q) {
        double utility = weights.rtt * inverse(q.getRttMillis(), scales.rtt)
                + weights.jitter * inverse(q.getJitterMillis(), scales.jitter)
                + weights.loss * (Double.isNaN(q.getLossFraction()) ? 0 : Math.max(0, 1 - q.getLossFraction() / scales.loss))
                + weights.goodput * (Double.isNaN(q.getGoodputBytesPerSecond()) ? 0
                : q.getGoodputBytesPerSecond() / (q.getGoodputBytesPerSecond() + scales.goodput));
        return q.getConfidence() * utility;
    }
    private static double inverse(double value, double scale) { return Double.isNaN(value) ? 0 : scale / (scale + value); }
    private static boolean unit(double v) { return Double.isFinite(v) && v >= 0 && v <= 1; }

    public static final class Candidate {
        private final String id;
        private final CommunicationConfiguration configuration;
        private final ProtocolCapabilities capabilities;
        private final boolean peerValidated, networkAvailable;
        private final NetworkQualitySnapshot quality;
        public Candidate(String id, CommunicationConfiguration configuration, ProtocolCapabilities capabilities,
                         boolean peerValidated, boolean networkAvailable, NetworkQualitySnapshot quality) {
            if (id == null || id.trim().isEmpty() || configuration == null || capabilities == null)
                throw new IllegalArgumentException("candidate id, configuration and capabilities required");
            this.id = id; this.configuration = configuration; this.capabilities = capabilities;
            this.peerValidated = peerValidated; this.networkAvailable = networkAvailable; this.quality = quality;
        }
        public String getId() { return id; }
    }
    public static final class Weights {
        final double rtt, jitter, loss, goodput;
        public Weights(double rtt, double jitter, double loss, double goodput) {
            if (!nonnegative(rtt) || !nonnegative(jitter) || !nonnegative(loss) || !nonnegative(goodput)
                    || rtt + jitter + loss + goodput <= 0 || !Double.isFinite(rtt + jitter + loss + goodput))
                throw new IllegalArgumentException("weights must be finite, nonnegative and nonzero");
            double total = rtt + jitter + loss + goodput;
            this.rtt = rtt / total; this.jitter = jitter / total; this.loss = loss / total; this.goodput = goodput / total;
        }
    }
    public static final class Scales {
        final double rtt, jitter, loss, goodput;
        public Scales(double rttMillis, double jitterMillis, double lossFraction, double goodputBytesPerSecond) {
            if (!positive(rttMillis) || !positive(jitterMillis) || !positive(lossFraction) || !positive(goodputBytesPerSecond))
                throw new IllegalArgumentException("scales must be finite and positive");
            this.rtt = rttMillis; this.jitter = jitterMillis; this.loss = lossFraction; this.goodput = goodputBytesPerSecond;
        }
    }
    private static boolean positive(double n) { return Double.isFinite(n) && n > 0; }
    private static boolean nonnegative(double n) { return Double.isFinite(n) && n >= 0; }
    public static final class Result {
        private final String selectedId, reason;
        private final List<SelectionDecision> decisions;
        private Result(String selectedId, String reason, List<SelectionDecision> decisions) {
            this.selectedId = selectedId; this.reason = reason;
            this.decisions = Collections.unmodifiableList(new ArrayList<>(decisions));
        }
        /** Null means no safe selection is known. */
        public String getSelectedId() { return selectedId; }
        public String getReason() { return reason; }
        public List<SelectionDecision> getDecisions() { return decisions; }
    }
}

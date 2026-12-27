package dev.wearos.communication.intelligence;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationPolicy;
import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.NetworkQualitySnapshot;
import dev.wearos.communication.ProtocolCapabilities;
import dev.wearos.communication.SelectionDecision;
import java.util.Arrays;
import java.util.Collections;

/** Dependency-free deterministic checks: run with java -ea. */
public final class IntelligenceChecks {
    private static final long SECOND = 1_000_000_000L;
    private static final class Clock implements MonotonicClock {
        long now;
        @Override public long nanoTime() { return now; }
        void advance(long nanos) { now += nanos; }
    }
    private static void near(double actual, double expected) {
        if (!Double.isFinite(actual) || Math.abs(actual - expected) > 1e-8)
            throw new AssertionError(actual + " != " + expected);
    }
    private static void yes(boolean value) { if (!value) throw new AssertionError(); }
    private static void no(boolean value) { yes(!value); }
    private static void eq(Object a, Object b) { if (a == null ? b != null : !a.equals(b)) throw new AssertionError(a + " != " + b); }
    private static void nan(double d) { yes(Double.isNaN(d)); }
    private static CommunicationConfiguration config(boolean secure, CommunicationConfiguration.Delivery delivery) {
        return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                secure ? CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED
                        : CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                delivery, 1024, 8, 4096);
    }
    private static ProtocolCapabilities caps(boolean secure, boolean reliable, boolean migratable) {
        return new ProtocolCapabilities(secure, reliable, false, migratable, 1024);
    }
    private static AdaptiveSelector.Candidate candidate(String id, boolean secure, boolean reliable, boolean migrate,
                                                         boolean peer, boolean network, NetworkQualitySnapshot quality) {
        return new AdaptiveSelector.Candidate(id, config(secure, reliable ? CommunicationConfiguration.Delivery.RELIABLE
                : CommunicationConfiguration.Delivery.BEST_EFFORT), caps(secure, reliable, migrate), peer, network, quality);
    }
    private static NetworkQualitySnapshot q(Clock clock, double rtt, double jitter, double loss, double goodput, double confidence) {
        return new NetworkQualitySnapshot(clock.now, rtt, jitter, loss, goodput, confidence);
    }
    private static CommunicationPolicy migrateSecure() {
        return new CommunicationPolicy(true, false, true, CommunicationConfiguration.Delivery.RELIABLE);
    }
    private static SelectionDecision decision(AdaptiveSelector.Result result, String id) {
        for (SelectionDecision d : result.getDecisions()) if (d.getConfigurationId().equals(id)) return d;
        throw new AssertionError("missing " + id);
    }
    private static void estimatorChecks() {
        Clock clock = new Clock();
        QualityEstimator e = new QualityEstimator(clock, 4, 10 * SECOND, .5);
        nan(e.estimate().getSnapshot().getRttMillis());
        near(e.estimate().getSnapshot().getConfidence(), 0);
        e.beginProbe("a"); clock.advance(10_000_000); yes(e.echo("a")); no(e.echo("a"));
        e.beginProbe("b"); clock.advance(30_000_000); yes(e.echo("b"));
        e.beginProbe("c"); clock.advance(50_000_000); yes(e.echo("c"));
        e.beginProbe("d"); clock.advance(SECOND); yes(e.timeout("d")); no(e.echo("d"));
        QualityEstimator.Estimate estimate = e.estimate();
        near(estimate.getSnapshot().getRttMillis(), 35);
        near(estimate.getSnapshot().getJitterMillis(), 20);
        near(estimate.getSnapshot().getLossFraction(), .25);
        near(estimate.getRttP50Millis(), 30); near(estimate.getRttP95Millis(), 50); near(estimate.getRttP99Millis(), 50);
        e.deliveredBytes(100); clock.advance(SECOND); e.deliveredBytes(100);
        near(e.estimate().getSnapshot().getGoodputBytesPerSecond(), 100);
        nan(e.probeEstimate().getSnapshot().getGoodputBytesPerSecond());
        clock.advance(11 * SECOND);
        QualityEstimator.Estimate stale = e.estimate();
        nan(stale.getSnapshot().getRttMillis()); nan(stale.getSnapshot().getLossFraction());
        nan(stale.getSnapshot().getGoodputBytesPerSecond()); near(stale.getSnapshot().getConfidence(), 0);
        e.beginProbe("unanswered"); yes(e.estimate().getPendingProbes() == 1);
        yes(e.timeout("unanswered"));
        Clock wrap = new Clock(); wrap.now = Long.MAX_VALUE - SECOND;
        QualityEstimator wrapped = new QualityEstimator(wrap, 2, 3 * SECOND, .5);
        wrapped.beginProbe("wrap"); wrap.advance(2 * SECOND); yes(wrapped.echo("wrap"));
        near(wrapped.estimate().getSnapshot().getRttMillis(), 2000);
    }
    private static void selectorChecks() {
        Clock clock = new Clock();
        AdaptiveSelector selector = new AdaptiveSelector(clock, new AdaptiveSelector.Weights(1, 1, 2, 1),
                new AdaptiveSelector.Scales(100, 20, .1, 1000), 5 * SECOND, .2, .05, 4 * SECOND, 2 * SECOND, .02);
        AdaptiveSelector.Candidate stable = candidate("stable", true, true, true, true, true, q(clock, 40, 4, 0, 1000, .9));
        AdaptiveSelector.Candidate slow = candidate("slow", true, true, true, true, true, q(clock, 300, 40, .2, 100, .9));
        eq(selector.select(Arrays.asList(slow, stable), migrateSecure(), 100, null, false).getSelectedId(), "stable");
        selector.recordSwitch("stable");
        AdaptiveSelector.Candidate improved = candidate("improved", true, true, true, true, true, q(clock, 5, 1, 0, 5000, .9));
        eq(selector.select(Arrays.asList(stable, improved), migrateSecure(), 100, "stable", false).getSelectedId(), "stable");
        clock.advance(5 * SECOND);
        stable = candidate("stable", true, true, true, true, true, q(clock, 400, 60, .4, 100, .9));
        improved = candidate("improved", true, true, true, true, true, q(clock, 5, 1, 0, 5000, .9));
        eq(selector.select(Arrays.asList(stable, improved), migrateSecure(), 100, "stable", false).getSelectedId(), "improved");
        selector.recordSwitch("improved");
        eq(selector.select(Arrays.asList(stable, improved), migrateSecure(), 100, "improved", false).getSelectedId(), "improved");
        AdaptiveSelector.Candidate insecure = candidate("insecure", false, true, true, true, true, q(clock, 1, 0, 0, 99999, 1));
        AdaptiveSelector.Result security = selector.select(Arrays.asList(insecure, improved), migrateSecure(), 100, "improved", false);
        no(decision(security, "insecure").isEligible()); eq(security.getSelectedId(), "improved");
        AdaptiveSelector.Candidate noPeer = candidate("noPeer", true, true, true, false, true, q(clock, 1, 0, 0, 99999, 1));
        AdaptiveSelector.Candidate noNetwork = candidate("noNetwork", true, true, true, true, false, q(clock, 1, 0, 0, 99999, 1));
        AdaptiveSelector.Candidate unreliable = candidate("unreliable", true, false, true, true, true, q(clock, 1, 0, 0, 99999, 1));
        AdaptiveSelector.Result fault = selector.select(Arrays.asList(insecure, noPeer, noNetwork, unreliable, stable, improved), migrateSecure(), 100, "improved", true);
        eq(fault.getSelectedId(), "stable");
        no(decision(fault, "unreliable").isEligible());
        eq(selector.select(Collections.singletonList(insecure), migrateSecure(), 100, "improved", true).getSelectedId(), null);
        AdaptiveSelector.Candidate missing = candidate("missing", true, true, true, true, true, q(clock, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 1));
        AdaptiveSelector.Candidate low = candidate("low", true, true, true, true, true, q(clock, 1, 0, 0, 1000, .1));
        no(decision(selector.select(Arrays.asList(missing, low), migrateSecure(), 100, null, false), "missing").isEligible());
        no(decision(selector.select(Arrays.asList(missing, low), migrateSecure(), 100, null, false), "low").isEligible());
        no(decision(selector.select(Collections.singletonList(improved), migrateSecure(), 2000, null, false), "improved").isEligible());
        no(decision(selector.select(Collections.singletonList(improved), migrateSecure(), 1100, null, false), "improved").isEligible());
        clock.advance(6 * SECOND);
        no(decision(selector.select(Collections.singletonList(improved), migrateSecure(), 100, null, false), "improved").isEligible());
        Clock tieClock = new Clock();
        AdaptiveSelector tie = new AdaptiveSelector(tieClock);
        NetworkQualitySnapshot equal = q(tieClock, 20, 2, 0, 1000, 1);
        eq(tie.select(Arrays.asList(candidate("z", true, true, true, true, true, equal),
                candidate("a", true, true, true, true, true, equal)), migrateSecure(), 100, null, false).getSelectedId(), "a");
        CommunicationPolicy noMigration = new CommunicationPolicy(true, false, false, CommunicationConfiguration.Delivery.RELIABLE);
        eq(tie.select(Collections.singletonList(candidate("a", true, true, true, true, true, equal)), noMigration, 100, null, false).getSelectedId(), "a");
        no(decision(tie.select(Arrays.asList(candidate("a", true, true, true, true, true, equal),
                candidate("z", true, true, true, true, true, equal)), noMigration, 100, "a", true), "z").isEligible());
        CommunicationPolicy permissiveLab = new CommunicationPolicy(false, true, true, CommunicationConfiguration.Delivery.BEST_EFFORT);
        AdaptiveSelector.Candidate udp = new AdaptiveSelector.Candidate("udp", config(false, CommunicationConfiguration.Delivery.BEST_EFFORT),
                new ProtocolCapabilities(false, false, false, true, 1024), true, true, equal);
        no(decision(tie.select(Arrays.asList(candidate("a", true, true, true, true, true, equal), udp), permissiveLab,
                100, "a", true), "udp").isEligible());
        AdaptiveSelector sensitive = new AdaptiveSelector(tieClock, new AdaptiveSelector.Weights(0, 0, 1, 0),
                new AdaptiveSelector.Scales(100, 20, .1, 1000), SECOND, 0, 0, 0, 0, 0);
        eq(sensitive.select(Arrays.asList(candidate("lossy", true, true, true, true, true, q(tieClock, 1, 0, .5, 5000, 1)),
                candidate("clean", true, true, true, true, true, q(tieClock, 300, 50, 0, 10, 1))), migrateSecure(), 1, null, false).getSelectedId(), "clean");
    }
    public static void main(String[] args) {
        estimatorChecks(); selectorChecks();
        System.out.println("IntelligenceChecks passed");
    }
}

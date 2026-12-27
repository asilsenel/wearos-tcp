package dev.wearos.communication.intelligence;

import dev.wearos.communication.MonotonicClock;
import dev.wearos.communication.NetworkQualitySnapshot;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Bounded, per-route observations. Invoke from any thread; probe IDs must be unique while pending. */
public final class QualityEstimator {
    private final MonotonicClock clock;
    private final int capacity;
    private final long staleAfterNanos;
    private final double ewmaAlpha;
    private final Map<String, Long> pending = new HashMap<>();
    private final ArrayDeque<Observation> outcomes = new ArrayDeque<>();
    private final ArrayDeque<Delivery> deliveries = new ArrayDeque<>();
    private double ewma = Double.NaN;

    public QualityEstimator(MonotonicClock clock, int capacity, long staleAfterNanos, double ewmaAlpha) {
        if (clock == null) throw new NullPointerException("clock");
        if (capacity < 2 || staleAfterNanos <= 0 || !Double.isFinite(ewmaAlpha) || ewmaAlpha <= 0 || ewmaAlpha > 1)
            throw new IllegalArgumentException("invalid estimator bounds or alpha");
        this.clock = clock; this.capacity = capacity; this.staleAfterNanos = staleAfterNanos; this.ewmaAlpha = ewmaAlpha;
    }

    /** Start an application nonce-bound probe; the caller must correlate the returned echo to this ID. */
    public synchronized void beginProbe(String id) {
        if (id == null || id.trim().isEmpty()) throw new IllegalArgumentException("probe id required");
        if (pending.containsKey(id)) throw new IllegalArgumentException("duplicate probe id");
        if (pending.size() >= capacity) throw new IllegalStateException("too many pending probes");
        pending.put(id, clock.nanoTime());
    }

    /** Returns false for an unknown/late echo; it cannot alter measured quality. */
    public synchronized boolean echo(String id) {
        Long started = pending.remove(id);
        if (started == null) return false;
        long now = clock.nanoTime();
        long elapsed = now - started;
        if (elapsed < 0) throw new IllegalStateException("clock moved backwards or elapsed overflowed");
        double millis = elapsed / 1_000_000.0;
        outcomes.addLast(new Observation(now, millis));
        trim(outcomes);
        ewma = Double.isNaN(ewma) ? millis : ewmaAlpha * millis + (1 - ewmaAlpha) * ewma;
        return true;
    }

    /** Records a real timeout; caller schedules and invokes it at its chosen deadline. */
    public synchronized boolean timeout(String id) {
        if (pending.remove(id) == null) return false;
        outcomes.addLast(new Observation(clock.nanoTime(), Double.NaN));
        trim(outcomes);
        return true;
    }

    /** Count application bytes confirmed delivered, not bytes merely queued or sent. */
    public synchronized void deliveredBytes(int bytes) {
        if (bytes <= 0) throw new IllegalArgumentException("delivered bytes must be positive");
        long now = clock.nanoTime();
        if (!deliveries.isEmpty() && now - deliveries.getLast().at < 0) throw new IllegalStateException("clock moved backwards");
        deliveries.addLast(new Delivery(now, bytes));
        trim(deliveries);
    }

    public synchronized Estimate estimate() { return estimate(true); }

    /** Compare probe-only standbys with an active route on the same observations. */
    public synchronized Estimate probeEstimate() { return estimate(false); }

    private Estimate estimate(boolean includeTraffic) {
        long now = clock.nanoTime();
        prune(now);
        ArrayList<Double> rtts = new ArrayList<>();
        int timedOut = 0; long newest = 0; boolean hasObservation = false;
        double jitterSum = 0, previous = Double.NaN; int jitterPairs = 0;
        for (Observation o : outcomes) {
            newest = o.at; hasObservation = true;
            if (Double.isNaN(o.rtt)) { timedOut++; continue; }
            rtts.add(o.rtt);
            if (!Double.isNaN(previous)) { jitterSum += Math.abs(o.rtt - previous); jitterPairs++; }
            previous = o.rtt;
        }
        double goodput = Double.NaN;
        if (includeTraffic && deliveries.size() >= 2) {
            long span = deliveries.getLast().at - deliveries.getFirst().at;
            if (span > 0) {
                double total = 0;
                boolean first = true;
                for (Delivery d : deliveries) {
                    if (!first) total += d.bytes;
                    first = false;
                }
                goodput = total * 1_000_000_000.0 / span;
            }
        }
        if (includeTraffic && !deliveries.isEmpty() && (!hasObservation || now - deliveries.getLast().at < now - newest)) {
            newest = deliveries.getLast().at; hasObservation = true;
        }
        Collections.sort(rtts);
        double p50 = percentile(rtts, .50), p95 = percentile(rtts, .95), p99 = percentile(rtts, .99);
        double loss = outcomes.isEmpty() ? Double.NaN : (double) timedOut / outcomes.size();
        double jitter = jitterPairs == 0 ? Double.NaN : jitterSum / jitterPairs;
        double freshEwma = rtts.isEmpty() ? Double.NaN : ewma;
        int metricCount = (rtts.isEmpty() ? 0 : 1) + (Double.isNaN(jitter) ? 0 : 1)
                + (Double.isNaN(loss) ? 0 : 1) + (Double.isNaN(goodput) ? 0 : 1);
        if (hasObservation && now - newest < 0) throw new IllegalStateException("clock moved backwards or elapsed overflowed");
        double confidence = !hasObservation ? 0 : Math.min(1.0, outcomes.size() / (double) capacity)
                * metricCount / 4.0 * Math.max(0, 1.0 - (double) (now - newest) / staleAfterNanos);
        // A delivery-only stream may be useful, but has lower coverage confidence.
        if (outcomes.isEmpty() && !Double.isNaN(goodput)) confidence = .25 * Math.max(0, 1.0 - (double) (now - newest) / staleAfterNanos);
        NetworkQualitySnapshot snapshot = new NetworkQualitySnapshot(hasObservation ? newest : now,
                freshEwma, jitter, loss, goodput, confidence);
        return new Estimate(snapshot, p50, p95, p99, outcomes.size(), pending.size());
    }

    private void prune(long now) {
        if (!outcomes.isEmpty() && now - outcomes.getLast().at < 0) throw new IllegalStateException("clock moved backwards or elapsed overflowed");
        if (!deliveries.isEmpty() && now - deliveries.getLast().at < 0) throw new IllegalStateException("clock moved backwards or elapsed overflowed");
        while (!outcomes.isEmpty() && now - outcomes.getFirst().at > staleAfterNanos) outcomes.removeFirst();
        while (!deliveries.isEmpty() && now - deliveries.getFirst().at > staleAfterNanos) deliveries.removeFirst();
        // Rebuild EWMA from fresh successful observations so expired history cannot influence selection.
        ewma = Double.NaN;
        for (Observation o : outcomes) if (!Double.isNaN(o.rtt))
            ewma = Double.isNaN(ewma) ? o.rtt : ewmaAlpha * o.rtt + (1 - ewmaAlpha) * ewma;
    }
    private static double percentile(ArrayList<Double> sorted, double fraction) {
        if (sorted.isEmpty()) return Double.NaN;
        return sorted.get((int) Math.ceil(fraction * sorted.size()) - 1);
    }
    private void trim(ArrayDeque<?> values) { while (values.size() > capacity) values.removeFirst(); }
    private static final class Observation {
        final long at; final double rtt;
        Observation(long at, double rtt) { this.at = at; this.rtt = rtt; }
    }
    private static final class Delivery {
        final long at; final int bytes;
        Delivery(long at, int bytes) { this.at = at; this.bytes = bytes; }
    }
    public static final class Estimate {
        private final NetworkQualitySnapshot snapshot;
        private final double p50, p95, p99;
        private final int completedProbes, pendingProbes;
        private Estimate(NetworkQualitySnapshot snapshot, double p50, double p95, double p99, int completed, int pending) {
            this.snapshot = snapshot; this.p50 = p50; this.p95 = p95; this.p99 = p99;
            this.completedProbes = completed; this.pendingProbes = pending;
        }
        public NetworkQualitySnapshot getSnapshot() { return snapshot; }
        public double getRttP50Millis() { return p50; }
        public double getRttP95Millis() { return p95; }
        public double getRttP99Millis() { return p99; }
        public int getCompletedProbes() { return completedProbes; }
        public int getPendingProbes() { return pendingProbes; }
    }
}

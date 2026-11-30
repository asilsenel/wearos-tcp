package dev.wearos.communication;

/** Bounded, timestamped observations. Unknown metrics are represented by NaN; age uses monotonic time. */
public final class NetworkQualitySnapshot {
    private final long observedAtNanos;
    private final double rttMillis, jitterMillis, lossFraction, goodputBytesPerSecond;
    private final double confidence;
    public NetworkQualitySnapshot(long observedAtNanos, double rttMillis, double jitterMillis,
                                  double lossFraction, double goodputBytesPerSecond, double confidence) {
        checkMetric(rttMillis, "rttMillis"); checkMetric(jitterMillis, "jitterMillis");
        checkMetric(lossFraction, "lossFraction"); checkMetric(goodputBytesPerSecond, "goodputBytesPerSecond");
        if (!Double.isNaN(lossFraction) && lossFraction > 1) throw new IllegalArgumentException("lossFraction must be <= 1");
        if (!Double.isFinite(confidence) || confidence < 0 || confidence > 1) throw new IllegalArgumentException("confidence must be in [0,1]");
        this.observedAtNanos=observedAtNanos; this.rttMillis=rttMillis; this.jitterMillis=jitterMillis;
        this.lossFraction=lossFraction; this.goodputBytesPerSecond=goodputBytesPerSecond; this.confidence=confidence;
    }
    private static void checkMetric(double v, String name) { if (!(Double.isNaN(v) || (Double.isFinite(v) && v >= 0))) throw new IllegalArgumentException(name + " must be nonnegative or NaN"); }
    public long getObservedAtNanos(){return observedAtNanos;} public double getRttMillis(){return rttMillis;}
    public double getJitterMillis(){return jitterMillis;} public double getLossFraction(){return lossFraction;}
    public double getGoodputBytesPerSecond(){return goodputBytesPerSecond;} public double getConfidence(){return confidence;}
}

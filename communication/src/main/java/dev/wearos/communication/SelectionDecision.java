package dev.wearos.communication;

/** Explainable decision. Ineligible candidates must never be ranked as selectable. */
public final class SelectionDecision {
    private final boolean eligible;
    private final String configurationId, reason;
    private final double score;
    public SelectionDecision(boolean eligible, String configurationId, String reason, double score) {
        if (configurationId == null || configurationId.trim().isEmpty()) throw new IllegalArgumentException("configurationId required");
        if (reason == null || reason.trim().isEmpty()) throw new IllegalArgumentException("reason required");
        if (eligible && !Double.isFinite(score)) throw new IllegalArgumentException("eligible decision needs finite score");
        this.eligible=eligible; this.configurationId=configurationId; this.reason=reason; this.score=score;
    }
    public boolean isEligible(){return eligible;} public String getConfigurationId(){return configurationId;}
    public String getReason(){return reason;} public double getScore(){return score;}
}

package dev.wearos.communication;

/** Immutable declarations; these describe guarantees, not measured performance. */
public final class ProtocolCapabilities {
    private final boolean authenticatedEncryption, reliable, ordered, sessionMigration;
    private final int maxMessageBytes;
    public ProtocolCapabilities(boolean authenticatedEncryption, boolean reliable, boolean ordered,
                                boolean sessionMigration, int maxMessageBytes) {
        if (maxMessageBytes < 1) throw new IllegalArgumentException("maxMessageBytes must be positive");
        if (ordered && !reliable) throw new IllegalArgumentException("ordered delivery requires reliability");
        this.authenticatedEncryption = authenticatedEncryption; this.reliable = reliable;
        this.ordered = ordered; this.sessionMigration = sessionMigration; this.maxMessageBytes = maxMessageBytes;
    }
    public boolean hasAuthenticatedEncryption() { return authenticatedEncryption; }
    public boolean isReliable() { return reliable; }
    public boolean isOrdered() { return ordered; }
    public boolean supportsSessionMigration() { return sessionMigration; }
    public int getMaxMessageBytes() { return maxMessageBytes; }
}

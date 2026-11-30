package dev.wearos.communication;

/** Hard eligibility requirements plus explicit insecure-mode opt-in. */
public final class CommunicationPolicy {
    private final boolean requireAuthenticatedEncryption, allowInsecureLanOrTest, allowSessionMigration;
    private final CommunicationConfiguration.Delivery minimumDelivery;
    public CommunicationPolicy(boolean requireAuthenticatedEncryption, boolean allowInsecureLanOrTest,
                               boolean allowSessionMigration, CommunicationConfiguration.Delivery minimumDelivery) {
        if (requireAuthenticatedEncryption && allowInsecureLanOrTest) throw new IllegalArgumentException("conflicting security policy");
        this.requireAuthenticatedEncryption=requireAuthenticatedEncryption; this.allowInsecureLanOrTest=allowInsecureLanOrTest;
        this.allowSessionMigration=allowSessionMigration; this.minimumDelivery=java.util.Objects.requireNonNull(minimumDelivery,"minimumDelivery");
    }
    public static CommunicationPolicy secureDefault() { return new CommunicationPolicy(true,false,false,CommunicationConfiguration.Delivery.BEST_EFFORT); }
    public boolean requiresAuthenticatedEncryption(){return requireAuthenticatedEncryption;}
    public boolean allowsInsecureLanOrTest(){return allowInsecureLanOrTest;}
    public boolean allowsSessionMigration(){return allowSessionMigration;}
    public CommunicationConfiguration.Delivery getMinimumDelivery(){return minimumDelivery;}
}

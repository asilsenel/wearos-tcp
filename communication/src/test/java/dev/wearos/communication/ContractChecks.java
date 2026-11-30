package dev.wearos.communication;

public final class ContractChecks {
    public static void main(String[] args) {
        CommunicationConfiguration udp = new CommunicationConfiguration(
                CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.BEST_EFFORT, 1200, 8, 9600);
        assert udp.getMaxMessageBytes() == 1200;
        assert udp.isSessionMigratable();
        CommunicationConfiguration legacy = new CommunicationConfiguration(
                CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.RELIABLE, 1024, 8, 8192);
        assert !legacy.isSessionMigratable();
        expectInvalid(() -> new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.RELIABLE, 100, 8, 800));
        expectInvalid(() -> new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                CommunicationConfiguration.Delivery.BEST_EFFORT, 1201, 8, 9608));
        assert CommunicationPolicy.secureDefault().requiresAuthenticatedEncryption();
        assert !CommunicationPolicy.secureDefault().allowsInsecureLanOrTest();
        expectInvalid(() -> new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                CommunicationConfiguration.Delivery.BEST_EFFORT, 100, 8, 800));
        byte[] payload = new byte[] {1, 2};
        MessageEnvelope env = new MessageEnvelope(1,"s","m",0,0,payload);
        payload[0] = 9;
        assert env.getPayload()[0] == 1;
        byte[] copy = env.getPayload(); copy[1] = 9;
        assert env.getPayload()[1] == 2;
        assert Double.isNaN(new NetworkQualitySnapshot(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0).getRttMillis());
    }
    private static void expectInvalid(Runnable action) {
        try { action.run(); throw new AssertionError("expected IllegalArgumentException"); }
        catch (IllegalArgumentException expected) { }
    }
    private ContractChecks() { }
}

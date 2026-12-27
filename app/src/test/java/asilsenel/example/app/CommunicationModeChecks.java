package asilsenel.example.app;

import dev.wearos.communication.CommunicationConfiguration;

/** Dependency-free JVM checks for the app's mode/security contract. */
public final class CommunicationModeChecks {
    public static void main(String[] args) {
        check(CommunicationMode.values()[0] == CommunicationMode.LEGACY_TCP_NEWLINE, "legacy remains default");
        check(!CommunicationMode.LEGACY_TCP_NEWLINE.usesSessionManager(), "legacy has no SessionManager path");
        check(CommunicationMode.VERSIONED_TCP_TLS.usesSessionManager(), "versioned TCP uses SessionManager");
        for (CommunicationMode mode : CommunicationMode.values()) {
            CommunicationConfiguration configuration = mode.initialConfiguration();
            boolean cleartext = configuration.getSecurityMode()
                    == CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST;
            check(mode.requiresLabConsent() == cleartext, mode + " consent/security mismatch");
            check(mode == CommunicationMode.ADAPTIVE_SECURE_TCP
                            ? configuration.getDelivery() == CommunicationConfiguration.Delivery.ORDERED
                            : configuration.getDelivery() == CommunicationConfiguration.Delivery.BEST_EFFORT,
                    mode + " delivery contract mismatch");
            check(mode.policy().allowsInsecureLanOrTest() == cleartext, mode + " cleartext policy mismatch");
        }
        CommunicationConfiguration tls = CommunicationMode.VERSIONED_TCP_TLS.initialConfiguration();
        check(tls.getWireMode() == CommunicationConfiguration.WireMode.VERSIONED_TCP, "TLS maps to versioned TCP");
        check(tls.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                "TLS is secure by default");
        check(!CommunicationMode.VERSIONED_TCP_TLS.requiresLabConsent(), "TLS needs no lab consent");
        check(CommunicationMode.VERSIONED_TCP_TLS.policy().requiresAuthenticatedEncryption(), "TLS policy is secure");
        check(!CommunicationMode.VERSIONED_TCP_TLS.policy().allowsInsecureLanOrTest(), "TLS never falls back to cleartext");
        check(!CommunicationMode.VERSIONED_TCP_TLS.policy().allowsSessionMigration(), "secure default does not enable lab migration");
        CommunicationConfiguration legacy = CommunicationMode.LEGACY_TCP_NEWLINE.initialConfiguration();
        check(legacy.getWireMode() == CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE, "legacy maps to newline wire");
        check(!legacy.isSessionMigratable(), "legacy wire is not session-migratable");
        CommunicationConfiguration udp = CommunicationMode.LAB_UDP.initialConfiguration();
        check(udp.getWireMode() == CommunicationConfiguration.WireMode.UDP_ENVELOPE, "lab UDP maps to UDP");
        check(udp.getMaxMessageBytes() <= CommunicationConfiguration.MAX_UDP_DATAGRAM_BYTES, "UDP respects 1200-byte datagram limit");
        check(udp.getDelivery() == CommunicationConfiguration.Delivery.BEST_EFFORT, "UDP is best effort");
        check(CommunicationMode.ADAPTIVE_LAB_TCP_UDP.adaptiveConfigurations().size() == 2, "adaptive has TCP and UDP candidates");
        check(CommunicationMode.ADAPTIVE_LAB_TCP_UDP.policy().allowsSessionMigration(), "only adaptive lab enables migration");
        check(!CommunicationMode.LAB_UDP.policy().allowsSessionMigration(), "standalone UDP does not enable migration");
        check(!CommunicationMode.LEGACY_TCP_NEWLINE.policy().allowsSessionMigration(), "legacy does not enable migration");
        check(CommunicationMode.ADAPTIVE_LAB_TCP_UDP.adaptiveConfigurations().get(1).getWireMode()
                == CommunicationConfiguration.WireMode.UDP_ENVELOPE, "adaptive UDP candidate maps correctly");
        check(CommunicationMode.ADAPTIVE_SECURE_TCP.secureAdaptiveConfigurations().size() == 2, "secure adaptive has two candidates");
        for (CommunicationConfiguration secure : CommunicationMode.ADAPTIVE_SECURE_TCP.secureAdaptiveConfigurations()) {
            check(secure.getSecurityMode() == CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED, "secure adaptive encrypts both endpoints");
            check(secure.getDelivery() == CommunicationConfiguration.Delivery.ORDERED, "secure adaptive is ordered");
        }
        check(CommunicationMode.ADAPTIVE_SECURE_TCP.policy().requiresAuthenticatedEncryption(), "secure adaptive requires authentication");
        check(!CommunicationMode.ADAPTIVE_SECURE_TCP.policy().allowsInsecureLanOrTest(), "secure adaptive has no plaintext fallback");
        check(CommunicationMode.ADAPTIVE_SECURE_TCP.policy().allowsSessionMigration(), "secure adaptive permits secure migration");
        check(CommunicationMode.parsePort("", 5555) == 5555, "blank primary port uses default");
        check(CommunicationMode.parsePort("5555", -1) == 5555, "valid port parses");
        check(CommunicationMode.parsePort("1", -1) == 1, "lower port boundary parses");
        check(CommunicationMode.parsePort("65535", -1) == 65535, "upper port boundary parses");
        check(CommunicationMode.parsePort("0", -1) == null, "zero port rejected");
        check(CommunicationMode.parsePort("65536", -1) == null, "overflow port rejected");
        check(CommunicationMode.parsePort("not-a-port", -1) == null, "malformed port rejected");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

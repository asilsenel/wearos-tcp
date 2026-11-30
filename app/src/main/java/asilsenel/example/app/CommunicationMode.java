package asilsenel.example.app;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationPolicy;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Explicit GUI choices; insecure modes are available only after the lab consent control is enabled. */
public enum CommunicationMode {
    LEGACY_TCP_NEWLINE(true),
    VERSIONED_TCP_TLS(false),
    LAB_UDP(true),
    ADAPTIVE_LAB_TCP_UDP(true);

    private final boolean requiresLabConsent;

    CommunicationMode(boolean requiresLabConsent) {
        this.requiresLabConsent = requiresLabConsent;
    }

    public boolean requiresLabConsent() {
        return requiresLabConsent;
    }

    public boolean usesSessionManager() {
        return this != LEGACY_TCP_NEWLINE;
    }

    public CommunicationConfiguration initialConfiguration() {
        switch (this) {
            case LEGACY_TCP_NEWLINE:
                return configuration(CommunicationConfiguration.WireMode.LEGACY_TCP_NEWLINE,
                        CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, 4096);
            case VERSIONED_TCP_TLS:
                return configuration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                        CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED, 4096);
            case LAB_UDP:
                return configuration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                        CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, 1024);
            case ADAPTIVE_LAB_TCP_UDP:
                return configuration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                        CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, 1024);
            default:
                throw new AssertionError(this);
        }
    }

    public List<CommunicationConfiguration> adaptiveConfigurations() {
        if (this != ADAPTIVE_LAB_TCP_UDP) return Collections.emptyList();
        return Collections.unmodifiableList(Arrays.asList(
                configuration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                        CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, 1024),
                configuration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,
                        CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, 1024)));
    }

    public CommunicationPolicy policy() {
        if (this == VERSIONED_TCP_TLS) return CommunicationPolicy.secureDefault();
        return new CommunicationPolicy(false, true, this == ADAPTIVE_LAB_TCP_UDP,
                CommunicationConfiguration.Delivery.BEST_EFFORT);
    }

    private static CommunicationConfiguration configuration(CommunicationConfiguration.WireMode wireMode,
                                                              CommunicationConfiguration.SecurityMode securityMode,
                                                              int maxMessageBytes) {
        return new CommunicationConfiguration(wireMode, securityMode,
                CommunicationConfiguration.Delivery.BEST_EFFORT, maxMessageBytes, 16, 16 * 1024);
    }
}

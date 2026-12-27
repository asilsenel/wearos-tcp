package dev.wearos.communication;

import java.util.Objects;

/** Immutable, validated transport and security settings. No credentials are exposed in toString(). */
public final class CommunicationConfiguration {
    public enum WireMode { LEGACY_TCP_NEWLINE, VERSIONED_TCP, VERSIONED_WEBSOCKET, UDP_ENVELOPE, DTLS_ENVELOPE }
    public enum SecurityMode { AUTHENTICATED_ENCRYPTED, INSECURE_EXPLICIT_LAN_OR_TEST }
    public enum Delivery { BEST_EFFORT, RELIABLE, ORDERED }

    public static final int MAX_UDP_DATAGRAM_BYTES = 1200;
    private final WireMode wireMode;
    private final SecurityMode securityMode;
    private final Delivery delivery;
    private final int maxMessageBytes;
    private final int maxQueuedMessages;
    private final int maxQueuedBytes;

    public CommunicationConfiguration(WireMode wireMode, SecurityMode securityMode, Delivery delivery,
                                      int maxMessageBytes, int maxQueuedMessages, int maxQueuedBytes) {
        this.wireMode = Objects.requireNonNull(wireMode, "wireMode");
        this.securityMode = Objects.requireNonNull(securityMode, "securityMode");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        if (maxMessageBytes < 1 || maxQueuedMessages < 1 || maxQueuedBytes < 1) {
            throw new IllegalArgumentException("message and queue bounds must be positive");
        }
        if (isDatagram()) {
            if (maxMessageBytes > MAX_UDP_DATAGRAM_BYTES) throw new IllegalArgumentException("UDP datagram exceeds 1200 bytes");
            if (delivery != Delivery.BEST_EFFORT) throw new IllegalArgumentException("UDP contract is best effort and unordered");
            if ((wireMode == WireMode.DTLS_ENVELOPE) != (securityMode == SecurityMode.AUTHENTICATED_ENCRYPTED))
                throw new IllegalArgumentException("UDP security must match the wire mode");
            if (wireMode == WireMode.DTLS_ENVELOPE && maxMessageBytes > 1024)
                throw new IllegalArgumentException("reserve space for DTLS record overhead");
        }
        if (wireMode == WireMode.VERSIONED_WEBSOCKET
                && securityMode != SecurityMode.AUTHENTICATED_ENCRYPTED) {
            throw new IllegalArgumentException("WebSocket requires authenticated encryption");
        }
        this.maxMessageBytes = maxMessageBytes;
        this.maxQueuedMessages = maxQueuedMessages;
        this.maxQueuedBytes = maxQueuedBytes;
    }
    public boolean isDatagram() { return wireMode == WireMode.UDP_ENVELOPE || wireMode == WireMode.DTLS_ENVELOPE; }
    public WireMode getWireMode() { return wireMode; }
    public SecurityMode getSecurityMode() { return securityMode; }
    public Delivery getDelivery() { return delivery; }
    public int getMaxMessageBytes() { return maxMessageBytes; }
    public int getMaxQueuedMessages() { return maxQueuedMessages; }
    public int getMaxQueuedBytes() { return maxQueuedBytes; }
    public boolean isSessionMigratable() { return wireMode != WireMode.LEGACY_TCP_NEWLINE; }
}

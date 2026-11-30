package dev.wearos.communication;

import java.util.Arrays;
import java.nio.charset.StandardCharsets;

/** Immutable versioned application envelope; payload is defensively copied. Legacy newline mode uses its own codec. */
public final class MessageEnvelope {
    private final int version; private final String sessionId, messageId; private final long sequence, createdAtNanos;
    private final byte[] payload;
    private final int maxEncodedBytes;
    public MessageEnvelope(int version, String sessionId, String messageId, long sequence, long createdAtNanos, byte[] payload) {
        this(version, sessionId, messageId, sequence, createdAtNanos, payload, Integer.MAX_VALUE);
    }
    public MessageEnvelope(int version, String sessionId, String messageId, long sequence, long createdAtNanos, byte[] payload, int maxEncodedBytes) {
        if(version != 1) throw new IllegalArgumentException("unsupported envelope version");
        if(sessionId==null||sessionId.trim().isEmpty()||messageId==null||messageId.trim().isEmpty()) throw new IllegalArgumentException("session and message ids required");
        if(sequence<0) throw new IllegalArgumentException("negative sequence");
        if(payload==null) throw new NullPointerException("payload");
        if(maxEncodedBytes < 1) throw new IllegalArgumentException("maxEncodedBytes must be positive");
        long minimumEncodedSize = 32L + sessionId.getBytes(StandardCharsets.UTF_8).length + messageId.getBytes(StandardCharsets.UTF_8).length + payload.length;
        if(minimumEncodedSize > maxEncodedBytes) throw new IllegalArgumentException("envelope exceeds encoded-size limit");
        this.version=version;this.sessionId=sessionId;this.messageId=messageId;this.sequence=sequence;this.createdAtNanos=createdAtNanos;this.payload=Arrays.copyOf(payload,payload.length);
        this.maxEncodedBytes=maxEncodedBytes;
    }
    public int getVersion(){return version;} public String getSessionId(){return sessionId;} public String getMessageId(){return messageId;}
    public long getSequence(){return sequence;} public long getCreatedAtNanos(){return createdAtNanos;} public byte[] getPayload(){return Arrays.copyOf(payload,payload.length);}
    /** Maximum total wire encoding, including framing/header, enforced by the adapter after serialization. */
    public int getMaxEncodedBytes(){return maxEncodedBytes;}
}

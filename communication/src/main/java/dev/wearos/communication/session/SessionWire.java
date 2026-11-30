package dev.wearos.communication.session;

import dev.wearos.communication.MessageEnvelope;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Session control carried inside versioned envelopes; transport framing is adapter-owned. */
public final class SessionWire {
    public static final String PREFIX = "__session_ctl_v1/";
    public enum Operation { HELLO, PROBE, START, RESUME }
    public enum Response { REQUEST, ACK, REJECT }

    public static final class Control {
        public final Operation operation;
        public final Response response;
        public final String nonce;
        public final String peerId;
        public final long lastReceivedSequence;
        private Control(Operation operation, Response response, String nonce, String peerId, long sequence) {
            this.operation = operation; this.response = response; this.nonce = nonce;
            this.peerId = peerId; this.lastReceivedSequence = sequence;
        }
    }

    /** The peer owns this volatile, bounded knowledge. Eviction makes resume fail closed. */
    public interface ResumeState {
        void onStart(String sessionId, String peerId);
        boolean knowsSession(String sessionId, long lastReceivedSequence);
    }

    public static boolean isControl(MessageEnvelope envelope) {
        return envelope != null && envelope.getMessageId().startsWith(PREFIX);
    }

    public static MessageEnvelope request(Operation operation, String sessionId, String nonce,
                                          long lastReceivedSequence, long nowNanos, int maxEncodedBytes) {
        if (operation == null || sessionId == null || sessionId.trim().isEmpty()) throw new IllegalArgumentException("control identity required");
        requireNonce(nonce);
        if (lastReceivedSequence < -1) throw new IllegalArgumentException("invalid received sequence");
        return envelope(operation, Response.REQUEST, sessionId, nonce, lastReceivedSequence,
                new byte[0], nowNanos, maxEncodedBytes);
    }

    /** HELLO and PROBE can be acknowledged without peer session state; START and RESUME cannot. */
    public static MessageEnvelope reply(MessageEnvelope request, String peerId) {
        return reply(request, peerId, null);
    }

    public static MessageEnvelope reply(MessageEnvelope request, String peerId, ResumeState state) {
        Control control = parse(request);
        if (control.response != Response.REQUEST) throw new IllegalArgumentException("not a control request");
        if (peerId == null || peerId.trim().isEmpty()) throw new IllegalArgumentException("peer id required");
        if (control.operation == Operation.START) {
            if (state == null) return reject(request, "session state unavailable");
            state.onStart(request.getSessionId(), peerId);
        }
        if (control.operation == Operation.RESUME && (state == null ||
                !state.knowsSession(request.getSessionId(), control.lastReceivedSequence))) {
            return reject(request, "unknown session");
        }
        return envelope(control.operation, Response.ACK, request.getSessionId(), control.nonce,
                -1, peerId.getBytes(StandardCharsets.UTF_8),
                request.getCreatedAtNanos(), request.getMaxEncodedBytes());
    }

    public static MessageEnvelope reject(MessageEnvelope request, String reason) {
        Control control = parse(request);
        if (control.response != Response.REQUEST) throw new IllegalArgumentException("not a control request");
        if (reason == null || reason.trim().isEmpty()) throw new IllegalArgumentException("reason required");
        return envelope(control.operation, Response.REJECT, request.getSessionId(), control.nonce,
                -1, reason.getBytes(StandardCharsets.UTF_8),
                request.getCreatedAtNanos(), request.getMaxEncodedBytes());
    }

    public static Control parse(MessageEnvelope envelope) {
        if (!isControl(envelope)) throw new IllegalArgumentException("not session control");
        String[] parts = envelope.getMessageId().substring(PREFIX.length()).split("/", -1);
        if (parts.length != 3) throw new IllegalArgumentException("malformed control id");
        Operation operation;
        Response response;
        try { operation = Operation.valueOf(parts[0]); response = Response.valueOf(parts[1]); }
        catch (IllegalArgumentException error) { throw new IllegalArgumentException("unsupported control operation", error); }
        requireNonce(parts[2]);
        byte[] payload = envelope.getPayload();
        if (payload.length < 8) throw new IllegalArgumentException("short control payload");
        long sequence = ByteBuffer.wrap(payload).getLong();
        if (sequence < -1) throw new IllegalArgumentException("invalid received sequence");
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(payload, 8, payload.length - 8)).toString();
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("invalid control UTF-8", error);
        }
        if (response == Response.REQUEST && payload.length != 8) throw new IllegalArgumentException("request payload has extra data");
        if (response != Response.REQUEST && text.trim().isEmpty()) throw new IllegalArgumentException("empty control response");
        if (response != Response.REQUEST && sequence != -1) throw new IllegalArgumentException("response cannot claim delivery sequence");
        return new Control(operation, response, parts[2], text, sequence);
    }

    private static MessageEnvelope envelope(Operation operation, Response response, String sessionId,
                                            String nonce, long sequence, byte[] text, long nowNanos, int max) {
        byte[] payload = ByteBuffer.allocate(8 + text.length).putLong(sequence).put(text).array();
        return new MessageEnvelope(1, sessionId, PREFIX + operation + "/" + response + "/" + nonce,
                0, nowNanos, payload, max);
    }

    private static void requireNonce(String nonce) {
        if (nonce == null || !UUID.fromString(nonce).toString().equals(nonce)) {
            throw new IllegalArgumentException("canonical UUID nonce required");
        }
    }

    private SessionWire() { }
}

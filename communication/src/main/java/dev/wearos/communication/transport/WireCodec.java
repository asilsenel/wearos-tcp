package dev.wearos.communication.transport;

import dev.wearos.communication.MessageEnvelope;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** Strict, bounded versioned frame codec. The encoded header is included in every size check. */
public final class WireCodec {
    private static final int MAGIC = 0x434D5731; // CMW1
    private static final int HEADER = 4 + 1 + 4 + 4 + 8 + 8 + 4;
    private WireCodec() { }

    public static byte[] encode(MessageEnvelope m, int limit) throws IOException {
        byte[] session = utf8(m.getSessionId()), id = utf8(m.getMessageId()), payload = m.getPayload();
        if (session.length > 255 || id.length > 255) throw new IOException("identifier too long");
        long size = HEADER + session.length + id.length + payload.length;
        if (size > limit || size > m.getMaxEncodedBytes() || size > Integer.MAX_VALUE) throw new IOException("frame exceeds bound");
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) size);
        DataOutputStream d = new DataOutputStream(out);
        d.writeInt(MAGIC); d.writeByte(m.getVersion()); d.writeInt(session.length); d.writeInt(id.length);
        d.writeLong(m.getSequence()); d.writeLong(m.getCreatedAtNanos()); d.writeInt(payload.length);
        d.write(session); d.write(id); d.write(payload); d.flush(); return out.toByteArray();
    }
    public static MessageEnvelope decode(byte[] frame, int limit) throws IOException {
        if (frame == null || frame.length < HEADER || frame.length > limit) throw new IOException("invalid frame size");
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(frame));
        if (d.readInt() != MAGIC) throw new IOException("invalid frame magic");
        int version = d.readUnsignedByte(), sl = d.readInt(), il = d.readInt();
        long seq = d.readLong(), created = d.readLong(); int pl = d.readInt();
        if (version != 1 || sl < 1 || sl > 255 || il < 1 || il > 255 || pl < 0) throw new IOException("invalid frame fields");
        long expected = (long) HEADER + sl + il + pl;
        if (expected != frame.length || expected > limit) throw new IOException("invalid frame lengths");
        byte[] sb = new byte[sl], ib = new byte[il], pb = new byte[pl]; d.readFully(sb); d.readFully(ib); d.readFully(pb);
        String session = new String(sb, StandardCharsets.UTF_8), id = new String(ib, StandardCharsets.UTF_8);
        if (!isValidUtf8(sb, session) || !isValidUtf8(ib, id) || session.indexOf('\u0000') >= 0 || id.indexOf('\u0000') >= 0)
            throw new IOException("invalid UTF-8 identifier");
        try { return new MessageEnvelope(version, session, id, seq, created, pb, limit); }
        catch (IllegalArgumentException e) { throw new IOException("invalid envelope", e); }
    }
    public static byte[] legacyEncode(String text) throws IOException {
        if (text == null || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) throw new IOException("invalid legacy line");
        return (text + "\n").getBytes(StandardCharsets.UTF_8);
    }
    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static boolean isValidUtf8(byte[] bytes, String decoded) { return java.util.Arrays.equals(bytes, decoded.getBytes(StandardCharsets.UTF_8)); }
}

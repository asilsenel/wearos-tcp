package dev.wearos.communication.transport;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;

/** Strict RFC 6455 framing for the CMW1 WebSocket transport. */
public final class WebSocketWire {
    public static final int OPCODE_CONTINUATION = 0;
    public static final int OPCODE_TEXT = 1;
    public static final int OPCODE_BINARY = 2;
    public static final int OPCODE_CLOSE = 8;
    public static final int OPCODE_PING = 9;
    public static final int OPCODE_PONG = 10;
    private WebSocketWire() { }

    public static void writeClientFrame(OutputStream out, int opcode, byte[] payload, SecureRandom random) throws IOException {
        if (payload == null) throw new IOException("invalid payload");
        if (opcode < 0 || opcode > 15 || (opcode & 8) != 0 && opcode < 8) throw new IOException("invalid opcode");
        if (opcode >= 8 && payload.length > 125) throw new IOException("control frame too large");
        byte[] mask = new byte[4]; random.nextBytes(mask);
        out.write(0x80 | opcode); writeLength(out, payload.length, true); out.write(mask);
        for (int i = 0; i < payload.length; i++) out.write(payload[i] ^ mask[i & 3]);
    }

    private static void writeLength(OutputStream out, long length, boolean masked) throws IOException {
        int mask = masked ? 0x80 : 0;
        if (length <= 125) out.write(mask | (int) length);
        else if (length <= 65535) { out.write(mask | 126); out.write((int)(length >>> 8)); out.write((int)length); }
        else { out.write(mask | 127); for (int i = 7; i >= 0; i--) out.write((int)(length >>> (8 * i))); }
    }

    public static Frame readServerFrame(InputStream in, int maxPayload) throws IOException {
        int first = in.read(); if (first < 0) throw new EOFException("EOF");
        int second = in.read(); if (second < 0) throw new EOFException("truncated frame");
        boolean fin = (first & 0x80) != 0, rsv = (first & 0x70) != 0, masked = (second & 0x80) != 0;
        int opcode = first & 15, code = second & 127;
        if (rsv || masked || (opcode >= 3 && opcode <= 7) || (opcode >= 11 && opcode <= 15)) throw new IOException("invalid server frame");
        long length = code;
        if (code == 126) { length = (readByte(in) << 8) | readByte(in); if (length < 126) throw new IOException("non-minimal length"); }
        else if (code == 127) { length = 0; for (int i = 0; i < 8; i++) { int b = readByte(in); if (length > (Long.MAX_VALUE >>> 8)) throw new IOException("length overflow"); length = (length << 8) | b; } if (length < 0) throw new IOException("negative length"); }
        if (length > maxPayload || length > Integer.MAX_VALUE) throw new IOException("frame exceeds bound");
        if (opcode >= 8 && (!fin || length > 125)) throw new IOException("invalid control frame");
        if (!fin) throw new IOException("fragmentation unsupported");
        if (opcode == OPCODE_CONTINUATION) throw new IOException("standalone continuation");
        byte[] payload = new byte[(int) length]; readFully(in, payload);
        return new Frame(opcode, payload);
    }
    private static int readByte(InputStream in) throws IOException { int b = in.read(); if (b < 0) throw new EOFException("truncated frame"); return b; }
    private static void readFully(InputStream in, byte[] b) throws IOException { int p=0; while(p<b.length){int n=in.read(b,p,b.length-p);if(n<0)throw new EOFException("truncated frame");p+=n;} }
    public static final class Frame { public final int opcode; public final byte[] payload; Frame(int opcode, byte[] payload){this.opcode=opcode;this.payload=payload;} }
}

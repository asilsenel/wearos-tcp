package dev.wearos.communication.transport;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.SecureRandom;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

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
        if (payload == null || payload.length > Integer.MAX_VALUE - 14) throw new IOException("invalid payload");
        validate(opcode, payload);
        int n = payload.length;
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        ByteBuffer frame = ByteBuffer.allocate(n + (n <= 125 ? 6 : n <= 65535 ? 8 : 14));
        frame.put((byte) (0x80 | opcode));
        if (n <= 125) frame.put((byte) (0x80 | n));
        else if (n <= 65535) frame.put((byte) 0xfe).putShort((short) n);
        else frame.put((byte) 0xff).putLong(n);
        frame.put(mask);
        for (int i = 0; i < n; i++) frame.put((byte) (payload[i] ^ mask[i & 3]));
        out.write(frame.array());
    }

    private static void validate(int opcode, byte[] bytes) throws IOException {
        if (opcode != OPCODE_BINARY && opcode != OPCODE_PING && opcode != OPCODE_PONG && opcode != OPCODE_CLOSE)
            throw new IOException("unsupported opcode");
        if (opcode >= 8 && bytes.length > 125) throw new IOException("oversized control frame");
        if (opcode != OPCODE_CLOSE || bytes.length == 0) return;
        if (bytes.length == 1) throw new IOException("truncated close");
        ByteBuffer body = ByteBuffer.wrap(bytes);
        int code = body.getShort() & 0xffff;
        if (code < 1000 || code == 1004 || code == 1005 || code == 1006
                || (code > 1014 && code < 3000) || code >= 5000) throw new IOException("invalid close code");
        StandardCharsets.UTF_8.newDecoder().decode(body);
    }

    public static Frame readServerFrame(InputStream in, int maxPayload) throws IOException {
        return new Reader(in, maxPayload).next();
    }

    /** One reader per connection keeps fragments across intervening control frames. */
    static final class Reader {
        private final DataInputStream in;
        private final int limit;
        private TimedInput timed;
        private ByteArrayOutputStream fragments;
        private int parts;

        Reader(InputStream stream, int limit) {
            this.limit = limit;
            in = new DataInputStream(stream);
            if (stream instanceof TimedInput) timed = (TimedInput) stream;
        }

        Reader(Socket socket, int timeout, int limit) throws IOException {
            this(new TimedInput(socket, timeout), limit);
        }

        Frame next() throws IOException {
            for (;;) {
                int first = in.readUnsignedByte();
                int second = in.readUnsignedByte();
                boolean fin = (first & 128) != 0;
                int op = first & 15;
                if ((first & 112) != 0 || (second & 128) != 0) throw new IOException("RSV or server mask");
                int code = second & 127;
                if (op >= 8 && (!fin || code > 125)) throw new IOException("invalid control frame");
                long length = code == 126 ? in.readUnsignedShort() : code == 127 ? in.readLong() : code;
                if ((code == 126 && length < 126) || (code == 127 && length <= 65535))
                    throw new IOException("invalid length encoding");
                if (op < 8) {
                    if (op != (fragments == null ? OPCODE_BINARY : OPCODE_CONTINUATION))
                        throw new IOException("unexpected data opcode");
                    int used = fragments == null ? 0 : fragments.size();
                    if (length > limit - used || ++parts > 1024) throw new IOException("message exceeds bound");
                }
                byte[] bytes = new byte[(int) length];
                in.readFully(bytes);
                if (op < 8) {
                    if (!fin || fragments != null) {
                        if (fragments == null) fragments = new ByteArrayOutputStream();
                        fragments.write(bytes);
                        if (!fin) continue;
                        bytes = fragments.toByteArray();
                        fragments = null;
                        op = OPCODE_BINARY;
                    }
                    parts = 0;
                }
                validate(op, bytes);
                if (timed != null && fragments == null) timed.deadline = null;
                return new Frame(op, bytes);
            }
        }
    }

    /** No idle deadline. Once a message starts, continuations and control traffic share one budget. */
    private static final class TimedInput extends FilterInputStream {
        final Socket socket;
        final int timeout;
        Deadline deadline;

        TimedInput(Socket socket, int timeout) throws IOException {
            super(socket.getInputStream());
            this.socket = socket;
            this.timeout = timeout;
        }

        @Override public int read() throws IOException {
            socket.setSoTimeout(deadline == null ? 0 : (int) deadline.remainingMillis());
            int b = in.read();
            if (deadline == null) deadline = Deadline.afterMillis(timeout);
            else deadline.remainingMillis();
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            socket.setSoTimeout((int) deadline.remainingMillis());
            int n = in.read(b, off, len);
            deadline.remainingMillis();
            return n;
        }
    }

    public static final class Frame {
        public final int opcode;
        public final byte[] payload;
        Frame(int opcode, byte[] payload) { this.opcode = opcode; this.payload = payload; }
    }
}

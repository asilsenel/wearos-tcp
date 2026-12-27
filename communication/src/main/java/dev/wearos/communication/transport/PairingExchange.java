package dev.wearos.communication.transport;

import dev.wearos.communication.ProtocolAdapter.Endpoint;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Predicate;
import javax.net.ssl.*;

/** Dedicated TLS provisioning connection. Only the approving operator can release a new device key. */
public final class PairingExchange implements AutoCloseable {
    private static final int MAGIC = 0x50414931; // PAI1
    private final Socket raw = new Socket();

    /** One request per instance. Close from another thread to cancel a pending approval. */
    public DevicePairing request(Endpoint endpoint, SSLSocketFactory factory, CertificatePolicy certificates,
                                 Consumer<String> displayCode) throws IOException {
        Deadline budget = Deadline.afterMillis(endpoint.getTimeoutMillis());
        WriteWatchdog<Socket> timer = WriteWatchdog.arm(budget.remainingMillis(), raw, this::close);
        try {
            InetAddress addr = Deadline.resolve(endpoint.getHost(), budget)[0];
            raw.connect(new InetSocketAddress(addr, endpoint.getPort()), (int) budget.remainingMillis());
            try (SSLSocket tls = TlsConnection.handshake(raw, endpoint, budget, factory)) {
                certificates.verify(endpoint, tls.getSession());
                DataOutputStream out = new DataOutputStream(tls.getOutputStream());
                DataInputStream in = new DataInputStream(tls.getInputStream());
                out.writeInt(MAGIC);
                out.flush();
                if (in.readInt() != MAGIC) throw new IOException("invalid provisioning peer");
                int code = in.readInt();
                if (code < 0 || code >= 1000000) throw new IOException("invalid pairing challenge");
                displayCode.accept(format(code));
                if (in.readUnsignedByte() != 1) throw new SSLHandshakeException("pairing not approved");
                byte[] token = new byte[64];
                in.readFully(token);
                budget.remainingMillis();
                return DevicePairing.importToken(new String(token, StandardCharsets.US_ASCII));
            }
        } finally { timer.cancel(); close(); }
    }

    private static String format(int code) { return String.format(Locale.ROOT, "%06d", code); }

    /** Server side. Compare the code shown on the intended watch before approving this TLS connection.
     * The caller owns the socket and must bound the operator's wait and rate-limit enrollment attempts. */
    public static DevicePairing approve(SSLSocket socket, Predicate<String> operator) throws IOException {
        if (socket.getUseClientMode()) throw new IllegalArgumentException("server TLS required");
        socket.startHandshake();
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        if (in.readInt() != MAGIC) throw new IOException("invalid enrollment request");
        int code = new SecureRandom().nextInt(1000000);
        out.writeInt(MAGIC);
        out.writeInt(code);
        out.flush();
        if (!operator.test(format(code))) {
            out.writeByte(0);
            out.flush();
            throw new SSLHandshakeException("pairing rejected");
        }
        DevicePairing issued = DevicePairing.issue();
        try {
            out.writeByte(1);
            out.write(issued.exportToken().getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return issued;
        } catch (IOException failure) {
            issued.close();
            throw failure;
        }
    }

    @Override public void close() {
        try { raw.close(); } catch (IOException ignored) { }
    }
}

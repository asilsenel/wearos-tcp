package dev.wearos.communication.transport;

import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.session.SessionWire;
import java.io.IOException;
import java.net.DatagramSocket;
import java.util.Arrays;
import org.bouncycastle.tls.DTLSTransport;

/** Single-device CMW1 reference receiver. The caller chooses and binds the socket. */
public final class DtlsEchoPeer {
    private DtlsEchoPeer() { }

    public static void serve(DatagramSocket socket, DevicePairing pair, int timeoutMillis) throws IOException {
        try {
            DTLSTransport channel = DtlsChannel.accept(socket, pair, Deadline.afterMillis(timeoutMillis));
            Session session = new Session();
            byte[] buffer = new byte[1201];
            while (!socket.isClosed() && !pair.isRevoked()) {
                int n = channel.receive(buffer, 0, buffer.length, 1000);
                if (n < 0) continue;
                if (pair.isRevoked()) break;
                MessageEnvelope message = WireCodec.decode(Arrays.copyOf(buffer, n), 1024);
                if (SessionWire.isControl(message)) message = SessionWire.reply(message, "paired-dtls", session);
                else if (!message.getSessionId().equals(session.id)) continue;
                byte[] reply = WireCodec.encode(message, 1024);
                channel.send(reply, 0, reply.length);
            }
        } finally { socket.close(); }
    }

    private static final class Session implements SessionWire.ResumeState {
        String id;
        public void onStart(String sessionId, String peerId) { id = sessionId; }
        public boolean knowsSession(String sessionId, long sequence) { return false; }
    }
}

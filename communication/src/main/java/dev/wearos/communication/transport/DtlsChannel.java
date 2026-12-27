package dev.wearos.communication.transport;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import org.bouncycastle.tls.*;
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto;

/** DTLS 1.2 with per-device PSKs, ephemeral ECDH and an authenticated cipher suite. */
final class DtlsChannel {
    private static final int MTU = 1200;
    private static int[] suites() {
        return new int[] { CipherSuite.TLS_ECDHE_PSK_WITH_CHACHA20_POLY1305_SHA256 };
    }

    static DTLSTransport connect(DatagramSocket socket, DevicePairing pair, int timeout) throws IOException {
        PSKTlsClient client = new PSKTlsClient(new BcTlsCrypto(new SecureRandom()), pair.identity(), pair.requireKey()) {
            @Override protected ProtocolVersion[] getSupportedVersions() { return ProtocolVersion.DTLSv12.only(); }
            @Override protected int[] getSupportedCipherSuites() { return suites(); }
            @Override public int getHandshakeTimeoutMillis() { return timeout; }
        };
        return new DTLSClientProtocol().connect(client, new UDPTransport(socket, MTU));
    }

    /** Only connect the reference socket to an address that returned its cookie. */
    static DTLSTransport accept(DatagramSocket socket, DevicePairing pair, Deadline deadline) throws IOException {
        BcTlsCrypto crypto = new BcTlsCrypto(new SecureRandom());
        DTLSVerifier verifier = new DTLSVerifier(crypto);
        DTLSRequest request = null;
        while (request == null) {
            DatagramPacket packet = new DatagramPacket(new byte[MTU + 1], MTU + 1);
            socket.setSoTimeout((int) deadline.remainingMillis());
            socket.receive(packet);
            if (packet.getLength() > MTU) continue;
            byte[] address = packet.getAddress().getAddress();
            byte[] clientId = ByteBuffer.allocate(address.length + 2).put(address).putShort((short) packet.getPort()).array();
            request = verifier.verifyRequest(clientId, packet.getData(), 0, packet.getLength(), new DatagramSender() {
                public int getSendLimit() { return MTU; }
                public void send(byte[] data, int offset, int length) throws IOException {
                    socket.send(new DatagramPacket(data, offset, length, packet.getSocketAddress()));
                }
            });
            if (request != null) socket.connect(packet.getSocketAddress());
        }
        int timeout = (int) deadline.remainingMillis();
        PSKTlsServer server = new PSKTlsServer(crypto, new TlsPSKIdentityManager() {
            public byte[] getHint() { return null; }
            public byte[] getPSK(byte[] identity) { return pair.key(identity); }
        }) {
            @Override protected ProtocolVersion[] getSupportedVersions() { return ProtocolVersion.DTLSv12.only(); }
            @Override protected int[] getSupportedCipherSuites() { return suites(); }
            @Override public int getHandshakeTimeoutMillis() { return timeout; }
        };
        return new DTLSServerProtocol().accept(server, new UDPTransport(socket, MTU), request);
    }
}

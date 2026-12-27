package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.session.SessionWire;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

public final class WssChecks {
    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("wss-check-");
        ExecutorService pool = Executors.newCachedThreadPool();
        try {
            Path key = dir.resolve("keys.jks"), other = dir.resolve("next.jks");
            X509Certificate leaf = generate(key), next = generate(other);
            SSLContext server = TlsChecks.context(key, "changeit", "changeit", null);
            SSLContext client = TlsChecks.context(null, null, null, key);
            CertificatePolicy policy = new CertificatePolicy();
            try (SSLServerSocket socket = (SSLServerSocket) server.getServerSocketFactory()
                    .createServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
                ProtocolAdapter.Endpoint endpoint = new ProtocolAdapter.Endpoint("localhost", socket.getLocalPort(), 2000);
                policy.rotate(endpoint, leaf);
                Future<?> peer = pool.submit(() -> { echo(socket); return null; });
                BlockingQueue<MessageEnvelope> received = new ArrayBlockingQueue<>(1);
                sessionEcho(pool, client, policy, endpoint, received);
                peer.get(5, TimeUnit.SECONDS);
                assert policy.renewalDue(endpoint, System.currentTimeMillis(), TimeUnit.DAYS.toMillis(3));
                assert !policy.renewalDue(endpoint, System.currentTimeMillis(), 0);
                policy.rotate(endpoint, leaf, next);
                policy.check(endpoint, next, new Date());
                policy.check(endpoint, leaf, new Date());
                policy.rotate(endpoint, next);
                Future<?> rejected = pool.submit(() -> {
                    try (SSLSocket tls = (SSLSocket) socket.accept()) {
                        tls.setSoTimeout(3000);
                        tls.startHandshake();
                        assert tls.getInputStream().read() < 0 : "sent HTTP before pin validation";
                    }
                    return null;
                });
                assert connect(pool, client, policy, endpoint, received).getCode() == CommunicationError.Code.SECURITY;
                rejected.get(4, TimeUnit.SECONDS);
                try {
                    policy.check(endpoint, next, new Date(next.getNotAfter().getTime() + 1));
                    throw new AssertionError("expired certificate accepted");
                } catch (SSLHandshakeException expected) { }
                policy.revoke(next);
                try { policy.check(endpoint, next, new Date()); throw new AssertionError("revoked"); }
                catch (SSLHandshakeException expected) { }
            }
            wireBounds();
            System.out.println("WSS upgrade, masked echo, fragmentation, controls, deadlines and certificate rotation passed");
        } finally {
            pool.shutdownNow();
            try (java.util.stream.Stream<Path> files = Files.list(dir)) {
                for (Path p : (Iterable<Path>) files::iterator) Files.delete(p);
            }
            Files.delete(dir);
        }
    }

    private static X509Certificate generate(Path file) throws Exception {
        TlsChecks.run("-genkeypair", "-alias", "server", "-keyalg", "EC", "-keystore", file.toString(),
                "-storepass", "changeit", "-keypass", "changeit", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost", "-validity", "2", "-noprompt");
        KeyStore store = KeyStore.getInstance("JKS");
        try (InputStream in = Files.newInputStream(file)) { store.load(in, "changeit".toCharArray()); }
        return (X509Certificate) store.getCertificate("server");
    }

    private static void sessionEcho(ExecutorService pool, SSLContext client, CertificatePolicy policy,
            ProtocolAdapter.Endpoint endpoint, BlockingQueue<MessageEnvelope> received) throws Exception {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try (SessionManager session = new SessionManager(
                config -> new WebSocketProtocolAdapter(pool, client.getSocketFactory(), policy),
                System::nanoTime, timer, Runnable::run, new SessionManager.Listener() {
                    public void onMessage(MessageEnvelope m) { received.add(m); }
                    public void onStateChanged(SessionManager.State state) { }
                    public void onError(CommunicationError error, SessionManager.Stage stage) { }
                }, 16)) {
            CompletableFuture<CommunicationError> started = new CompletableFuture<>();
            session.start(endpoint, config(), CommunicationPolicy.secureDefault(), started::complete);
            assert started.get(4, TimeUnit.SECONDS) == null;
            session.send(new byte[]{4, 2}, e -> { });
            MessageEnvelope echo = received.poll(3, TimeUnit.SECONDS);
            assert echo != null && Arrays.equals(echo.getPayload(), new byte[]{4, 2});
        } finally { timer.shutdownNow(); }
    }

    private static CommunicationConfiguration config() {
        return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_WEBSOCKET,
                CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,
                CommunicationConfiguration.Delivery.ORDERED, 1024, 4, 4096);
    }

    private static CommunicationError connect(ExecutorService pool, SSLContext client, CertificatePolicy policy,
            ProtocolAdapter.Endpoint endpoint, BlockingQueue<MessageEnvelope> received) throws Exception {
        try (WebSocketProtocolAdapter adapter = new WebSocketProtocolAdapter(pool, client.getSocketFactory(), policy)) {
            adapter.configure(config());
            CompletableFuture<CommunicationError> connected = new CompletableFuture<>();
            adapter.connect(endpoint, new ProtocolAdapter.Listener() {
                public void onMessage(MessageEnvelope m) { received.add(m); }
                public void onStateChanged(ProtocolAdapter.State state) { }
                public void onError(CommunicationError error) { }
            }, connected::complete);
            return connected.get(4, TimeUnit.SECONDS);
        }
    }

    private static void echo(SSLServerSocket server) throws Exception {
        try (SSLSocket tls = (SSLSocket) server.accept()) {
            tls.setSoTimeout(4000);
            DataInputStream in = new DataInputStream(tls.getInputStream());
            OutputStream out = tls.getOutputStream();
            BufferedReader headers = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII));
            assert "GET /cmw1 HTTP/1.1".equals(headers.readLine());
            String key = null;
            for (String line; !(line = headers.readLine()).isEmpty(); )
                if (line.startsWith("Sec-WebSocket-Key: ")) key = line.substring(19);
            String value = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + value + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            SessionWire.ResumeState state = new SessionWire.ResumeState() {
                public void onStart(String id, String peer) { }
                public boolean knowsSession(String id, long last) { return false; }
            };
            byte[] bytes;
            for (;;) {
                bytes = readMasked(in, 2);
                MessageEnvelope request = WireCodec.decode(bytes, 1024);
                if (!SessionWire.isControl(request)) break;
                byte[] reply = WireCodec.encode(SessionWire.reply(request, "wss-check", state), 1024);
                DataOutputStream frames = new DataOutputStream(out);
                frames.writeByte(130);
                if (reply.length < 126) frames.writeByte(reply.length);
                else { frames.writeByte(126); frames.writeShort(reply.length); }
                frames.write(reply);
                frames.flush();
            }
            assert bytes.length <= 126;
            out.write(new byte[]{2, 1, bytes[0], (byte) 137, 1, 42});
            out.flush();
            assert Arrays.equals(readMasked(in, 10), new byte[]{42});
            out.write(new byte[]{(byte) 128, (byte) (bytes.length - 1)});
            out.write(bytes, 1, bytes.length - 1);
            out.flush();
        }
    }

    private static byte[] readMasked(DataInputStream in, int op) throws Exception {
        assert in.readUnsignedByte() == (128 | op);
        int length = in.readUnsignedByte();
        assert (length & 128) != 0;
        length &= 127;
        if (length == 126) length = in.readUnsignedShort();
        assert length <= 1024;
        byte[] mask = new byte[4], data = new byte[length];
        in.readFully(mask);
        in.readFully(data);
        for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
        return data;
    }

    private static void wireBounds() throws Exception {
        class Count extends OutputStream {
            int calls;
            public void write(int b) { calls++; }
            public void write(byte[] b, int off, int length) { calls++; }
        }
        Count counter = new Count();
        WebSocketWire.writeClientFrame(counter, 2, new byte[1024], new SecureRandom());
        assert counter.calls == 1;
        for (byte[] invalid : new byte[][]{{2, 1, 1, -128, 2, 2, 3}, {-120, 1, 1},
                {-128, 0}, {-126, 127, 0, 0, 0, 0, 0, 0, 0, 1, 42}}) {
            try { WebSocketWire.readServerFrame(new ByteArrayInputStream(invalid), 2); throw new AssertionError(); }
            catch (IOException expected) { }
        }
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket sender = new Socket(server.getInetAddress(), server.getLocalPort());
             Socket receiver = server.accept()) {
            WebSocketWire.Reader reader = new WebSocketWire.Reader(receiver, 120, 16);
            sender.getOutputStream().write(new byte[]{2, 1, 7, -119, 0});
            assert reader.next().opcode == 9;
            Thread.sleep(180);
            sender.getOutputStream().write(new byte[]{-128, 0});
            try { reader.next(); throw new AssertionError("ping extended deadline"); }
            catch (SocketTimeoutException expected) { }
        }
    }
}

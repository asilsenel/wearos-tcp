package asilsenel.example.app;

import dev.wearos.communication.demo.LoopbackPeer;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.transport.*;
import java.net.DatagramSocket;
import java.util.concurrent.Future;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLHandshakeException;
import dev.wearos.communication.runtime.AdaptiveRuntime;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Runs the app's connection logic against real loopback peers, without an Android runtime. */
public final class PeerConnectionChecks {
    private static final ExecutorService PEERS = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "test-peer");
        thread.setDaemon(true);
        return thread;
    });

    public static void main(String[] args) throws Exception {
        // The JVM reads the default trust store once, so it is chosen before the first connection.
        SSLContext localhost = trustOnlyGeneratedLocalhost();
        legacyCarriesTextBothWays();
        failureKeepsItsReason();
        lostConnectionIsNeverReportedAsSent();
        nothingArrivesAfterDisconnect();
        sessionEchoesTextButNotSensorSamples();
        adaptiveModeConnectsAndEchoes();
        tlsSessionIsValidated(localhost);
        pairAndEcho(localhost, false);
        pairAndEcho(localhost, true);
        check(PeerConnection.canSend(AdaptiveRuntime.State.SWITCHING), "a protocol switch must not refuse messages");
        check(!PeerConnection.canSend(AdaptiveRuntime.State.RECOVERING), "there is no route to send on while recovering");
        connectionThreadsEnd();
    }

    private static void legacyCarriesTextBothWays() throws Exception {
        try (ServerSocket server = listen(); App app = new App(server.getLocalPort(), 1)) {
            app.connect(CommunicationMode.LEGACY_TCP_NEWLINE, "127.0.0.1");
            try (Socket peer = server.accept()) {
                app.awaitStatus("Legacy TCP connected", true);
                AtomicInteger sent = new AtomicInteger();
                app.send("10.0.0.5 is OK", sent::incrementAndGet);
                check("10.0.0.5 is OK".equals(reader(peer).readLine()), "peer did not receive the line");
                await(() -> sent.get() == 1, () -> "a delivered message was not reported as sent");
                peer.getOutputStream().write("hello\n".getBytes(StandardCharsets.UTF_8));
                check("hello".equals(app.messages.poll(3, TimeUnit.SECONDS)), "incoming line was not reported");
            }
            app.awaitStatus("Legacy TCP disconnected", false);
            check(!app.call(app.connection::isConnected), "still connected after the peer closed");
            check(app.call(app.connection::mode) == CommunicationMode.LEGACY_TCP_NEWLINE, "mode was lost before disconnect");
        }
    }

    private static void failureKeepsItsReason() throws Exception {
        ServerSocket closed = listen();
        closed.close();
        for (CommunicationMode mode : new CommunicationMode[]{CommunicationMode.LEGACY_TCP_NEWLINE, CommunicationMode.VERSIONED_TCP_TLS}) {
            try (App app = new App(closed.getLocalPort(), 1)) {
                app.connect(mode, "127.0.0.1");
                app.awaitStatus(mode == CommunicationMode.LEGACY_TCP_NEWLINE ? "Legacy TCP failed: connect failed" : "Session failed: connect failed", false);
            }
        }
    }

    /** The regression that mattered: the OK sound played although nothing had been sent. */
    private static void lostConnectionIsNeverReportedAsSent() throws Exception {
        try (ServerSocket server = listen(); App app = new App(server.getLocalPort(), 1)) {
            AtomicInteger sent = new AtomicInteger();
            app.send("too early", sent::incrementAndGet);
            check(sent.get() == 0 && app.failedSends() == 1, "sending without a connection was not reported as a failure");

            app.connect(CommunicationMode.LEGACY_TCP_NEWLINE, "127.0.0.1");
            Socket peer = server.accept();
            app.awaitStatus("Legacy TCP connected", true);
            int messages = 400;
            for (int i = 0; i < messages; i++) {
                app.send("message " + i, sent::incrementAndGet);
                if (i == messages / 2) { peer.setSoLinger(true, 0); peer.close(); } // Reset, mid-stream.
            }
            await(() -> sent.get() + app.failedSends() == messages + 1, () -> "messages without an outcome: sent=" + sent.get() + " failed=" + app.failedSends());
            check(sent.get() > 0 && app.failedSends() > 1, "the reset did not interrupt the stream: sent=" + sent.get());
            Thread.sleep(100);
            check(sent.get() + app.failedSends() == messages + 1, "a message was reported twice");
        }
    }

    private static void nothingArrivesAfterDisconnect() throws Exception {
        try (ServerSocket server = listen(); App app = new App(server.getLocalPort(), 1)) {
            for (int round = 0; round < 2; round++) { // The second round proves that it can reconnect.
                app.connect(CommunicationMode.LEGACY_TCP_NEWLINE, "127.0.0.1");
                try (Socket peer = server.accept()) {
                    PEERS.execute(() -> { try { while (true) peer.getOutputStream().write("tick\n".getBytes(StandardCharsets.UTF_8)); } catch (IOException ended) { } });
                    check(app.messages.poll(3, TimeUnit.SECONDS) != null, "peer stream did not start");
                    AtomicInteger sent = new AtomicInteger();
                    int statuses = app.call(() -> {
                        app.connection.send("late", sent::incrementAndGet);
                        app.connection.disconnect();
                        app.messages.clear();
                        return app.statuses.size();
                    });
                    Thread.sleep(200);
                    check(app.messages.isEmpty() && app.statuses.size() == statuses && sent.get() == 0, "an ended connection still reported events");
                    check(app.call(app.connection::mode) == null, "mode survived disconnect");
                }
            }
        }
    }

    private static void sessionEchoesTextButNotSensorSamples() throws Exception {
        try (LoopbackPeer peer = new LoopbackPeer(PEERS, "app-check"); App app = new App(1, peer.udpPort())) {
            peer.start();
            app.connect(CommunicationMode.LAB_UDP, "127.0.0.1");
            app.awaitStatus("Validated session active", true);
            app.send(PeerConnection.SENSOR_PREFIX + "1,1,0.0,0.0,9.8,m/s^2", () -> { });
            app.send("10.0.0.5 is OK", () -> { });
            check("10.0.0.5 is OK".equals(app.messages.poll(3, TimeUnit.SECONDS)), "echo was missing or a sensor sample was shown");
        }
    }

    private static void adaptiveModeConnectsAndEchoes() throws Exception {
        try (LoopbackPeer peer = new LoopbackPeer(PEERS, "app-check"); App app = new App(peer.tcpPort(), peer.udpPort())) {
            peer.start();
            app.connect(CommunicationMode.ADAPTIVE_LAB_TCP_UDP, "127.0.0.1");
            await(() -> app.connected && app.status.startsWith("Adaptive active"), () -> "adaptive mode did not become active: " + app.statuses);
            AtomicInteger sent = new AtomicInteger();
            app.send("10.0.0.5 is OK", sent::incrementAndGet);
            String echo = app.messages.poll(3, TimeUnit.SECONDS);
            check("10.0.0.5 is OK".equals(echo), "adaptive echo was " + echo + "; saw " + app.statuses);
            await(() -> sent.get() == 1, () -> "a delivered message was not reported as sent"); // The echo can overtake it.
        }
    }

    private static void pairAndEcho(SSLContext localhost, boolean approve) throws Exception {
        InetAddress local = InetAddress.getLoopbackAddress();
        BlockingQueue<String> display = new LinkedBlockingQueue<>();
        try (SSLServerSocket server = (SSLServerSocket) localhost.getServerSocketFactory().createServerSocket(0, 2, local);
             DatagramSocket data = new DatagramSocket(server.getLocalPort(), local);
             PairingExchange request = new PairingExchange();
             App app = new App(server.getLocalPort(), data.getLocalPort())) {
            server.setSoTimeout(5000);
            Future<DevicePairing> result = PEERS.submit(() -> {
                try (SSLSocket accepted = (SSLSocket) server.accept()) {
                    accepted.setSoTimeout(4000);
                    return PairingExchange.approve(accepted, code -> {
                        try {
                            check(code.equals(display.poll(3, TimeUnit.SECONDS)), "different confirmation code");
                            return approve;
                        } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                    });
                } catch (SSLHandshakeException rejected) {
                    if (approve) throw rejected;
                    return null;
                }
            });
            DevicePairing device;
            try {
                device = request.request(new ProtocolAdapter.Endpoint("localhost", server.getLocalPort(), 5000),
                        (SSLSocketFactory) SSLSocketFactory.getDefault(), app.connection.certificates(), display::add);
            } catch (SSLHandshakeException denied) {
                check(!approve && result.get(4, TimeUnit.SECONDS) == null, "unexpected enrollment failure");
                return;
            }
            check(approve, "unapproved enrollment");
            try (DevicePairing peer = result.get(4, TimeUnit.SECONDS)) {
                PEERS.submit(() -> { DtlsEchoPeer.serve(data, peer, 5000); return null; });
                app.call(() -> { app.connection.connectPaired("localhost", data.getLocalPort(), device); return null; });
                app.awaitStatus("Paired DTLS session active", true);
                app.send("watch", () -> { });
                check("watch".equals(app.messages.poll(3, TimeUnit.SECONDS)), "missing paired DTLS echo");
                app.call(() -> { app.connection.disconnect(); return null; });
                check(device.isRevoked(), "session retained the device secret");
            }
        }
    }

    private static void tlsSessionIsValidated(SSLContext localhost) throws Exception {
        try (LoopbackPeer peer = new LoopbackPeer(PEERS, "app-check");
             SSLServerSocket server = (SSLServerSocket) localhost.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getLoopbackAddress());
             SSLServerSocket secondary = (SSLServerSocket) localhost.getServerSocketFactory().createServerSocket(0, 4, InetAddress.getLoopbackAddress());
             App app = new App(server.getLocalPort(), 1)) {
            peer.start();
            PEERS.execute(() -> decryptTo(server, peer.tcpPort()));
            app.connect(CommunicationMode.VERSIONED_TCP_TLS, "localhost");
            app.awaitStatus("Secure TLS session active", true);
            app.send("10.0.0.5 is OK", () -> { });
            check("10.0.0.5 is OK".equals(app.messages.poll(3, TimeUnit.SECONDS)), "TLS echo was missing");
            app.connect(CommunicationMode.VERSIONED_TCP_TLS, "127.0.0.1"); // Not named by the certificate.
            app.awaitStatus("Session failed: connect failed", false);

            PEERS.execute(() -> decryptTo(secondary, peer.tcpPort()));
            // The certificate names only localhost. The second route must use its own host and port.
            app.call(() -> {
                app.connection.connect(CommunicationMode.ADAPTIVE_SECURE_TCP,
                        "127.0.0.1", server.getLocalPort(), "localhost", secondary.getLocalPort());
                return null;
            });
            await(() -> app.connected && app.status.contains("secondary"),
                    () -> "secure secondary did not become active: " + app.statuses);
            app.send("secure fallback", () -> { });
            check("secure fallback".equals(app.messages.poll(3, TimeUnit.SECONDS)), "secondary TLS echo was missing");
        }
    }

    /** Replaces the default trust store rather than bypassing it: chain and host name are still verified. */
    private static SSLContext trustOnlyGeneratedLocalhost() throws Exception {
        Path directory = Files.createTempDirectory("app-tls-");
        Path keys = directory.resolve("localhost.jks"), log = directory.resolve("keytool.log");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            for (Path file : new Path[]{keys, log, directory}) file.toFile().delete();
        }));
        Process keytool = new ProcessBuilder(System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool",
                "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1",
                "-keystore", keys.toString(), "-storetype", "JKS", "-storepass", "changeit", "-keypass", "changeit")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        check(keytool.waitFor(20, TimeUnit.SECONDS) && keytool.exitValue() == 0, "keytool failed");
        System.setProperty("javax.net.ssl.trustStore", keys.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
        System.setProperty("javax.net.ssl.trustStoreType", "JKS");
        KeyStore store = KeyStore.getInstance("JKS");
        try (InputStream in = Files.newInputStream(keys)) { store.load(in, "changeit".toCharArray()); }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(store, "changeit".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);
        return context;
    }

    private static void connectionThreadsEnd() throws Exception {
        await(() -> connectionThreads().isEmpty(), () -> "threads left after disconnect: " + connectionThreads());
    }

    private static List<String> connectionThreads() {
        List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            String name = thread.getName();
            if (name.startsWith("wear-") || name.startsWith("adaptive-runtime-") || name.endsWith("-reader")) names.add(name);
        }
        return names;
    }

    /** Stands in for a TLS-capable receiver: terminates TLS and relays to the plain loopback peer. */
    private static void decryptTo(SSLServerSocket server, int port) {
        while (true) {
            try {
                Socket secure = server.accept();
                Socket plain = new Socket(InetAddress.getLoopbackAddress(), port);
                PEERS.execute(() -> relay(secure, plain));
                PEERS.execute(() -> relay(plain, secure));
            } catch (IOException ended) { return; }
        }
    }

    private static void relay(Socket from, Socket to) {
        try (Socket source = from; Socket target = to) {
            InputStream in = source.getInputStream();
            OutputStream out = target.getOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = in.read(buffer)) >= 0; ) { out.write(buffer, 0, count); out.flush(); }
        } catch (IOException ended) { }
    }

    private static ServerSocket listen() throws IOException {
        ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        server.setSoTimeout(3000);
        return server;
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        socket.setSoTimeout(3000);
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
    }

    private static void await(Callable<Boolean> condition, Supplier<String> failure) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.call()) {
            if (System.nanoTime() - end >= 0) throw new AssertionError(failure.get());
            Thread.sleep(5);
        }
    }

    private static void check(boolean condition, String failure) { if (!condition) throw new AssertionError(failure); }

    /** Plays the part of MainActivity: a single thread that makes every call and receives every callback. */
    private static final class App implements PeerConnection.Listener, AutoCloseable {
        final ExecutorService main = Executors.newSingleThreadExecutor(task -> new Thread(task, "app-main"));
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final PeerConnection connection;
        volatile String status = "";
        volatile boolean connected;
        private volatile String offMain;

        App(int tcpPort, int udpPort) { connection = new PeerConnection(main, this, tcpPort, udpPort); }

        <T> T call(Callable<T> action) throws Exception { return main.submit(action).get(5, TimeUnit.SECONDS); }
        void connect(CommunicationMode mode, String host) throws Exception { call(() -> { connection.connect(mode, host); return null; }); }
        void send(String text, Runnable onSent) throws Exception { call(() -> { connection.send(text, onSent); return null; }); }

        int failedSends() {
            int count = 0;
            for (String text : statuses) if (text.startsWith("Send failed: ")) count++;
            return count;
        }

        void awaitStatus(String text, boolean connected) throws Exception {
            await(() -> status.equals(text) && this.connected == connected, () -> "expected \"" + text + "\" but saw " + statuses);
        }

        @Override public void onStatus(String text, boolean connected) {
            requireMain();
            statuses.add(text);
            this.connected = connected;
            status = text;
        }
        @Override public void onMessage(String text) { requireMain(); messages.add(text); }
        private void requireMain() { if (!"app-main".equals(Thread.currentThread().getName())) offMain = Thread.currentThread().getName(); }

        @Override public void close() {
            main.execute(connection::disconnect);
            main.shutdown(); // Still runs the disconnect queued above.
            check(offMain == null, "callback arrived on " + offMain);
        }
    }

    private PeerConnectionChecks() { }
}

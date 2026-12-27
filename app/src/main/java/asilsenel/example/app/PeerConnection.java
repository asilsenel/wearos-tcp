package asilsenel.example.app;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.CommunicationError;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.runtime.AdaptiveRuntime;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import dev.wearos.communication.transport.UdpProtocolAdapter;
import dev.wearos.communication.transport.WebSocketProtocolAdapter;
import dev.wearos.communication.transport.DtlsProtocolAdapter;
import dev.wearos.communication.transport.DevicePairing;
import dev.wearos.communication.transport.CertificatePolicy;
import javax.net.ssl.SSLSocketFactory;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The app's one connection to a peer. Builds the transport for the chosen mode, owns its threads,
 * and reports status text and incoming messages. Has no Android types, so JVM checks run it
 * against real sockets.
 *
 * Call it only from the thread behind the {@code main} executor; callbacks arrive there as well.
 * Nothing from an ended connection is reported once disconnect() has returned.
 */
final class PeerConnection {
    interface Listener {
        void onStatus(String text, boolean connected);
        void onMessage(String text);
        default void onCertificate(String host, long expiresAt, boolean renewalDue) { }
        default void onPaired() { }
    }

    /** What the three kinds of connection have in common. */
    private interface Link {
        boolean isConnected();
        void send(byte[] payload, SessionManager.Completion completion);
        void networkChanged(boolean available);
        void close();
    }

    static final int DEFAULT_PORT = 5555;
    /** Sent by the app itself; a peer that echoes everything must not turn samples into messages. */
    static final String SENSOR_PREFIX = "SENSOR/1,";
    private static final int TIMEOUT_MILLIS = 5000;
    private static final int LEGACY_MAX_BYTES = 4096;
    private static final int REMEMBERED_MESSAGES = 256;

    private final CertificatePolicy certificates = new CertificatePolicy();
    CertificatePolicy certificates() { return certificates; }
    private final Executor main;
    private final Listener listener;
    private final int tcpPort;
    private final int udpPort;
    private CommunicationMode mode;
    private Link link;
    private String lastError;
    /** Identifies the current connection; callbacks that carry an older value are dropped. */
    private long generation;

    PeerConnection(Executor main, Listener listener) {
        this(main, listener, DEFAULT_PORT, DEFAULT_PORT);
    }

    PeerConnection(Executor main, Listener listener, int tcpPort, int udpPort) {
        this.main = main;
        this.listener = listener;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
    }

    /** The mode in use from connect() until disconnect(), even if the connection failed; else null. */
    CommunicationMode mode() { return mode; }

    /** True while messages can be sent, which includes a protocol handover in progress. */
    boolean isConnected() { return link != null && link.isConnected(); }

    void connect(CommunicationMode mode, String host) {
        connect(mode, host, tcpPort, host, udpPort);
    }

    void connect(CommunicationMode mode, String host, int primaryPort, String secondHost, int secondPort) {
        start(mode, host, primaryPort, secondHost, secondPort, null);
    }

    void connectPaired(String host, int port, DevicePairing pairing) {
        start(CommunicationMode.PAIRED_DTLS, host, port, host, port, pairing);
    }

    private void start(CommunicationMode mode, String host, int primaryPort, String secondHost, int secondPort,
                       DevicePairing pairing) {
        if (mode == CommunicationMode.PAIRED_DTLS && (pairing == null || pairing.isRevoked()))
            throw new IllegalArgumentException("active pairing required");
        disconnect();
        this.mode = mode;
        this.lastError = null;
        ProtocolAdapter.Endpoint tcp = new ProtocolAdapter.Endpoint(host, primaryPort, TIMEOUT_MILLIS);
        boolean secure = mode == CommunicationMode.ADAPTIVE_SECURE_TCP;
        ProtocolAdapter.Endpoint second = new ProtocolAdapter.Endpoint(secure ? secondHost : host, secondPort, TIMEOUT_MILLIS);
        ProtocolAdapter.Endpoint first = mode == CommunicationMode.LAB_UDP ? second : tcp;
        listener.onStatus("Connecting to " + host + ":" + first.getPort(), false);
        if (mode == CommunicationMode.LEGACY_TCP_NEWLINE) link = new LegacyLink(generation, tcp);
        else if (secure || mode == CommunicationMode.ADAPTIVE_LAB_TCP_UDP)
            link = new AdaptiveLink(generation, mode, tcp, second);
        else link = new SessionLink(generation, mode, first, pairing);
    }

    void disconnect() {
        generation++;
        mode = null;
        Link ended = link;
        link = null;
        if (ended != null) ended.close();
    }

    void networkChanged(boolean available) { if (link != null) link.networkChanged(available); }

    /**
     * Runs {@code onSent} once the text has been handed to the network, which does not prove that
     * the peer received it. A failure is reported as a status instead, so a caller cannot take a
     * lost message for a sent one.
     */
    void send(String text, Runnable onSent) {
        if (link == null) { listener.onStatus("Send failed: not connected", false); return; }
        final long owner = generation;
        link.send(text.getBytes(StandardCharsets.UTF_8), error -> post(owner, () -> {
            if (error == null) onSent.run();
            else listener.onStatus("Send failed: " + error.getMessage(), isConnected());
        }));
    }

    /** One adapter speaking the original newline protocol, without a session. */
    private final class LegacyLink implements Link, ProtocolAdapter.Listener {
        private final long owner;
        private final ExecutorService io = ioExecutor();
        private final ProtocolAdapter adapter = new SocketProtocolAdapter(io);

        LegacyLink(long owner, ProtocolAdapter.Endpoint endpoint) {
            this.owner = owner;
            adapter.configure(CommunicationMode.LEGACY_TCP_NEWLINE.initialConfiguration());
            // The outcome also arrives as an error and a state change, which are reported below.
            adapter.connect(endpoint, this, error -> { });
        }
        @Override public boolean isConnected() { return adapter.state() == ProtocolAdapter.State.CONNECTED; }
        @Override public void send(byte[] payload, SessionManager.Completion completion) {
            adapter.send(new MessageEnvelope(1, "legacy", "app-" + UUID.randomUUID(), 0, System.nanoTime(),
                    payload, LEGACY_MAX_BYTES), completion::onComplete);
        }
        @Override public void networkChanged(boolean available) { }
        @Override public void close() { adapter.close(); io.shutdownNow(); }

        @Override public void onMessage(MessageEnvelope message) { received(owner, message); }
        @Override public void onError(CommunicationError error) { failure(owner, "Legacy TCP: ", error); }
        @Override public void onStateChanged(ProtocolAdapter.State state) {
            if (state == ProtocolAdapter.State.CONNECTED) status(owner, "Legacy TCP connected", true);
            else if (state == ProtocolAdapter.State.DISCONNECTED) status(owner, "Legacy TCP disconnected", false);
            else if (state == ProtocolAdapter.State.FAILED) ended(owner, "Legacy TCP failed");
        }
    }

    /** A validated session on one protocol. */
    private final class SessionLink implements Link, SessionManager.Listener {
        private final long owner;
        private final CommunicationMode mode;
        private final ExecutorService io = ioExecutor();
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(daemons("wear-session-timer"));
        private final SessionManager session;
        private final DevicePairing pairing;
        private final ProtocolAdapter.Endpoint endpoint;

        SessionLink(long owner, CommunicationMode mode, ProtocolAdapter.Endpoint endpoint, DevicePairing pairing) {
            this.pairing = pairing;
            this.endpoint = endpoint;
            this.session = new SessionManager(adapters(io, pairing), System::nanoTime, timer,
                    Runnable::run, this, REMEMBERED_MESSAGES);
            this.owner = owner;
            this.mode = mode;
            // The outcome also arrives as an error and a state change, which are reported below.
            session.start(endpoint, mode.initialConfiguration(), mode.policy(), error -> { });
        }
        @Override public boolean isConnected() {
            SessionManager.State state = session.state();
            return state == SessionManager.State.ACTIVE || state == SessionManager.State.HANDING_OVER;
        }
        @Override public void send(byte[] payload, SessionManager.Completion completion) { session.send(payload, completion); }
        @Override public void networkChanged(boolean available) { }
        @Override public void close() {
            session.close();
            if (pairing != null) pairing.close();
            timer.shutdownNow();
            io.shutdownNow();
        }

        @Override public void onMessage(MessageEnvelope message) { received(owner, message); }
        @Override public void onError(CommunicationError error, SessionManager.Stage stage) { failure(owner, "Session: ", error); }
        @Override public void onStateChanged(SessionManager.State state) {
            if (state == SessionManager.State.ACTIVE) {
                if (mode == CommunicationMode.PAIRED_DTLS) post(owner, listener::onPaired);
                if (mode == CommunicationMode.VERSIONED_TCP_TLS || mode == CommunicationMode.SECURE_WSS)
                    certificateStatus(owner, endpoint);
                String text;
                switch (mode) {
                    case VERSIONED_TCP_TLS: text = "Secure TLS session active"; break;
                    case SECURE_WSS: text = "Secure WSS session active"; break;
                    case PAIRED_DTLS: text = "Paired DTLS session active"; break;
                    default: text = "Validated session active";
                }
                status(owner, text, true);
            } else if (state == SessionManager.State.FAILED) ended(owner, "Session failed");
        }
    }

    /** A session that keeps measuring both protocols, moves between them and reconnects by itself. */
    private final class AdaptiveLink implements Link, AdaptiveRuntime.Listener {
        private final long owner;
        private final ExecutorService io = ioExecutor();
        private final AdaptiveRuntime runtime;
        private final ProtocolAdapter.Endpoint primary, secondary;
        private final boolean secure;

        AdaptiveLink(long owner, CommunicationMode mode, ProtocolAdapter.Endpoint tcp, ProtocolAdapter.Endpoint second) {
            this.owner = owner;
            this.primary = tcp;
            this.secondary = second;
            this.secure = mode == CommunicationMode.ADAPTIVE_SECURE_TCP;
            List<CommunicationConfiguration> configurations = secure
                    ? mode.secureAdaptiveConfigurations() : mode.adaptiveConfigurations();
            runtime = new AdaptiveRuntime(adapters(io, null), System::nanoTime, Arrays.asList(
                    new AdaptiveRuntime.Candidate(secure ? "primary" : "tcp", tcp, configurations.get(0)),
                    new AdaptiveRuntime.Candidate(secure ? "secondary" : "udp", second, configurations.get(1))), mode.policy(), this);
            runtime.start();
        }
        @Override public boolean isConnected() { return canSend(runtime.status().state); }
        @Override public void send(byte[] payload, SessionManager.Completion completion) { runtime.send(payload, completion); }
        @Override public void networkChanged(boolean available) { runtime.networkChanged(available); }
        @Override public void close() { runtime.close(); io.shutdownNow(); }

        @Override public void onMessage(MessageEnvelope message) { received(owner, message); }
        @Override public void onError(CommunicationError error) { failure(owner, "Adaptive: ", error); }
        @Override public void onStatus(AdaptiveRuntime.Status status) {
            if (secure && canSend(status.state))
                certificateStatus(owner, "secondary".equals(status.activeId) ? secondary : primary);
            status(owner, describe(status), canSend(status.state));
        }
    }

    /** While switching, the previous protocol stays in use until the new one has been validated. */
    static boolean canSend(AdaptiveRuntime.State state) {
        return state == AdaptiveRuntime.State.ACTIVE || state == AdaptiveRuntime.State.DEGRADED
                || state == AdaptiveRuntime.State.EVALUATING || state == AdaptiveRuntime.State.SWITCHING;
    }

    private static String describe(AdaptiveRuntime.Status status) {
        StringBuilder text = new StringBuilder("Adaptive ").append(status.state.name().toLowerCase(Locale.ROOT));
        if (status.activeId != null) text.append(" · ").append(status.activeId);
        if (status.reason != null && !status.reason.isEmpty()) text.append(" · ").append(status.reason);
        if (status.quality != null && !Double.isNaN(status.quality.getRttMillis())
                && !Double.isNaN(status.quality.getLossFraction())) {
            text.append(String.format(Locale.US, " · %.0fms RTT %.0f%% loss",
                    status.quality.getRttMillis(), status.quality.getLossFraction() * 100.0));
        } else if (status.state == AdaptiveRuntime.State.CONNECTING || status.state == AdaptiveRuntime.State.EVALUATING) {
            text.append(" · measuring");
        }
        if (status.quality != null && Double.isFinite(status.quality.getGoodputBytesPerSecond()))
            text.append(String.format(Locale.US, " · RX %.0f B/s", status.quality.getGoodputBytesPerSecond()));
        if (status.recoveryAttempts > 1) text.append(" · recovery attempts ").append(status.recoveryAttempts - 1);
        if (status.lastError != null && !status.lastError.isEmpty()) text.append(" · ").append(status.lastError);
        return text.toString();
    }

    private void post(long owner, Runnable action) {
        main.execute(() -> { if (owner == generation) action.run(); });
    }

    private void status(long owner, String text, boolean connected) {
        post(owner, () -> listener.onStatus(text, connected));
    }

    /** Not every error ends the connection: a malformed datagram, for example, is only dropped. */
    private void failure(long owner, String prefix, CommunicationError error) {
        post(owner, () -> {
            lastError = error.getMessage();
            listener.onStatus(prefix + lastError, isConnected());
        });
    }

    /** The state change follows its error at once, so it must repeat the reason or nobody sees it. */
    private void ended(long owner, String text) {
        post(owner, () -> listener.onStatus(lastError == null ? text : text + ": " + lastError, false));
    }

    private void received(long owner, MessageEnvelope message) {
        String text = new String(message.getPayload(), StandardCharsets.UTF_8);
        if (!text.startsWith(SENSOR_PREFIX)) post(owner, () -> listener.onMessage(text));
    }

    private void certificateStatus(long owner, ProtocolAdapter.Endpoint endpoint) {
        Long expiry = certificates.expiresAtMillis(endpoint);
        if (expiry == null) return;
        boolean due = certificates.renewalDue(endpoint, System.currentTimeMillis(), TimeUnit.DAYS.toMillis(30));
        post(owner, () -> listener.onCertificate(endpoint.getHost(), expiry, due));
    }

    private SessionManager.AdapterFactory adapters(ExecutorService io, DevicePairing pairing) {
        return config -> {
            switch (config.getWireMode()) {
                case UDP_ENVELOPE: return new UdpProtocolAdapter(io);
                case DTLS_ENVELOPE: return new DtlsProtocolAdapter(io, pairing);
                case VERSIONED_WEBSOCKET:
                    return new WebSocketProtocolAdapter(io, (SSLSocketFactory) SSLSocketFactory.getDefault(), certificates);
                case VERSIONED_TCP:
                    return new SocketProtocolAdapter(io, (SSLSocketFactory) SSLSocketFactory.getDefault(), certificates);
                default: throw new IllegalArgumentException("unsupported session transport");
            }
        };
    }

    private static ExecutorService ioExecutor() {
        return new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<Runnable>(24),
                daemons("wear-transport"), new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory daemons(String prefix) {
        AtomicInteger count = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + "-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}

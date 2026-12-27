package dev.wearos.communication.demo;

import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.session.SessionWire;
import dev.wearos.communication.transport.WireCodec;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Local-only versioned peer with bounded clients/sessions and deterministic cleanup. */
public final class LoopbackPeer implements AutoCloseable {
    private static final int MAX_CLIENTS = 16;
    private static final int MAX_SESSIONS = 128;
    private static final int MAX_FRAME_BYTES = 1200;
    private static final int MAX_TCP_BODY_BYTES = MAX_FRAME_BYTES - 4;
    private static final int IDLE_TIMEOUT_MILLIS = 2000;
    private final ServerSocket tcp;
    private final DatagramSocket udp;
    private final ExecutorService workers;
    private final String peerId;
    private final Semaphore clientSlots = new Semaphore(MAX_CLIENTS);
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Deque<String> sessionOrder = new ArrayDeque<String>();
    private final Set<String> sessions = new HashSet<String>();
    private final Map<String, Long> highestReceived = new HashMap<String, Long>();
    private final Object sessionLock = new Object();
    private volatile boolean closed;

    public LoopbackPeer(ExecutorService workers, String peerId) throws IOException {
        if (workers == null || peerId == null || peerId.trim().isEmpty()) throw new IllegalArgumentException("peer dependencies required");
        this.workers = workers;
        this.peerId = peerId;
        tcp = new ServerSocket(0, MAX_CLIENTS, InetAddress.getLoopbackAddress());
        udp = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        udp.setSoTimeout(IDLE_TIMEOUT_MILLIS);
    }
    public int tcpPort() { return tcp.getLocalPort(); }
    public int udpPort() { return udp.getLocalPort(); }
    public void start() {
        submit(() -> acceptLoop());
        submit(() -> udpLoop());
    }
    private void acceptLoop() {
        while (!closed) {
            Socket socket = null;
            try {
                socket = tcp.accept();
                if (!clientSlots.tryAcquire()) { closeQuietly(socket); continue; }
                socket.setSoTimeout(IDLE_TIMEOUT_MILLIS);
                socket.setTcpNoDelay(true);
                sockets.add(socket);
                final Socket accepted = socket;
                try { workers.execute(() -> serveTcp(accepted)); }
                catch (RejectedExecutionException rejected) { sockets.remove(accepted); clientSlots.release(); closeQuietly(accepted); }
            } catch (IOException error) { if (!closed) closeQuietly(socket); }
        }
    }
    private void serveTcp(Socket socket) {
        try {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            while (!closed) {
                int length = in.readInt();
                if (length < 1 || length > MAX_TCP_BODY_BYTES) throw new IOException("TCP total frame exceeds 1200 bytes");
                byte[] frame = new byte[length];
                in.readFully(frame);
                byte[] response = WireCodec.encode(respond(WireCodec.decode(frame, MAX_TCP_BODY_BYTES)), MAX_TCP_BODY_BYTES);
                if (response.length > MAX_TCP_BODY_BYTES) throw new IOException("TCP response total frame exceeds 1200 bytes");
                out.writeInt(response.length); out.write(response); out.flush();
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            sockets.remove(socket); clientSlots.release(); closeQuietly(socket);
        }
    }
    private void udpLoop() {
        byte[] buffer = new byte[MAX_FRAME_BYTES + 1];
        while (!closed) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                udp.receive(packet);
                if (packet.getLength() > MAX_FRAME_BYTES) continue;
                MessageEnvelope request;
                try { request = WireCodec.decode(copy(packet), MAX_FRAME_BYTES); }
                catch (RuntimeException malformed) { continue; }
                try {
                    byte[] response = WireCodec.encode(respond(request), MAX_FRAME_BYTES);
                    if (response.length <= MAX_FRAME_BYTES)
                        udp.send(new DatagramPacket(response, response.length, packet.getAddress(), packet.getPort()));
                } catch (RuntimeException malformedResponse) { /* isolate one malformed datagram */ }
            } catch (SocketTimeoutException idle) {
                // Keep the loop interruptible and allow close() to be observed.
            } catch (IOException error) {
                if (!closed) break;
            }
        }
    }
    private MessageEnvelope respond(MessageEnvelope request) {
        if (!SessionWire.isControl(request)) { recordReceived(request); return request; }
        SessionWire.Control control = SessionWire.parse(request);
        if (control.operation == SessionWire.Operation.START && control.response == SessionWire.Response.REQUEST) remember(request.getSessionId());
        return SessionWire.reply(request, peerId, new SessionWire.ResumeState() {
            public void onStart(String sessionId, String peer) { remember(sessionId); }
            public boolean knowsSession(String sessionId, long sequence) { synchronized (sessionLock) { Long highest = highestReceived.get(sessionId); return highest != null && sequence <= highest; } }
        });
    }
    private void remember(String sessionId) {
        synchronized (sessionLock) {
            if (sessions.add(sessionId)) { sessionOrder.addLast(sessionId); highestReceived.put(sessionId, -1L); }
            while (sessionOrder.size() > MAX_SESSIONS) { String evicted = sessionOrder.removeFirst(); sessions.remove(evicted); highestReceived.remove(evicted); }
        }
    }
    private void recordReceived(MessageEnvelope message) {
        synchronized (sessionLock) {
            if (!sessions.contains(message.getSessionId())) return;
            Long current = highestReceived.get(message.getSessionId());
            if (current == null || message.getSequence() > current) highestReceived.put(message.getSessionId(), message.getSequence());
        }
    }
    private void submit(Runnable task) {
        try { workers.execute(task); } catch (RejectedExecutionException rejected) { if (!closed) throw rejected; }
    }
    private static byte[] copy(DatagramPacket packet) { return Arrays.copyOfRange(packet.getData(), packet.getOffset(), packet.getOffset() + packet.getLength()); }
    private static void closeQuietly(Closeable closeable) { if (closeable != null) try { closeable.close(); } catch (IOException ignored) {} }
    public void close() {
        closed = true;
        closeQuietly(tcp);
        udp.close();
        for (Socket socket : sockets) closeQuietly(socket);
        sockets.clear();
    }
}

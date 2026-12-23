package dev.wearos.communication.runtime;

import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.session.SessionWire;
import dev.wearos.communication.transport.WireCodec;
import java.io.*;
import java.net.*;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Small loopback peer for runtime tests; deliberately bounded and fault-injectable. */
final class FaultPeer implements AutoCloseable {
    private final ExecutorService workers = Executors.newFixedThreadPool(6);
    private final Set<Socket> sockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final Queue<String> sessionIds = new ConcurrentLinkedQueue<String>();
    private final Queue<String> applicationPayloads = new ConcurrentLinkedQueue<String>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final SessionWire.ResumeState sessions = new SessionWire.ResumeState() {
        private final ConcurrentMap<String, Boolean> known = new ConcurrentHashMap<String, Boolean>();
        public void onStart(String id, String peer) { if (known.size() < 32) known.put(id, Boolean.TRUE); }
        public boolean knowsSession(String id, long sequence) { return known.containsKey(id); }
    };
    private final ServerSocket tcp;
    private final DatagramSocket udp;
    private volatile long delayMillis;
    private volatile long udpDelayMillis;
    private volatile boolean drop;
    private volatile boolean rejectResume;
    private volatile boolean duplicateEcho;
    private volatile boolean scriptedImpairment;
    private final AtomicInteger dataCounter = new AtomicInteger();

    FaultPeer() throws IOException {
        tcp = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        udp = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        workers.execute(this::acceptTcp);
        workers.execute(this::readUdp);
    }
    int tcpPort() { return tcp.getLocalPort(); }
    int udpPort() { return udp.getLocalPort(); }
    ProtocolAdapter.Endpoint tcpEndpoint() { return tcpEndpoint(250); }
    ProtocolAdapter.Endpoint udpEndpoint() { return udpEndpoint(250); }
    ProtocolAdapter.Endpoint tcpEndpoint(int timeoutMillis) { return new ProtocolAdapter.Endpoint("127.0.0.1", tcpPort(), timeoutMillis); }
    ProtocolAdapter.Endpoint udpEndpoint(int timeoutMillis) { return new ProtocolAdapter.Endpoint("127.0.0.1", udpPort(), timeoutMillis); }
    void delay(long millis) { delayMillis = millis; }
    void udpDelay(long millis) { udpDelayMillis = millis; }
    void drop(boolean value) { drop = value; }
    void rejectResume(boolean value) { rejectResume = value; }
    void duplicateEcho(boolean value) { duplicateEcho = value; }
    void scriptedImpairment(boolean value) { scriptedImpairment = value; }
    void resetTcpClients() { for (Socket socket : sockets) try { socket.close(); } catch (IOException ignored) { } }
    List<String> sessionIds() { return new ArrayList<String>(sessionIds); }
    List<String> applicationPayloads() { return new ArrayList<String>(applicationPayloads); }

    private void acceptTcp() {
        while (running.get()) try {
            final Socket s = tcp.accept();
            if (!running.get() || sockets.size() >= 4) { s.close(); continue; }
            sockets.add(s);
            try { workers.execute(() -> serveTcp(s)); }
            catch (RejectedExecutionException stopped) { sockets.remove(s); s.close(); }
        }
        catch (IOException e) { if (running.get()) throw new AssertionError(e); }
    }
    private void serveTcp(Socket socket) {
        try (Socket s = socket) {
            s.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            while (running.get()) {
                int n;
                try { n = in.readInt(); } catch (EOFException end) { return; }
                if (n < 1 || n > 16384) return;
                byte[] frame = new byte[n]; in.readFully(frame);
                byte[] reply = response(WireCodec.decode(frame, 16384), true);
                if (reply == null) continue;
                DataOutputStream data = new DataOutputStream(out); data.writeInt(reply.length); data.write(reply); data.flush();
                if (duplicateEcho && !SessionWire.isControl(WireCodec.decode(frame, 16384))) {
                    data.writeInt(reply.length); data.write(reply); data.flush();
                }
            }
        } catch (IOException ignored) { } finally { sockets.remove(socket); try { socket.close(); } catch (IOException ignored) { } }
    }
    private void readUdp() {
        byte[] buffer = new byte[2048];
        while (running.get()) try {
            DatagramPacket p = new DatagramPacket(buffer, buffer.length); udp.receive(p);
            byte[] frame = new byte[p.getLength()]; System.arraycopy(p.getData(), p.getOffset(), frame, 0, p.getLength());
            byte[] reply = response(WireCodec.decode(frame, 1200), false);
            if (reply != null) udp.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
        } catch (IOException ignored) { }
    }
    private byte[] response(MessageEnvelope message, boolean tcpTransport) throws IOException {
        if (drop) return null;
        record(sessionIds, message.getSessionId());
        if (!SessionWire.isControl(message)) record(applicationPayloads, new String(message.getPayload(), java.nio.charset.StandardCharsets.UTF_8));
        long wait = tcpTransport ? delayMillis : udpDelayMillis;
        if (scriptedImpairment && !SessionWire.isControl(message)) {
            int index = dataCounter.incrementAndGet();
            if (index % 5 == 0) return null;
            wait += new int[]{0, 15, 35, 5}[index % 4];
        }
        if (wait > 0) try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        MessageEnvelope reply;
        if (SessionWire.isControl(message)) {
            SessionWire.Control control = SessionWire.parse(message);
            if (control.operation == SessionWire.Operation.RESUME && rejectResume)
                return WireCodec.encode(SessionWire.reject(message, "fault-injected resume rejection"), message.getMaxEncodedBytes());
            reply = SessionWire.reply(message, "fault-peer", sessions);
            if (control.operation == SessionWire.Operation.RESUME && SessionWire.parse(reply).response == SessionWire.Response.REJECT)
                reply = SessionWire.reject(message, "unknown session");
        } else {
            reply = new MessageEnvelope(message.getVersion(), message.getSessionId(), message.getMessageId(),
                    message.getSequence(), message.getCreatedAtNanos(), message.getPayload(), message.getMaxEncodedBytes());
        }
        return WireCodec.encode(reply, message.getMaxEncodedBytes());
    }
    private static void record(Queue<String> trace, String value) {
        trace.add(value);
        while (trace.size() > 4096) trace.poll();
    }
    @Override public void close() {
        if (!running.compareAndSet(true, false)) return;
        try { tcp.close(); } catch (IOException ignored) { }
        udp.close(); workers.shutdownNow();
        for (Socket socket : sockets) try { socket.close(); } catch (IOException ignored) { }
        try { workers.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}

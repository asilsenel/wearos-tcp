package dev.wearos.communication.runtime;

import dev.wearos.communication.*;
import dev.wearos.communication.intelligence.AdaptiveSelector;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.session.SessionWire;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import dev.wearos.communication.transport.WireCodec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.Stream;
import javax.net.ssl.*;

/** Security/runtime integration checks: real loopback TLS sockets and session handover. */
public final class SecureRuntimeChecks {
    public static void main(String[] args) throws Exception {
        tlsEndpointValidation();
        secureHandoverAndRollback();
        securePolicyAndPeerValidationFailures();
        System.out.println("SecureRuntimeChecks passed scenarios=3");
    }

    private static void tlsEndpointValidation() throws Exception {
        SecurePeer trusted = null, untrusted = null; ExecutorService io = Executors.newCachedThreadPool();
        try {
            trusted = SecurePeer.create("trusted-peer");
            untrusted = SecurePeer.create("other-peer");
            CommunicationConfiguration cfg = config();
            SocketProtocolAdapter wrongHost = new SocketProtocolAdapter(io, trusted.clientContext.getSocketFactory());
            wrongHost.configure(cfg); AtomicReference<CommunicationError> wrong = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            wrongHost.connect(endpoint("127.0.0.1", trusted.port()), new Noop(), e -> { wrong.set(e); done.countDown(); });
            check(done.await(4, TimeUnit.SECONDS), "wrong-host TLS timeout");
            check(wrong.get() != null && wrong.get().getCode() == CommunicationError.Code.SECURITY, "wrong hostname accepted");
            wrongHost.close();

            SocketProtocolAdapter untrustedAdapter = new SocketProtocolAdapter(io, trusted.clientContext.getSocketFactory());
            untrustedAdapter.configure(cfg); AtomicReference<CommunicationError> rejected = new AtomicReference<>();
            CountDownLatch rejectedDone = new CountDownLatch(1);
            untrustedAdapter.connect(endpoint("localhost", untrusted.port()), new Noop(), e -> { rejected.set(e); rejectedDone.countDown(); });
            check(rejectedDone.await(4, TimeUnit.SECONDS), "untrusted TLS timeout");
            check(rejected.get() != null && rejected.get().getCode() == CommunicationError.Code.SECURITY, "untrusted certificate accepted");
            untrustedAdapter.close();
        } finally { close(trusted); close(untrusted); io.shutdownNow(); }
    }

    private static void secureHandoverAndRollback() throws Exception {
        SecurePeer source = null, target = null; ExecutorService io = Executors.newFixedThreadPool(6);
        AdaptiveRuntime runtime = null;
        try {
            SecurePeer.ResumeStore shared = new SecurePeer.ResumeStore();
            source = SecurePeer.create("shared-peer", shared); target = SecurePeer.create("shared-peer", shared);
            SSLContext combined = SecurePeer.combinedClientContext(source, target); source.clientContext = combined; target.clientContext = combined;
            List<String> messages = new CopyOnWriteArrayList<>(); List<AdaptiveRuntime.Status> statuses = new CopyOnWriteArrayList<>();
            AdaptiveRuntime.Candidate a = candidate("source", source); AdaptiveRuntime.Candidate b = candidate("target", target);
            runtime = runtime(io, Arrays.asList(a, b), Arrays.asList(source, target), messages, statuses);
            final AdaptiveRuntime checked = runtime;
            checked.start(); await(() -> active(checked, "source"), 6000, "secure source active");
            send(checked, "before-handover", messages);
            // Target TLS succeeds, but its authenticated RESUME negotiation is rejected.
            target.rejectResume = true; source.delayMillis = 180;
            await(() -> hasReason(statuses, "handover rejected"), 10000, "target negotiation rollback");
            check("source".equals(checked.status().activeId) && checked.status().handovers == 0, "failed target was not rolled back to source");
            target.rejectResume = false; target.delayMillis = 0;
            await(() -> active(checked, "target") && checked.status().handovers > 0, 10000, "secure target handover");
            send(checked, "after-handover", messages);
            check(messages.contains("before-handover") && messages.contains("after-handover"), "TLS application echo did not continue");
            send(checked, "after-rollback", messages);
        } finally { if (runtime != null) { runtime.close(); runtime.awaitTermination(4000, TimeUnit.MILLISECONDS); } close(source); close(target); io.shutdownNow(); }
    }

    private static void securePolicyAndPeerValidationFailures() throws Exception {
        SecurePeer mismatch = null; ExecutorService io = Executors.newFixedThreadPool(3); AdaptiveRuntime runtime = null;
        try {
            mismatch = SecurePeer.create("unexpected-peer");
            List<AdaptiveRuntime.Status> statuses = new CopyOnWriteArrayList<>();
            CommunicationConfiguration insecure = new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.BEST_EFFORT, 1200, 8, 4096);
            runtime = runtime(io, Collections.singletonList(new AdaptiveRuntime.Candidate("insecure", mismatch.endpoint(), insecure)), Collections.singletonList(mismatch), new CopyOnWriteArrayList<>(), statuses);
            final AdaptiveRuntime checked = runtime;
            checked.start(); await(() -> checked.status().state == AdaptiveRuntime.State.FAILED, 6000, "no secure recovery candidate");
            check(checked.status().lastError != null && checked.status().lastError.contains("INELIGIBLE"), "insecure fallback was not rejected");
        } finally { if (runtime != null) { runtime.close(); runtime.awaitTermination(4000, TimeUnit.MILLISECONDS); } close(mismatch); io.shutdownNow(); }
    }

    private static AdaptiveRuntime runtime(ExecutorService io, List<AdaptiveRuntime.Candidate> candidates, List<SecurePeer> peers, List<String> messages, List<AdaptiveRuntime.Status> statuses) {
        AtomicInteger creates = new AtomicInteger();
        return new AdaptiveRuntime(c -> new SocketProtocolAdapter(io, peers.get(creates.getAndIncrement() % peers.size()).clientContext.getSocketFactory()), System::nanoTime, candidates,
                new CommunicationPolicy(true, false, true, CommunicationConfiguration.Delivery.BEST_EFFORT), new AdaptiveRuntime.Listener() {
                    public void onStatus(AdaptiveRuntime.Status s) { statuses.add(s); }
                    public void onMessage(MessageEnvelope m) { messages.add(new String(m.getPayload(), StandardCharsets.UTF_8)); }
                    public void onError(CommunicationError e) { }
                }, new AdaptiveRuntime.Settings(40, 180, 100, 3, 5, 5000, 20, 100), new AdaptiveSelector(System::nanoTime,
                        new AdaptiveSelector.Weights(3, 2, 4, 1), new AdaptiveSelector.Scales(100, 30, .1, 100_000),
                        700_000_000L, .02, .02, 100_000_000L, 0L, .01), new Random(17));
    }

    private static AdaptiveRuntime.Candidate candidate(String id, SecurePeer peer) {
        return new AdaptiveRuntime.Candidate(id, peer.endpoint(), config());
    }

    private static CommunicationConfiguration config() { return new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP, CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED, CommunicationConfiguration.Delivery.BEST_EFFORT, 1200, 8, 4096); }
    private static ProtocolAdapter.Endpoint endpoint(String host, int port) { return new ProtocolAdapter.Endpoint(host, port, 1500); }
    private static boolean active(AdaptiveRuntime r, String id) { return id.equals(r.status().activeId) && r.status().state == AdaptiveRuntime.State.ACTIVE && r.status().quality != null; }
    private static boolean hasReason(List<AdaptiveRuntime.Status> ss, String s) { for (AdaptiveRuntime.Status x : ss) if (x.reason != null && x.reason.contains(s)) return true; return false; }
    private static void send(AdaptiveRuntime r, String value, List<String> messages) throws Exception { CountDownLatch done = new CountDownLatch(1); AtomicReference<CommunicationError> error = new AtomicReference<>(); r.send(value.getBytes(StandardCharsets.UTF_8), e -> { error.set(e); done.countDown(); }); check(done.await(4, TimeUnit.SECONDS) && error.get() == null, "application send failed"); await(() -> messages.contains(value), 4_000, "application echo " + value); }
    private static void await(Callable<Boolean> condition, long millis, String label) throws Exception { long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis); while (System.nanoTime() < end) { if (condition.call()) return; Thread.sleep(20); } throw new AssertionError("timeout: " + label); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void close(AutoCloseable c) { if (c != null) try { c.close(); } catch (Exception ignored) { } }
    private SecureRuntimeChecks() { }
    private static final class Noop implements ProtocolAdapter.Listener { public void onMessage(MessageEnvelope m) {} public void onStateChanged(ProtocolAdapter.State s) {} public void onError(CommunicationError e) {} }
}

final class SecurePeer implements AutoCloseable {
    SSLContext clientContext; private final SSLServerSocket server; private final ExecutorService workers = Executors.newCachedThreadPool();
    static final class ResumeStore implements SessionWire.ResumeState { final Set<String> ids = ConcurrentHashMap.newKeySet(); public void onStart(String id, String peer) { ids.add(id); } public boolean knowsSession(String id, long sequence) { return ids.contains(id); } }
    private final ResumeStore sessions;
    volatile long delayMillis; volatile boolean rejectResume; private volatile boolean running = true;
    private SecurePeer(SSLContext client, SSLServerSocket server, ResumeStore sessions) { clientContext = client; this.server = server; this.sessions = sessions; workers.execute(this::accept); }
    static SecurePeer create(String peerId) throws Exception { return create(peerId, new ResumeStore()); }
    static SecurePeer create(String peerId, ResumeStore sessions) throws Exception {
        Path dir = Files.createTempDirectory("secure-runtime-"); Path key=dir.resolve("server.jks"), cert=dir.resolve("server.cer"), trust=dir.resolve("trust.jks");
        runKeytool("-genkeypair","-alias","server","-keyalg","RSA","-keystore",key.toString(),"-storepass","changeit","-keypass","changeit","-dname","CN=localhost","-ext","SAN=dns:localhost","-validity","1","-noprompt");
        runKeytool("-exportcert","-alias","server","-keystore",key.toString(),"-storepass","changeit","-rfc","-file",cert.toString()); runKeytool("-importcert","-alias","server","-keystore",trust.toString(),"-storepass","changeit","-file",cert.toString(),"-noprompt");
        SSLContext serverContext=context(key, null); SSLContext clientContext=context(null, trust); SSLServerSocket s=(SSLServerSocket)serverContext.getServerSocketFactory().createServerSocket(0,8,InetAddress.getLoopbackAddress());
        SecurePeer peer=new SecurePeer(clientContext,s,sessions); peer.peerId=peerId; peer.temp=dir; peer.cert=cert; return peer;
    }
    private String peerId="secure-peer"; private Path temp, cert;
    ProtocolAdapter.Endpoint endpoint() { return new ProtocolAdapter.Endpoint("localhost", server.getLocalPort(), 1200); }
    int port() { return server.getLocalPort(); }
    static SSLContext combinedClientContext(SecurePeer a, SecurePeer b) throws Exception {
        Path trust=Files.createTempFile("secure-runtime-trust-", ".jks");
        Files.deleteIfExists(trust);
        runKeytool("-importcert","-alias","a","-keystore",trust.toString(),"-storepass","changeit","-file",a.cert.toString(),"-noprompt");
        runKeytool("-importcert","-alias","b","-keystore",trust.toString(),"-storepass","changeit","-file",b.cert.toString(),"-noprompt");
        SSLContext context=context(null, trust); Files.deleteIfExists(trust); return context;
    }
    private void accept() { while(running) try { final SSLSocket s=(SSLSocket)server.accept(); workers.execute(() -> serve(s)); } catch(IOException e) { if(running) throw new AssertionError(e); } }
    private void serve(SSLSocket s) { try(SSLSocket socket=s) { socket.setSoTimeout(3000); socket.startHandshake(); DataInputStream in=new DataInputStream(new BufferedInputStream(socket.getInputStream())); DataOutputStream out=new DataOutputStream(new BufferedOutputStream(socket.getOutputStream())); while(running) { int n; try { n=in.readInt(); } catch(EOFException e) { return; } if(n<1||n>8192) return; byte[] frame=new byte[n]; in.readFully(frame); MessageEnvelope m=WireCodec.decode(frame,8192); if(delayMillis>0) Thread.sleep(delayMillis); MessageEnvelope reply; if(SessionWire.isControl(m)) { SessionWire.Control c=SessionWire.parse(m); reply=(c.operation==SessionWire.Operation.RESUME&&rejectResume)?SessionWire.reject(m,"rejected"):SessionWire.reply(m,peerId,sessions); } else reply=new MessageEnvelope(m.getVersion(),m.getSessionId(),m.getMessageId(),m.getSequence(),m.getCreatedAtNanos(),m.getPayload(),m.getMaxEncodedBytes()); byte[] encoded=WireCodec.encode(reply,m.getMaxEncodedBytes()); out.writeInt(encoded.length); out.write(encoded); out.flush(); } } catch(Exception ignored) {} }
    public void close() { if(!running)return; running=false; try{server.close();}catch(IOException ignored){} workers.shutdownNow(); try{workers.awaitTermination(2,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();} if(temp!=null) try(Stream<Path> p=Files.walk(temp)){p.sorted((a,b)->b.compareTo(a)).forEach(x->{try{Files.deleteIfExists(x);}catch(IOException ignored){}});}catch(IOException ignored){} }
    private static SSLContext context(Path key, Path trust) throws Exception { KeyManager[] km=null; TrustManager[] tm=null; if(key!=null){KeyStore k=KeyStore.getInstance("JKS");try(InputStream in=Files.newInputStream(key)){k.load(in,"changeit".toCharArray());}KeyManagerFactory f=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());f.init(k,"changeit".toCharArray());km=f.getKeyManagers();} if(trust!=null){KeyStore t=KeyStore.getInstance("JKS");try(InputStream in=Files.newInputStream(trust)){t.load(in,"changeit".toCharArray());}TrustManagerFactory f=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());f.init(t);tm=f.getTrustManagers();} SSLContext c=SSLContext.getInstance("TLS");c.init(km,tm,null);return c; }
    private static void runKeytool(String... args) throws Exception { String exe=System.getProperty("java.home")+File.separator+"bin"+File.separator+"keytool"; String[] cmd=new String[args.length+2];cmd[0]=exe;cmd[1]="-J-Duser.language=en";System.arraycopy(args,0,cmd,2,args.length);Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();if(!p.waitFor(10,TimeUnit.SECONDS)||p.exitValue()!=0)throw new IOException("keytool failed");p.destroy(); }
}

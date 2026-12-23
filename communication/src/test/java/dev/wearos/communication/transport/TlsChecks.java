package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import javax.net.ssl.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.KeyStore;
import java.util.concurrent.*;

/** Generates a short-lived localhost certificate with the installed JDK keytool. */
public final class TlsChecks {
    public static void main(String[] args) throws Exception {
        // Makes a JDK peer report a TCP close without close_notify as an error instead of end of stream.
        System.setProperty("com.sun.net.ssl.requireCloseNotify", "true");
        Path dir=Files.createTempDirectory("comm-tls-");
        ExecutorService pool=null; ExecutorService untrustedPool=null; SSLServerSocket server=null; SSLServerSocket untrusted=null;
        SocketProtocolAdapter good=null, wrong=null, rejected=null;
        CountDownLatch release=new CountDownLatch(1);
        try {
            Path key=dir.resolve("server.jks"), cert=dir.resolve("server.cer"), trust=dir.resolve("trust.jks");
            run("-genkeypair","-alias","server","-keyalg","RSA","-keystore",key.toString(),"-storepass","changeit","-keypass","changeit","-dname","CN=localhost","-ext","SAN=dns:localhost","-validity","1","-noprompt");
            run("-exportcert","-alias","server","-keystore",key.toString(),"-storepass","changeit","-rfc","-file",cert.toString());
            run("-importcert","-alias","server","-keystore",trust.toString(),"-storepass","changeit","-file",cert.toString(),"-noprompt");
            SSLContext serverContext=context(key,"changeit","changeit",null);
            SSLContext clientContext=context(null,null,null,trust);
            server=(SSLServerSocket)serverContext.getServerSocketFactory().createServerSocket(0,8,InetAddress.getLoopbackAddress());
            pool=Executors.newCachedThreadPool();
            final SSLServerSocket trustedServer=server;
            pool.execute(()->serve(trustedServer,release));
            CommunicationConfiguration cfg=new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED,CommunicationConfiguration.Delivery.RELIABLE,1200,4,4800);
            good=new SocketProtocolAdapter(pool,clientContext.getSocketFactory());
            good.configure(cfg); CountDownLatch connected=new CountDownLatch(1); final CommunicationError[] error={null};
            CountDownLatch echoed=new CountDownLatch(1); final boolean[] connectedFlag={false};
            good.connect(new ProtocolAdapter.Endpoint("localhost",server.getLocalPort(),2000),new NoopListener(connected,error,connectedFlag,echoed),e->{if(e!=null)error[0]=e;});
            assert connected.await(3,TimeUnit.SECONDS); assert error[0]==null; assert good.capabilities().hasAuthenticatedEncryption();
            good.send(new MessageEnvelope(1,"tls-session","tls-message",1,0,new byte[]{7,8},1196),e->{if(e!=null)error[0]=e;});
            assert echoed.await(3,TimeUnit.SECONDS); assert error[0]==null; release.countDown(); good.close();
            wrong=new SocketProtocolAdapter(pool,clientContext.getSocketFactory()); wrong.configure(cfg); CountDownLatch failed=new CountDownLatch(1); final boolean[] wrongConnected={false}; final CommunicationError[] wrongError={null};
            wrong.connect(new ProtocolAdapter.Endpoint("127.0.0.1",server.getLocalPort(),2000),new NoopListener(new CountDownLatch(0),wrongError,wrongConnected,new CountDownLatch(0)),e->{wrongError[0]=e;failed.countDown();});
            assert failed.await(3,TimeUnit.SECONDS); assert wrongError[0]!=null && wrongError[0].getCode()==CommunicationError.Code.SECURITY; assert !wrongConnected[0]; assert !wrong.capabilities().hasAuthenticatedEncryption(); wrong.close(); server.close();
            stalledPeerCannotOutliveDeadlineOrClose(serverContext,clientContext,pool);
            closeSendsCloseNotify(serverContext,clientContext,pool);
            // A different certificate must fail even when the hostname is correct.
            Path otherKey=dir.resolve("other.jks");
            run("-genkeypair","-alias","other","-keyalg","RSA","-keystore",otherKey.toString(),"-storepass","changeit","-keypass","changeit","-dname","CN=localhost","-ext","SAN=dns:localhost","-validity","1","-noprompt");
            untrusted=(SSLServerSocket)context(otherKey,"changeit","changeit",null).getServerSocketFactory().createServerSocket(0,8,InetAddress.getLoopbackAddress());
            untrustedPool=Executors.newCachedThreadPool(); final SSLServerSocket untrustedServer=untrusted; untrustedPool.execute(()->serve(untrustedServer,new CountDownLatch(0)));
            rejected=new SocketProtocolAdapter(untrustedPool,clientContext.getSocketFactory()); rejected.configure(cfg); CountDownLatch untrustedFailed=new CountDownLatch(1); final CommunicationError[] untrustedError={null}; final boolean[] untrustedConnected={false};
            rejected.connect(new ProtocolAdapter.Endpoint("localhost",untrusted.getLocalPort(),2000),new NoopListener(new CountDownLatch(0),untrustedError,untrustedConnected,new CountDownLatch(0)),e->{untrustedError[0]=e;untrustedFailed.countDown();});
            assert untrustedFailed.await(3,TimeUnit.SECONDS); assert untrustedError[0]!=null && untrustedError[0].getCode()==CommunicationError.Code.SECURITY; assert !untrustedConnected[0]; assert !rejected.capabilities().hasAuthenticatedEncryption();
        } finally { release.countDown(); if(good!=null)good.close(); if(wrong!=null)wrong.close(); if(rejected!=null)rejected.close(); if(server!=null)try{server.close();}catch(IOException ignored){} if(untrusted!=null)try{untrusted.close();}catch(IOException ignored){} if(pool!=null)pool.shutdownNow(); if(untrustedPool!=null)untrustedPool.shutdownNow(); try(java.util.stream.Stream<Path> paths=Files.walk(dir)){paths.sorted((a,b)->b.compareTo(a)).forEach(p->{try{Files.deleteIfExists(p);}catch(IOException ignored){}});}}
    }
    /** SSLSocket.close() waits for a write in progress, so neither a deadline nor a caller may depend on it. */
    private static void stalledPeerCannotOutliveDeadlineOrClose(SSLContext serverContext, SSLContext clientContext, ExecutorService pool) throws Exception {
        MessageEnvelope blocked = new MessageEnvelope(1, "tls-session", "blocked", 1, 0, new byte[18_000_000], 20_000_000);
        for (boolean closeEarly : new boolean[]{false, true}) {
            try (SSLServerSocket server = listen(serverContext)) {
                Future<SSLSocket> peer = pool.submit(() -> accept(server)); // Never reads.
                SocketProtocolAdapter adapter = connect(clientContext, pool, server, closeEarly ? 5000 : 300, 20_000_000);
                CompletableFuture<CommunicationError.Code> sent = new CompletableFuture<>();
                adapter.send(blocked, error -> sent.complete(error == null ? null : error.getCode()));
                try {
                    if (closeEarly) {
                        Thread.sleep(300);
                        check(!sent.isDone(), "the peer did not stall the write");
                        long start = System.nanoTime();
                        pool.submit(adapter::close).get(2, TimeUnit.SECONDS);
                        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                        check(millis < 200, "close waited " + millis + " ms for the stalled write");
                    }
                    CommunicationError.Code result = sent.get(3, TimeUnit.SECONDS);
                    check(result == (closeEarly ? CommunicationError.Code.CLOSED : CommunicationError.Code.TIMEOUT), "stalled TLS write ended with " + result);
                } catch (TimeoutException stuck) {
                    throw new AssertionError(closeEarly ? "close blocked behind the stalled TLS write" : "the write deadline did not end the stalled TLS write");
                } finally { peer.get(3, TimeUnit.SECONDS).close(); }
            }
        }
    }

    private static void closeSendsCloseNotify(SSLContext serverContext, SSLContext clientContext, ExecutorService pool) throws Exception {
        try (SSLServerSocket server = listen(serverContext)) {
            Future<Integer> read = pool.submit(() -> { try (SSLSocket peer = accept(server)) { return peer.getInputStream().read(); } });
            connect(clientContext, pool, server, 1000, 1200).close();
            check(read.get(3, TimeUnit.SECONDS) == -1, "peer did not see an orderly end of stream");
        }
    }

    private static SSLServerSocket listen(SSLContext context) throws IOException {
        return (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 8, InetAddress.getLoopbackAddress());
    }

    private static SSLSocket accept(SSLServerSocket server) throws IOException {
        SSLSocket socket = (SSLSocket) server.accept();
        socket.startHandshake();
        return socket;
    }

    private static SocketProtocolAdapter connect(SSLContext context, ExecutorService pool, SSLServerSocket server, int timeoutMillis, int maxBytes) throws Exception {
        SocketProtocolAdapter adapter = new SocketProtocolAdapter(pool, context.getSocketFactory());
        adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP, CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED, CommunicationConfiguration.Delivery.RELIABLE, maxBytes, 1, maxBytes));
        CompletableFuture<String> connected = new CompletableFuture<>();
        adapter.connect(new ProtocolAdapter.Endpoint("localhost", server.getLocalPort(), timeoutMillis), new NoopListener(new CountDownLatch(0), new CommunicationError[1], new boolean[1], new CountDownLatch(0)), error -> connected.complete(error == null ? "" : error.getMessage()));
        String failure = connected.get(3, TimeUnit.SECONDS);
        check(failure.isEmpty(), "TLS connect failed: " + failure);
        return adapter;
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    private static SSLContext context(Path key,String pass,String keyPass,Path trust) throws Exception {
        KeyManager[] km=null; TrustManager[] tm=null;
        if(key!=null){KeyStore ks=KeyStore.getInstance("JKS");try(InputStream in=Files.newInputStream(key)){ks.load(in,pass.toCharArray());}KeyManagerFactory f=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());f.init(ks,keyPass.toCharArray());km=f.getKeyManagers();}
        if(trust!=null){KeyStore ts=KeyStore.getInstance("JKS");try(InputStream in=Files.newInputStream(trust)){ts.load(in,"changeit".toCharArray());}TrustManagerFactory f=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());f.init(ts);tm=f.getTrustManagers();}
        SSLContext c=SSLContext.getInstance("TLS");c.init(km,tm,null);return c;
    }
    private static void serve(SSLServerSocket server,CountDownLatch release){try{while(!server.isClosed()){SSLSocket s=(SSLSocket)server.accept();s.setSoTimeout(2000);s.startHandshake();try{InputStream in=s.getInputStream();OutputStream out=s.getOutputStream();byte[] h=new byte[4];while(release.getCount()>0){int n=in.read(h);if(n<0)break;if(n!=4)continue;int length=((h[0]&255)<<24)|((h[1]&255)<<16)|((h[2]&255)<<8)|(h[3]&255);if(length<1||length>1196)break;byte[] frame=new byte[length];int p=0;while(p<length){int read=in.read(frame,p,length-p);if(read<0)break;p+=read;}if(p!=length)break;out.write(h);out.write(frame);out.flush();}}finally{s.close();}}}catch(IOException ignored){}}
    private static void run(String... args)throws Exception{String key=System.getProperty("java.home")+File.separator+"bin"+File.separator+"keytool";String[] cmd=new String[args.length+2];cmd[0]=key;cmd[1]="-J-Duser.language=en";System.arraycopy(args,0,cmd,2,args.length);Process p=new ProcessBuilder(cmd).redirectErrorStream(true).start();try{if(!p.waitFor(10,TimeUnit.SECONDS))throw new IOException("keytool timeout");if(p.exitValue()!=0)throw new IOException("keytool failed: "+new String(read(p.getInputStream()),"UTF-8"));}finally{try{p.getInputStream().close();}catch(IOException ignored){}try{p.getErrorStream().close();}catch(IOException ignored){}try{p.getOutputStream().close();}catch(IOException ignored){}}}
    private static byte[] read(InputStream in)throws IOException{ByteArrayOutputStream b=new ByteArrayOutputStream();byte[] x=new byte[256];int n;while((n=in.read(x))!=-1)b.write(x,0,n);return b.toByteArray();}
    private static final class NoopListener implements ProtocolAdapter.Listener {final CountDownLatch latch,echoed;final CommunicationError[] error;final boolean[] connected;NoopListener(CountDownLatch l,CommunicationError[] e,boolean[] c,CountDownLatch echoed){latch=l;error=e;connected=c;this.echoed=echoed;}public void onMessage(MessageEnvelope m){echoed.countDown();}public void onStateChanged(ProtocolAdapter.State s){if(s==ProtocolAdapter.State.CONNECTED){connected[0]=true;latch.countDown();}}public void onError(CommunicationError e){error[0]=e;}}
}

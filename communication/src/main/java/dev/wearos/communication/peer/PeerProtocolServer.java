package dev.wearos.communication.peer;

import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.session.SessionWire;
import dev.wearos.communication.transport.WireCodec;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.Collections;
import java.util.Set;

/** Small real loopback peer for adapter interoperability tests. It accepts versioned plain TCP only. */
public final class PeerProtocolServer implements AutoCloseable {
    private static final int MAX_FRAME_BYTES = 1200;
    private final ServerSocket server; private final ExecutorService executor; private final String peerId; private final Semaphore connections=new Semaphore(16); private final ResumeSessions sessions=new ResumeSessions(128); private final Set<Socket> accepted=Collections.synchronizedSet(Collections.newSetFromMap(new ConcurrentHashMap<Socket,Boolean>())); private volatile boolean closed; private boolean started;
    public PeerProtocolServer(int port, ExecutorService executor, String peerId) throws IOException {
        if(executor==null||peerId==null||peerId.trim().isEmpty())throw new NullPointerException();
        this.server=new ServerSocket(port,16,InetAddress.getLoopbackAddress());this.executor=executor;this.peerId=peerId;
    }
    public int getPort(){return server.getLocalPort();}
    public synchronized void start(){if(started||closed)return;started=true;try{executor.execute(()->acceptLoop());}catch(RejectedExecutionException ignored){started=false;}}
    private void acceptLoop(){while(!closed){Socket s=null;try{s=server.accept();if(!connections.tryAcquire()){s.close();continue;}final Socket acceptedSocket=s;accepted.add(acceptedSocket);try{executor.execute(()->{try{serve(acceptedSocket);}finally{accepted.remove(acceptedSocket);connections.release();}});}catch(RejectedExecutionException rejected){accepted.remove(acceptedSocket);connections.release();acceptedSocket.close();}}catch(IOException e){if(s!=null)try{s.close();}catch(IOException ignored){}if(!closed)break;}}}
    private void serve(Socket s){try{s.setSoTimeout(30000);s.setTcpNoDelay(true);InputStream in=s.getInputStream();OutputStream out=new BufferedOutputStream(s.getOutputStream());byte[] h=new byte[4];while(!closed){readFully(in,h);int n=((h[0]&255)<<24)|((h[1]&255)<<16)|((h[2]&255)<<8)|(h[3]&255);if(n<1||n>MAX_FRAME_BYTES-4)throw new IOException("invalid peer frame");byte[] f=new byte[n];readFully(in,f);MessageEnvelope m=WireCodec.decode(f,MAX_FRAME_BYTES-4);if(SessionWire.isControl(m)){SessionWire.Control c=SessionWire.parse(m);if(c.response==SessionWire.Response.REQUEST){MessageEnvelope ack=SessionWire.reply(m,peerId,sessions);byte[] a=WireCodec.encode(ack,MAX_FRAME_BYTES-4);if(a.length>MAX_FRAME_BYTES-4)throw new IOException("peer response exceeds frame bound");DataOutputStream d=new DataOutputStream(out);d.writeInt(a.length);d.write(a);d.flush();}}else{sessions.observe(m);byte[] a=WireCodec.encode(m,MAX_FRAME_BYTES-4);if(a.length>MAX_FRAME_BYTES-4)throw new IOException("peer response exceeds frame bound");DataOutputStream d=new DataOutputStream(out);d.writeInt(a.length);d.write(a);d.flush();}}}catch(IOException ignored){}catch(IllegalArgumentException ignored){}finally{try{s.close();}catch(IOException ignored){}}}
    private static void readFully(InputStream in,byte[] b)throws IOException{int p=0,n;while(p<b.length&&(n=in.read(b,p,b.length-p))>0)p+=n;if(p!=b.length)throw new EOFException();}
    public void close(){closed=true;try{server.close();}catch(IOException ignored){}synchronized(accepted){for(Socket s:accepted){try{s.close();}catch(IOException ignored){}}accepted.clear();}}

    private static final class ResumeSessions implements SessionWire.ResumeState {
        private final int limit;
        private final ConcurrentHashMap<String, Long> sequences = new ConcurrentHashMap<String, Long>();
        ResumeSessions(int limit) { this.limit = limit; }
        public synchronized void onStart(String sessionId, String peerId) {
            if (sequences.size() >= limit && !sequences.containsKey(sessionId)) {
                String oldest = sequences.keys().nextElement();
                sequences.remove(oldest);
            }
            sequences.putIfAbsent(sessionId, 0L);
        }
        public boolean knowsSession(String sessionId, long lastReceivedSequence) {
            Long known = sequences.get(sessionId);
            return known != null && lastReceivedSequence >= -1 && lastReceivedSequence <= known;
        }
        void observe(MessageEnvelope message) {
            Long old = sequences.get(message.getSessionId());
            if (old != null && message.getSequence() > old) sequences.replace(message.getSessionId(), old, message.getSequence());
        }
    }
}

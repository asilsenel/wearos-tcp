package dev.wearos.communication.peer;

import dev.wearos.communication.*;
import dev.wearos.communication.session.SessionWire;
import dev.wearos.communication.transport.SocketProtocolAdapter;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.*;

public final class PeerChecks {
    public static void main(String[] args) throws Exception {
        ExecutorService workers=Executors.newCachedThreadPool();
        PeerProtocolServer peer=new PeerProtocolServer(0,workers,"loopback");
        SocketProtocolAdapter adapter=new SocketProtocolAdapter(workers);
        PeerProtocolServer lifecycle=null;
        Socket oversized=null, closing=null;
        ExecutorService rejectedExecutor=null;
        PeerProtocolServer unavailable=null;
        try {
            peer.start();
            adapter.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,
                    CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,
                    CommunicationConfiguration.Delivery.RELIABLE,1200,4,4800));
            CountDownLatch connected=new CountDownLatch(1), received=new CountDownLatch(1), control=new CountDownLatch(1);
            final Throwable[] failure={null};
            adapter.connect(new ProtocolAdapter.Endpoint("127.0.0.1",peer.getPort(),1000),new ProtocolAdapter.Listener(){
                public void onMessage(MessageEnvelope m){if(SessionWire.isControl(m)){assert SessionWire.parse(m).response==SessionWire.Response.ACK;control.countDown();}else received.countDown();}
                public void onStateChanged(ProtocolAdapter.State s){if(s==ProtocolAdapter.State.CONNECTED)connected.countDown();}
                public void onError(CommunicationError e){failure[0]=new AssertionError(e.getMessage());}
            },x->{if(x!=null)failure[0]=new AssertionError(x.getMessage());});
            assert connected.await(2,TimeUnit.SECONDS);
            adapter.send(new MessageEnvelope(1,"s","data",1,0,new byte[]{3},1200),x->{if(x!=null)failure[0]=new AssertionError(x.getMessage());});
            assert received.await(2,TimeUnit.SECONDS); assert failure[0]==null;
            adapter.send(SessionWire.request(SessionWire.Operation.START,"s",UUID.randomUUID().toString(),-1,0,1200),x->{if(x!=null)failure[0]=new AssertionError(x.getMessage());});
            assert control.await(2,TimeUnit.SECONDS); assert failure[0]==null;

            lifecycle=new PeerProtocolServer(0,workers,"lifecycle"); lifecycle.start(); lifecycle.start();
            oversized=new Socket("127.0.0.1",lifecycle.getPort());
            java.io.DataOutputStream out=new java.io.DataOutputStream(oversized.getOutputStream()); out.writeInt(1197); out.write(new byte[1197]); out.flush(); oversized.setSoTimeout(1000);
            try { assert oversized.getInputStream().read()==-1; } catch(java.net.SocketException reset) { }
            closing=new Socket("127.0.0.1",lifecycle.getPort()); long started=System.nanoTime(); lifecycle.close(); closing.setSoTimeout(1000);
            try { closing.getInputStream().read(); } catch(java.net.SocketException expected) { }
            assert (System.nanoTime()-started)<2_000_000_000L;
            rejectedExecutor=Executors.newSingleThreadExecutor(); rejectedExecutor.shutdown(); unavailable=new PeerProtocolServer(0,rejectedExecutor,"rejected"); unavailable.start(); unavailable.close();
        } finally {
            adapter.close(); peer.close(); if(lifecycle!=null)lifecycle.close(); if(unavailable!=null)unavailable.close();
            if(oversized!=null)try{oversized.close();}catch(java.io.IOException ignored){} if(closing!=null)try{closing.close();}catch(java.io.IOException ignored){}
            if(rejectedExecutor!=null)rejectedExecutor.shutdownNow(); workers.shutdownNow(); workers.awaitTermination(2,TimeUnit.SECONDS);
        }
    }
}

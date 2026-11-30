package dev.wearos.communication.demo;

import dev.wearos.communication.*;
import dev.wearos.communication.intelligence.*;
import dev.wearos.communication.session.SessionManager;
import dev.wearos.communication.transport.*;
import java.net.InetAddress;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** Headless JVM demo composing the production SessionManager and real adapters. */
public final class IntegrationDemo {
    private static final class Listener implements SessionManager.Listener {
        final BlockingQueue<MessageEnvelope> messages = new ArrayBlockingQueue<MessageEnvelope>(32);
        public void onStateChanged(SessionManager.State state) { }
        public void onMessage(MessageEnvelope message) { messages.offer(message); }
        public void onError(CommunicationError error, SessionManager.Stage stage) { }
    }
    public static void main(String[] args) throws Exception {
        if(!Arrays.asList(args).contains("--insecure-lab")) throw new IllegalArgumentException("pass --insecure-lab for cleartext loopback demo");
        ExecutorService workers=Executors.newCachedThreadPool(); ScheduledExecutorService scheduler=Executors.newScheduledThreadPool(2);
        LoopbackPeer peer=new LoopbackPeer(workers,"demo-peer"); peer.start(); MonotonicClock clock=System::nanoTime;
        QualityEstimator estimator=new QualityEstimator(clock,16,30_000_000_000L,.5); QualityEstimator udpEstimator=new QualityEstimator(clock,16,30_000_000_000L,.5); AdaptiveSelector selector=new AdaptiveSelector(clock);
        CommunicationConfiguration tcpConfig=config(CommunicationConfiguration.WireMode.VERSIONED_TCP);
        CommunicationConfiguration udpConfig=config(CommunicationConfiguration.WireMode.UDP_ENVELOPE);
        Listener listener=new Listener();
        SessionManager.AdapterFactory factory=config->config.getWireMode()==CommunicationConfiguration.WireMode.VERSIONED_TCP?new SocketProtocolAdapter(workers):new UdpProtocolAdapter(workers);
        SessionManager manager=new SessionManager(factory,clock,scheduler,listener);
        ProtocolAdapter.Endpoint tcpEndpoint=new ProtocolAdapter.Endpoint(InetAddress.getLoopbackAddress().getHostAddress(),peer.tcpPort(),1000);
        ProtocolAdapter.Endpoint udpEndpoint=new ProtocolAdapter.Endpoint(InetAddress.getLoopbackAddress().getHostAddress(),peer.udpPort(),1000);
        CommunicationPolicy labPolicy=new CommunicationPolicy(false,true,true,CommunicationConfiguration.Delivery.BEST_EFFORT);
        try {
            awaitStart(manager,tcpEndpoint,tcpConfig,labPolicy);
            for(int i=0;i<3;i++) sendMeasured(manager,listener,estimator,"tcp","probe-"+i);
            MessageEnvelope first=send(manager,listener,"tcp-sequence-0"); NetworkQualitySnapshot q=estimator.estimate().getSnapshot();
            int encodedProbeBytes=WireCodec.encode(new MessageEnvelope(1,manager.sessionId(),"selector-probe",0,clock.nanoTime(),new byte[16],1200),1200).length;
            AdaptiveSelector.Result rejected=selector.select(Collections.singletonList(candidate("udp",udpConfig,new ProtocolCapabilities(false,false,false,true,1200),true,null)),CommunicationPolicy.secureDefault(),encodedProbeBytes,"tcp",false);
            if(rejected.getSelectedId()!=null) throw new AssertionError("secure policy accepted insecure UDP");
            System.out.println("secure-policy rejection: "+rejected.getDecisions().get(0).getReason());
            awaitHandover(manager,udpEndpoint,udpConfig); MessageEnvelope second=sendMeasured(manager,listener,udpEstimator,"udp","udp-sequence-1");
            if(!first.getSessionId().equals(second.getSessionId())||second.getSequence()!=first.getSequence()+1) throw new AssertionError("sequence continuity failed");
            System.out.println("transition: TCP->UDP validated (explicit lab transition); session="+second.getSessionId()+" sequence="+second.getSequence());
            System.out.println("measured tcp rttP50Ms="+estimator.estimate().getRttP50Millis()+" udp rttP50Ms="+udpEstimator.estimate().getRttP50Millis()+" confidence="+q.getConfidence());
            DatagramSocket silentTarget=new DatagramSocket(0,InetAddress.getLoopbackAddress());
            try {
                CompletableFuture<CommunicationError> failedHandover=new CompletableFuture<CommunicationError>();
                manager.handover(new ProtocolAdapter.Endpoint(InetAddress.getLoopbackAddress().getHostAddress(),silentTarget.getLocalPort(),250),udpConfig,failedHandover::complete);
                CommunicationError failure=failedHandover.get(3,TimeUnit.SECONDS);
                if(failure==null) throw new AssertionError("failed target unexpectedly validated");
                for(int i=0;i<20&&manager.state()==SessionManager.State.HANDING_OVER;i++) Thread.sleep(25);
                if(manager.state()!=SessionManager.State.ACTIVE) throw new AssertionError("failed target did not roll back: "+manager.state());
                MessageEnvelope afterRollback=sendMeasured(manager,listener,null,"udp","after-rollback");
                if(!second.getSessionId().equals(afterRollback.getSessionId())||afterRollback.getSequence()!=second.getSequence()+1) throw new AssertionError("source route not usable after rollback");
                System.out.println("failed-target rollback: active UDP route retained and source echo succeeded");
            } finally { silentTarget.close(); }
        } finally { manager.close(); peer.close(); scheduler.shutdownNow(); workers.shutdownNow(); }
    }
    private static CommunicationConfiguration config(CommunicationConfiguration.WireMode mode){return new CommunicationConfiguration(mode,CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,CommunicationConfiguration.Delivery.BEST_EFFORT,1200,8,9600);}
    private static AdaptiveSelector.Candidate candidate(String id,CommunicationConfiguration c,ProtocolCapabilities caps,boolean validated,NetworkQualitySnapshot q){return new AdaptiveSelector.Candidate(id,c,caps,validated,true,q);}
    private static void awaitStart(SessionManager m,ProtocolAdapter.Endpoint e,CommunicationConfiguration c,CommunicationPolicy p)throws Exception{CompletableFuture<CommunicationError> f=new CompletableFuture<CommunicationError>();m.start(e,c,p,f::complete);if(f.get(3,TimeUnit.SECONDS)!=null)throw new AssertionError("session start failed");}
    private static void awaitHandover(SessionManager m,ProtocolAdapter.Endpoint e,CommunicationConfiguration c)throws Exception{CompletableFuture<CommunicationError> f=new CompletableFuture<CommunicationError>();m.handover(e,c,f::complete);CommunicationError error=f.get(3,TimeUnit.SECONDS);if(error!=null)throw new AssertionError("handover rejected: "+error.getMessage());}
    private static MessageEnvelope send(SessionManager m,Listener l,String text)throws Exception{return sendMeasured(m,l,null,"",text);}
    private static MessageEnvelope sendMeasured(SessionManager m,Listener l,QualityEstimator estimator,String route,String text)throws Exception{byte[] payload=text.getBytes(StandardCharsets.UTF_8);String id=route+"-probe-"+System.nanoTime();if(estimator!=null)estimator.beginProbe(id);long started=System.nanoTime();CompletableFuture<CommunicationError> f=new CompletableFuture<CommunicationError>();m.send(payload,f::complete);if(f.get(3,TimeUnit.SECONDS)!=null)throw new AssertionError("send failed");MessageEnvelope result=l.messages.poll(3,TimeUnit.SECONDS);if(result==null)throw new AssertionError("missing peer echo");if(!Arrays.equals(payload,result.getPayload()))throw new AssertionError("peer echo payload mismatch");if(estimator!=null){estimator.echo(id);estimator.deliveredBytes(payload.length);System.out.println("probe route="+route+" elapsedMs="+((System.nanoTime()-started)/1_000_000.0));}return result;}
}

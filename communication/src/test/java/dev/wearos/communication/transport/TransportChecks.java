package dev.wearos.communication.transport;

import dev.wearos.communication.*;
import java.util.concurrent.*;

public final class TransportChecks {
    public static void main(String[] args) throws Exception {
        CommunicationConfiguration c=new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_TCP,CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,CommunicationConfiguration.Delivery.RELIABLE,1200,4,4800);
        MessageEnvelope m=new MessageEnvelope(1,"session","id",3,7,new byte[]{1,2},1200);
        byte[] f=WireCodec.encode(m,1200); assert WireCodec.decode(f,1200).getSequence()==3;
        byte[] bad=f.clone();bad[0]=0; expect(() -> WireCodec.decode(bad,1200));
        ExecutorService e=Executors.newCachedThreadPool(); UdpProtocolAdapter a=new UdpProtocolAdapter(e); a.configure(new CommunicationConfiguration(CommunicationConfiguration.WireMode.UDP_ENVELOPE,CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST,CommunicationConfiguration.Delivery.BEST_EFFORT,1200,2,2400)); assert !a.capabilities().isReliable(); a.close(); e.shutdownNow();
        assert c.getMaxMessageBytes()==1200;
    }
    private static void expect(Throwing x){try{x.run();throw new AssertionError();}catch(Exception ok){}}
    private interface Throwing{void run() throws Exception;}
}

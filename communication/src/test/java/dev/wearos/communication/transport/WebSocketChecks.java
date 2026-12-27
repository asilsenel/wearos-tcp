package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;

/** Focused deterministic checks for secure-mode gating and strict RFC6455 framing. */
public final class WebSocketChecks {
    public static void main(String[] args) throws Exception {
        rejectsInsecureMode(); roundTripsServerBinary(); rejectsMaskedServerFrame(); rejectsFragmentation();
        System.out.println("WebSocketChecks: PASS");
    }
    private static void rejectsInsecureMode() {
        try { new CommunicationConfiguration(CommunicationConfiguration.WireMode.VERSIONED_WEBSOCKET, CommunicationConfiguration.SecurityMode.INSECURE_EXPLICIT_LAN_OR_TEST, CommunicationConfiguration.Delivery.ORDERED, 1024, 2, 2048); throw new AssertionError(); }
        catch (IllegalArgumentException expected) { }
    }
    private static void roundTripsServerBinary() throws Exception {
        byte[] p={1,2,3}; byte[] f={ (byte)0x82, 3, 1, 2, 3 }; WebSocketWire.Frame got=WebSocketWire.readServerFrame(new ByteArrayInputStream(f), 10); if(got.opcode!=2||got.payload.length!=3)throw new AssertionError();
        ByteArrayOutputStream out=new ByteArrayOutputStream(); WebSocketWire.writeClientFrame(out,2,p,new SecureRandom()); if((out.toByteArray()[1]&0x80)==0)throw new AssertionError();
    }
    private static void rejectsMaskedServerFrame() throws Exception { try { WebSocketWire.readServerFrame(new ByteArrayInputStream(new byte[]{(byte)0x82,(byte)0x80,0,0,0,0}),10); throw new AssertionError(); } catch(java.io.IOException expected){} }
    private static void rejectsFragmentation() throws Exception { try { WebSocketWire.readServerFrame(new ByteArrayInputStream(new byte[]{2,0}),10); throw new AssertionError(); } catch(java.io.IOException expected){} }
}

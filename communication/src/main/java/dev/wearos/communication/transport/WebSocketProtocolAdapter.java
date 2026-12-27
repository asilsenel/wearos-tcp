package dev.wearos.communication.transport;

import dev.wearos.communication.CommunicationConfiguration;
import dev.wearos.communication.MessageEnvelope;
import dev.wearos.communication.ProtocolAdapter;
import dev.wearos.communication.ProtocolCapabilities;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

    /** Secure-only, bounded RFC6455 client for one unfragmented binary CMW1 message per WS message.
     * maxMessageBytes and queue accounting cover the CMW1 envelope; bounded WS framing and
     * handshake headers are additional transport overhead. The peer route is always /cmw1. */
public final class WebSocketProtocolAdapter implements ProtocolAdapter {
    private final WsLifecycle lifecycle;
    public WebSocketProtocolAdapter(ExecutorService executor) { this(executor, (SSLSocketFactory) SSLSocketFactory.getDefault()); }
    public WebSocketProtocolAdapter(ExecutorService executor, SSLSocketFactory factory) { lifecycle = new WsLifecycle(executor, Objects.requireNonNull(factory, "sslFactory")); }
    public void configure(CommunicationConfiguration c) { lifecycle.configure(c); }
    public void connect(Endpoint e, Listener l, Completion c) { lifecycle.connect(e,l,c); }
    public void send(MessageEnvelope m, Completion c) { lifecycle.send(m,c); }
    public void disconnect(Completion c) { lifecycle.disconnect(c); }
    public State state() { return lifecycle.state; }
    public ProtocolCapabilities capabilities() { return lifecycle.capabilities(); }
    public void close() { lifecycle.close(); }

    private static final class WsLifecycle extends SocketProtocolAdapter.Lifecycle<SSLSocket> {
        private final SSLSocketFactory factory; private final SecureRandom random = new SecureRandom(); private final Object wireWriteLock = new Object();
        WsLifecycle(ExecutorService e, SSLSocketFactory f) { super(e, "comm-ws-reader"); factory=f; }
        void validate(CommunicationConfiguration c) { if(c.getWireMode()!=CommunicationConfiguration.WireMode.VERSIONED_WEBSOCKET || c.getSecurityMode()!=CommunicationConfiguration.SecurityMode.AUTHENTICATED_ENCRYPTED) throw new IllegalArgumentException("secure VERSIONED_WEBSOCKET configuration required"); }
        void open(SocketProtocolAdapter.Connection<SSLSocket> c) throws IOException {
            SSLSocket s=(SSLSocket)factory.createSocket(); if(!publish(c,s))return;
            Deadline d=Deadline.afterMillis(c.endpoint.getTimeoutMillis()); WriteWatchdog<SSLSocket> w=watch(c, d.remainingMillis(), "connect");
            try { InetSocketAddress a=new InetSocketAddress(Deadline.resolve(c.endpoint.getHost(),d)[0],c.endpoint.getPort()); s.setSoTimeout((int)Math.min(Integer.MAX_VALUE,d.remainingMillis())); s.connect(a,(int)Math.min(Integer.MAX_VALUE,d.remainingMillis())); SSLParameters p=s.getSSLParameters();p.setEndpointIdentificationAlgorithm("HTTPS"); if(c.endpoint.getHost().indexOf(':')<0) p.setServerNames(java.util.Collections.<javax.net.ssl.SNIServerName>singletonList(new javax.net.ssl.SNIHostName(c.endpoint.getHost()))); s.setSSLParameters(p); s.startHandshake(); handshake(s,c.endpoint.getHost(),d); c.secure=true; } finally { w.cancel(); }
            s.setSoTimeout(c.endpoint.getTimeoutMillis());
        }
        private void handshake(SSLSocket s,String host,Deadline d)throws IOException{ if(host.indexOf('\r')>=0||host.indexOf('\n')>=0)throw new IOException("invalid host"); byte[] nonce=new byte[16];random.nextBytes(nonce);String key=Base64.getEncoder().encodeToString(nonce);String req="GET /cmw1 HTTP/1.1\r\nHost: "+host+"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: "+key+"\r\nSec-WebSocket-Version: 13\r\n\r\n";s.getOutputStream().write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));s.getOutputStream().flush();String head=readHeaders(s.getInputStream(),d);String[] lines=head.split("\\r\\n");if(lines.length==0||!lines[0].startsWith("HTTP/1.1 101 "))throw new IOException("upgrade rejected");String accept=null;boolean upgrade=false,connection=false;for(int i=1;i<lines.length;i++){int x=lines[i].indexOf(':');if(x<1)throw new IOException("malformed header");String n=lines[i].substring(0,x).trim().toLowerCase(Locale.US),v=lines[i].substring(x+1).trim();if(n.equals("sec-websocket-accept"))accept=v;if(n.equals("sec-websocket-extensions"))throw new IOException("extensions not allowed");if(n.equals("upgrade")){if(!v.equalsIgnoreCase("websocket"))throw new IOException("invalid upgrade");upgrade=true;}if(n.equals("connection")){if(!containsToken(v,"upgrade"))throw new IOException("invalid connection");connection=true;}}if(!upgrade||!connection||accept==null)throw new IOException("incomplete upgrade");try{String expected=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(java.nio.charset.StandardCharsets.US_ASCII)));if(!expected.equals(accept))throw new IOException("invalid accept");}catch(java.security.NoSuchAlgorithmException e){throw new IOException("SHA-1 unavailable",e);}}
        private static boolean containsToken(String v,String t){for(String x:v.split(","))if(x.trim().equalsIgnoreCase(t))return true;return false;}
        private static String readHeaders(InputStream in,Deadline d)throws IOException{ByteArrayOutputStream b=new ByteArrayOutputStream();int prev=0;while(b.size()<16384){d.remainingMillis();int x=in.read();if(x<0)throw new IOException("truncated upgrade");b.write(x);if(prev=='\r'&&x=='\n'&&b.size()>=4){byte[] a=b.toByteArray();int n=a.length;if(a[n-4]=='\r'&&a[n-3]=='\n')return new String(a,java.nio.charset.StandardCharsets.US_ASCII).trim();}prev=x;}throw new IOException("headers exceed bound");}
        byte[] encode(MessageEnvelope m,CommunicationConfiguration c)throws IOException{byte[] f=WireCodec.encode(m,c.getMaxMessageBytes());if(f.length>c.getMaxMessageBytes())throw new IOException("message exceeds bound");return f;}
        void write(SocketProtocolAdapter.Connection<SSLSocket> c,byte[] b)throws IOException{WriteWatchdog<SSLSocket>w=watch(c, c.endpoint.getTimeoutMillis(), "send");try{synchronized(wireWriteLock){WebSocketWire.writeClientFrame(c.socket.getOutputStream(),WebSocketWire.OPCODE_BINARY,b,random);c.socket.getOutputStream().flush();}}finally{w.cancel();}}
        void read(SocketProtocolAdapter.Connection<SSLSocket> c)throws IOException{InputStream in=c.socket.getInputStream();int max=c.configuration.getMaxMessageBytes();for(;;){WebSocketWire.Frame f=WebSocketWire.readServerFrame(in,max);if(f.opcode==WebSocketWire.OPCODE_BINARY)deliver(c,WireCodec.decode(f.payload,max));else if(f.opcode==WebSocketWire.OPCODE_PING)sendControl(c,WebSocketWire.OPCODE_PONG,f.payload);else if(f.opcode==WebSocketWire.OPCODE_PONG){}else if(f.opcode==WebSocketWire.OPCODE_CLOSE){sendControl(c,WebSocketWire.OPCODE_CLOSE,f.payload);return;}else throw new IOException("unexpected data opcode");}}
        private void sendControl(SocketProtocolAdapter.Connection<SSLSocket> c,int op,byte[] p)throws IOException{synchronized(wireWriteLock){WebSocketWire.writeClientFrame(c.socket.getOutputStream(),op,p,random);c.socket.getOutputStream().flush();}}
        @Override void abort(SSLSocket s){if(s!=null)try{s.close();}catch(IOException ignored){}}
    }
}

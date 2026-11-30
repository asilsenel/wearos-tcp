package dev.wearos.communication;

/**
 * Asynchronous adapter lifecycle. Callbacks may run on adapter-owned threads and must not block.
 * Implementations serialize lifecycle transitions, bound all queues, and release resources on close.
 * Cancellation is explicit via disconnect/close; every accepted operation completes exactly once.
 */
public interface ProtocolAdapter extends AutoCloseable {
    enum State { NEW, CONFIGURED, CONNECTING, CONNECTED, DISCONNECTING, DISCONNECTED, FAILED, CLOSED }
    interface Listener { void onMessage(MessageEnvelope message); void onStateChanged(State state); void onError(CommunicationError error); }
    interface Completion { void onComplete(CommunicationError error); }
    void configure(CommunicationConfiguration configuration);
    void connect(Endpoint endpoint, Listener listener, Completion completion);
    void send(MessageEnvelope message, Completion completion);
    void disconnect(Completion completion);
    State state();
    ProtocolCapabilities capabilities();
    @Override void close();

    final class Endpoint {
        private final String host; private final int port; private final int timeoutMillis;
        public Endpoint(String host,int port,int timeoutMillis){
            if(host==null||host.trim().isEmpty())throw new IllegalArgumentException("host required");
            if(port<1||port>65535||timeoutMillis<1)throw new IllegalArgumentException("invalid port or timeout");
            this.host=host;this.port=port;this.timeoutMillis=timeoutMillis;
        }
        public String getHost(){return host;} public int getPort(){return port;} public int getTimeoutMillis(){return timeoutMillis;}
    }
}

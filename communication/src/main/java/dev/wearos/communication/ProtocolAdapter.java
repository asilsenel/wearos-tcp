package dev.wearos.communication;

/**
 * Asynchronous adapter lifecycle. Callbacks may run on adapter-owned threads and must not block.
 * Implementations serialize lifecycle transitions, bound all queues, and release resources on close.
 * Cancellation is explicit via disconnect/close; every accepted operation completes exactly once.
 * Completion and listener arguments are non-null. A null completion result means local operation
 * success, not peer acknowledgement or durable application delivery. Listener errors can describe
 * a dropped malformed datagram while the adapter remains CONNECTED; inspect state before treating
 * an error as a terminal connection failure. Consumers must discard events from retired adapters.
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
    /** Null before configuration; authenticated encryption is true only after a successful TLS handshake. */
    ProtocolCapabilities capabilities();
    @Override void close();

    /**
     * Adapter operation budget in milliseconds: bounded resolver wait, overall TCP/TLS
     * setup, total started frame/line reads, and socket-closing write watchdogs.
     * An idle healthy connection may remain open. Native DNS itself may ignore interruption;
     * resolver worker/queue counts are globally bounded. These are not hard-real-time deadlines.
     */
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

package dev.wearos.communication;

/** Target validation required before selection/switch: hello, nonce-bound probe/echo, then session acknowledgement. */
public interface PeerValidator {
    interface Callback { void onValidated(ValidationResult result); }
    void validate(ProtocolAdapter.Endpoint endpoint, CommunicationConfiguration configuration, Callback callback);
    final class ValidationResult {
        private final boolean validated; private final String peerId; private final CommunicationError error;
        public ValidationResult(boolean validated,String peerId,CommunicationError error){
            if(validated&&(peerId==null||peerId.trim().isEmpty()||error!=null))throw new IllegalArgumentException("valid result needs peer id and no error");
            if(!validated&&error==null)throw new IllegalArgumentException("failure needs error");
            this.validated=validated;this.peerId=peerId;this.error=error;
        }
        public boolean isValidated(){return validated;} public String getPeerId(){return peerId;} public CommunicationError getError(){return error;}
    }
}

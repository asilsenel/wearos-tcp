package dev.wearos.communication;

/** Stable error categories for adapter, validation, timeout, cancellation, and resource failures. */
public final class CommunicationError {
    public enum Code { INVALID_CONFIGURATION, INELIGIBLE, SECURITY, TIMEOUT, CANCELLED, IO, PROTOCOL, RESOURCE_LIMIT, CLOSED }
    private final Code code; private final String message; private final Throwable cause;
    public CommunicationError(Code code, String message, Throwable cause) {
        this.code=java.util.Objects.requireNonNull(code,"code");
        if(message==null||message.trim().isEmpty()) throw new IllegalArgumentException("message required");
        this.message=message; this.cause=cause;
    }
    public Code getCode(){return code;} public String getMessage(){return message;} public Throwable getCause(){return cause;}
}

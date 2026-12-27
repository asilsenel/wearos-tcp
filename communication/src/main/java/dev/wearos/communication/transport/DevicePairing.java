package dev.wearos.communication.transport;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.net.ssl.SSLHandshakeException;

/** One peer/device pair. Provision the secret out of band, never through the data channel. */
public final class DevicePairing implements AutoCloseable {
    private final byte[] identity;
    private final byte[] secret;
    private boolean revoked;

    private DevicePairing(byte[] material) {
        identity = Arrays.copyOf(material, 16);
        secret = Arrays.copyOfRange(material, 16, 48);
        Arrays.fill(material, (byte) 0);
    }

    public static DevicePairing issue() {
        byte[] material = new byte[48];
        new SecureRandom().nextBytes(material);
        return new DevicePairing(material);
    }

    public static DevicePairing importToken(String token) {
        if (token == null || !token.matches("[a-zA-Z0-9_-]{64}"))
            throw new IllegalArgumentException("invalid pairing token");
        return new DevicePairing(Base64.getUrlDecoder().decode(token));
    }

    /** Export only to the owner's protected provisioning channel. Treat the token as a credential. */
    public synchronized String exportToken() {
        if (revoked) throw new IllegalStateException("pairing revoked");
        byte[] material = Arrays.copyOf(identity, 48);
        System.arraycopy(secret, 0, material, 16, secret.length);
        try { return Base64.getUrlEncoder().withoutPadding().encodeToString(material); }
        finally { Arrays.fill(material, (byte) 0); }
    }

    public synchronized boolean isRevoked() { return revoked; }

    byte[] identity() { return identity.clone(); }

    synchronized byte[] key(byte[] offered) {
        return !revoked && Arrays.equals(offered, identity) ? secret.clone() : null;
    }

    synchronized byte[] requireKey() throws SSLHandshakeException {
        if (revoked) throw new SSLHandshakeException("pairing revoked");
        return secret.clone();
    }

    @Override public void close() { revoke(); }

    public synchronized void revoke() {
        revoked = true;
        Arrays.fill(secret, (byte) 0);
    }
}

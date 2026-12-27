package dev.wearos.communication.transport;

import dev.wearos.communication.ProtocolAdapter.Endpoint;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.security.GeneralSecurityException;
import java.util.*;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLPeerUnverifiedException;

/** Additional leaf-certificate controls after platform chain and hostname validation. */
public final class CertificatePolicy {
    private final Map<String, Set<String>> allowed = new HashMap<>();
    private final Set<String> revoked = new HashSet<>();
    private final Map<String, Long> expirations = new LinkedHashMap<>();

    private static String key(Endpoint endpoint) {
        return endpoint.getHost().toLowerCase(Locale.ROOT) + "/" + endpoint.getPort();
    }

    public static String fingerprint(X509Certificate certificate) throws GeneralSecurityException {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        return Base64.getEncoder().encodeToString(hash);
    }

    /** Replace the allowlist atomically. Supply current and next during a planned overlap. */
    public synchronized void rotate(Endpoint endpoint, X509Certificate current, X509Certificate... next)
            throws GeneralSecurityException {
        current.checkValidity();
        Set<String> replacement = new HashSet<>();
        replacement.add(fingerprint(current));
        for (X509Certificate cert : next) replacement.add(fingerprint(cert));
        if (!Collections.disjoint(replacement, revoked)) throw new GeneralSecurityException("revoked certificate");
        allowed.put(key(endpoint), replacement);
        expirations.remove(key(endpoint));
    }

    public synchronized void revoke(X509Certificate certificate) throws GeneralSecurityException {
        revoked.add(fingerprint(certificate));
    }

    public synchronized Long expiresAtMillis(Endpoint endpoint) { return expirations.get(key(endpoint)); }

    public synchronized boolean renewalDue(Endpoint endpoint, long now, long warningMillis) {
        if (warningMillis < 0) throw new IllegalArgumentException("negative renewal window");
        Long expiry = expiresAtMillis(endpoint);
        return expiry != null && (expiry <= now || expiry - now <= warningMillis);
    }

    void verify(Endpoint endpoint, SSLSession session) throws SSLPeerUnverifiedException, SSLHandshakeException {
        check(endpoint, (X509Certificate) session.getPeerCertificates()[0], new Date());
    }

    synchronized void check(Endpoint endpoint, X509Certificate leaf, Date now) throws SSLHandshakeException {
        try {
            leaf.checkValidity(now);
            String id = fingerprint(leaf);
            String target = key(endpoint);
            Set<String> pins = allowed.get(target);
            if (revoked.contains(id) || (pins != null && !pins.contains(id)))
                throw new SSLHandshakeException("certificate outside active policy");
            if (expirations.size() >= 64 && !expirations.containsKey(target))
                expirations.remove(expirations.keySet().iterator().next());
            expirations.put(target, leaf.getNotAfter().getTime());
        } catch (GeneralSecurityException e) {
            SSLHandshakeException failure = new SSLHandshakeException("invalid peer certificate");
            failure.initCause(e);
            throw failure;
        }
    }
}

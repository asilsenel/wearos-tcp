package dev.wearos.communication.transport;

import dev.wearos.communication.ProtocolAdapter.Endpoint;
import java.io.IOException;
import java.net.Socket;
import javax.net.ssl.*;

/** Shared chain, endpoint name and SNI checks for TCP, WSS and enrollment. */
final class TlsConnection {
    private TlsConnection() { }

    static SSLSocket handshake(Socket tcp, Endpoint endpoint, Deadline deadline, SSLSocketFactory sslFactory) throws IOException {
        String host = endpoint.getHost();
        Socket layered = sslFactory.createSocket(tcp, host, endpoint.getPort(), true);
        if (!(layered instanceof SSLSocket)) throw new SSLException("factory did not return a TLS socket");
        SSLSocket tls = (SSLSocket) layered;
        SSLParameters parameters = tls.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        // Hexadecimal-only DNS labels (e.g. cafe) are still DNS names.
        boolean literal = host.indexOf(':') >= 0 || host.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+");
        if (!literal) parameters.setServerNames(java.util.Collections.<javax.net.ssl.SNIServerName>singletonList(
                new javax.net.ssl.SNIHostName(host)));
        tls.setSSLParameters(parameters);
        tls.setSoTimeout((int) Math.min(Integer.MAX_VALUE, deadline.remainingMillis()));
        tls.startHandshake();
        return tls;
    }
}

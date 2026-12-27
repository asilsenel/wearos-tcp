package dev.wearos.communication.transport;

import dev.wearos.communication.ProtocolAdapter.Endpoint;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** RFC 6455 client upgrade. No extensions, redirects or subprotocols are offered. */
final class WebSocketUpgrade {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private WebSocketUpgrade() { }

    static void perform(Socket socket, Endpoint endpoint, Deadline deadline, SecureRandom random) throws IOException {
        String host = endpoint.getHost();
        if (!host.matches("[A-Za-z0-9.:%_-]+")) throw new IOException("invalid host");
        if (host.contains(":")) host = "[" + host + "]";
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String request = "GET /cmw1 HTTP/1.1\r\nHost: " + host + ":" + endpoint.getPort()
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(request.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        while (head.length() < 16384) {
            socket.setSoTimeout((int) deadline.remainingMillis());
            int b = in.read();
            if (b < 0) throw new EOFException("truncated upgrade");
            head.append((char) b);
            int n = head.length();
            if (b == '\n' && n >= 4 && head.substring(n - 4).equals("\r\n\r\n")) {
                validate(head.toString(), key);
                return;
            }
        }
        throw new IOException("upgrade headers exceed limit");
    }

    static void validate(String head, String key) throws IOException {
        String[] lines = head.split("\r\n");
        if (lines.length == 0 || !lines[0].startsWith("HTTP/1.1 101 ")) throw new IOException("upgrade refused");
        boolean upgrade = false, connection = false;
        String accept = null;
        for (int i = 1; i < lines.length; i++) {
            int sep = lines[i].indexOf(':');
            if (sep <= 0) throw new IOException("malformed upgrade header");
            String name = lines[i].substring(0, sep).toLowerCase(Locale.ROOT);
            if (!name.equals(name.trim())) throw new IOException("invalid header name");
            String value = lines[i].substring(sep + 1).trim();
            switch (name) {
                case "sec-websocket-accept":
                    if (accept != null) throw new IOException("duplicate accept");
                    accept = value;
                    break;
                case "sec-websocket-extensions":
                case "sec-websocket-protocol": throw new IOException("unsolicited negotiation");
                case "upgrade": upgrade |= value.equalsIgnoreCase("websocket"); break;
                case "connection":
                    for (String token : value.split(",")) connection |= token.trim().equalsIgnoreCase("upgrade");
                    break;
                default: break;
            }
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII));
            if (!upgrade || !connection || !Base64.getEncoder().encodeToString(digest).equals(accept))
                throw new IOException("invalid WebSocket handshake");
        } catch (NoSuchAlgorithmException e) { throw new IOException(e); }
    }
}

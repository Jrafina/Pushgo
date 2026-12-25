package com.jrafina.pushassistant.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal RFC 6455 client with zero external dependencies.
 * One worker thread performs connect, TLS/HTTP handshake and blocking reads.
 * Writes are serialized with a lock and may be called from any thread.
 * This class intentionally has no Android imports so it can be integration-tested on a desktop JDK.
 */
public final class WsClient {
    public interface Listener {
        void onOpen(WsClient client);
        void onText(WsClient client, String text);
        void onPong(WsClient client, String payload);
        void onClosed(WsClient client, int closeCode, String reason, Throwable error);
    }

    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HANDSHAKE_BYTES = 16384;
    private static final int MAX_MESSAGE_BYTES = 512 * 1024;

    private final URI uri;
    private final Map<String, String> headers;
    private final Listener listener;
    private final int connectTimeoutMs;
    private final AtomicLong lastReceiveAt = new AtomicLong(System.currentTimeMillis());
    private final AtomicBoolean closeRequested = new AtomicBoolean(false);
    private final AtomicBoolean notified = new AtomicBoolean(false);
    private final Object writeLock = new Object();

    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean open;
    private volatile int peerCloseCode = 1006;
    private volatile String peerCloseReason = "";
    private Thread worker;

    public WsClient(URI uri, Map<String, String> headers, int connectTimeoutMs, Listener listener) {
        this.uri = uri;
        this.headers = headers == null ? new HashMap<String, String>() : new HashMap<>(headers);
        this.connectTimeoutMs = connectTimeoutMs;
        this.listener = listener;
    }

    public synchronized void start() {
        if (worker != null) throw new IllegalStateException("Already started");
        worker = new Thread(new Runnable() {
            @Override public void run() { runLoop(); }
        }, "push-ws-io");
        worker.setDaemon(true);
        worker.start();
    }

    public long getLastReceiveAt() { return lastReceiveAt.get(); }
    public boolean isOpen() { return open && !closeRequested.get(); }

    public boolean sendText(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_MESSAGE_BYTES) return false;
        return writeFrameSafe(0x1, data);
    }

    public boolean sendPing(byte[] payload) {
        byte[] p = payload == null ? new byte[0] : payload;
        if (p.length > 125) return false;
        return writeFrameSafe(0x9, p);
    }

    public void close() {
        closeRequested.set(true);
        // Best-effort normal close handshake; socket close below guarantees prompt unblock of reader.
        writeFrameSafe(0x8, new byte[]{0x03, (byte) 0xE8});
        closeSocketQuietly();
    }

    private void runLoop() {
        Throwable failure = null;
        try {
            InputStream in = connectAndHandshake();
            if (closeRequested.get()) {
                closeSocketQuietly();
                return;
            }
            open = true;
            lastReceiveAt.set(System.currentTimeMillis());
            try {
                listener.onOpen(this);
            } catch (Throwable cbError) {
                // Application callback failure must not leave a half-open socket silently running.
            }
            readLoop(in);
        } catch (Throwable t) {
            if (!closeRequested.get()) failure = t;
        } finally {
            open = false;
            closeSocketQuietly();
            if (notified.compareAndSet(false, true)) {
                try {
                    listener.onClosed(this, peerCloseCode, peerCloseReason, closeRequested.get() ? null : failure);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private InputStream connectAndHandshake() throws Exception {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (!"wss".equals(scheme) && !"ws".equals(scheme)) {
            throw new IOException("Only ws:// or wss:// URLs are supported");
        }
        String host = uri.getHost();
        if (host == null || host.length() == 0) throw new IOException("Missing server host");
        boolean tls = "wss".equals(scheme);
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);

        Socket raw = new Socket();
        socket = raw; // Expose immediately so close() can cancel an in-flight connect/handshake.
        raw.connect(new InetSocketAddress(host, port), connectTimeoutMs);
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);

        InputStream in;
        if (tls) {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
            socket = ssl;
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS"); // Verify certificate hostname as well as chain.
            try {
                // Explicit SNI is important when one IP hosts multiple Caddy virtual hosts.
                if (host.matches(".*[a-zA-Z].*") && !host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
                    params.setServerNames(java.util.Collections.singletonList(new javax.net.ssl.SNIHostName(host)));
                }
            } catch (Throwable ignored) {}
            ssl.setSSLParameters(params);
            ssl.setSoTimeout(connectTimeoutMs);
            ssl.startHandshake();
            in = ssl.getInputStream();
        } else {
            raw.setSoTimeout(connectTimeoutMs);
            in = raw.getInputStream();
        }
        OutputStream output = socket.getOutputStream();

        byte[] nonce = new byte[16];
        ThreadLocalRandom.current().nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String expectedAccept = computeAccept(key);

        String path = uri.getRawPath();
        if (path == null || path.length() == 0) path = "/";
        if (uri.getRawQuery() != null && uri.getRawQuery().length() > 0) {
            path = path + "?" + uri.getRawQuery();
        }
        String hostHeader = port == (tls ? 443 : 80) ? host : host + ":" + port;
        StringBuilder req = new StringBuilder();
        req.append("GET ").append(path).append(" HTTP/1.1\r\n");
        req.append("Host: ").append(hostHeader).append("\r\n");
        req.append("Upgrade: websocket\r\n");
        req.append("Connection: Upgrade\r\n");
        req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        req.append("Sec-WebSocket-Version: 13\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (name == null || value == null) continue;
            if (name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                throw new IOException("Illegal newline in HTTP header");
            }
            req.append(name).append(": ").append(value).append("\r\n");
        }
        req.append("\r\n");
        output.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
        output.flush();

        // Do not use BufferedReader here: it could read and discard bytes from the first WebSocket frame.
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (head.size() < MAX_HANDSHAKE_BYTES) {
            int b = in.read();
            if (b < 0) throw new EOFException("EOF during HTTP upgrade");
            head.write(b);
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') state++;
            else state = b == '\r' ? 1 : 0;
            if (state == 4) break;
        }
        if (state != 4) throw new IOException("HTTP upgrade header too large");

        String response = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = response.split("\r\n");
        if (lines.length == 0) throw new IOException("Empty HTTP response");
        String[] statusParts = lines[0].split(" ", 3);
        int status = -1;
        try { status = statusParts.length >= 2 ? Integer.parseInt(statusParts[1]) : -1; } catch (NumberFormatException ignored) {}
        Map<String, String> respHeaders = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                respHeaders.put(lines[i].substring(0, colon).trim().toLowerCase(Locale.US), lines[i].substring(colon + 1).trim());
            }
        }
        if (status != 101) {
            throw new IOException("WebSocket upgrade rejected: HTTP " + status);
        }
        String accept = respHeaders.get("sec-websocket-accept");
        if (!expectedAccept.equals(accept)) throw new IOException("Invalid Sec-WebSocket-Accept");
        String upgrade = respHeaders.get("upgrade");
        if (upgrade == null || !upgrade.toLowerCase(Locale.US).contains("websocket")) {
            throw new IOException("Missing Upgrade: websocket header");
        }

        socket.setSoTimeout(0); // Blocking reads; heartbeat watchdog calls close() to interrupt stale sockets.
        out = output;
        return in;
    }

    private void readLoop(InputStream in) throws Exception {
        ByteArrayOutputStream fragmented = null;
        int fragmentedOpcode = 0;
        while (!closeRequested.get()) {
            Frame f = readFrame(in);
            lastReceiveAt.set(System.currentTimeMillis());
            switch (f.opcode) {
                case 0x8:
                    peerCloseCode = f.payload.length >= 2 ? (((f.payload[0] & 0xff) << 8) | (f.payload[1] & 0xff)) : 1005;
                    peerCloseReason = f.payload.length > 2 ? new String(f.payload, 2, f.payload.length - 2, StandardCharsets.UTF_8) : "";
                    // Echo close frame with valid code (1005 is reserved and must not be sent on wire).
                    byte[] reply = f.payload.length >= 2 ? f.payload : new byte[]{0x03, (byte) 0xE8};
                    writeFrameSafe(0x8, reply);
                    return;
                case 0x9:
                    writeFrameSafe(0xA, f.payload);
                    break;
                case 0xA:
                    listener.onPong(this, new String(f.payload, StandardCharsets.UTF_8));
                    break;
                case 0x1:
                    if (f.fin) {
                        deliverText(f.payload);
                    } else {
                        fragmented = new ByteArrayOutputStream();
                        fragmentedOpcode = 0x1;
                        fragmented.write(f.payload);
                    }
                    break;
                case 0x2:
                    if (f.fin) {
                        deliverText(f.payload); // Server protocol uses JSON text; tolerate UTF-8 binary frames too.
                    } else {
                        fragmented = new ByteArrayOutputStream();
                        fragmentedOpcode = 0x2;
                        fragmented.write(f.payload);
                    }
                    break;
                case 0x0:
                    if (fragmented == null) throw new IOException("Unexpected continuation frame");
                    fragmented.write(f.payload);
                    if (fragmented.size() > MAX_MESSAGE_BYTES) throw new IOException("Message too large");
                    if (f.fin) {
                        byte[] full = fragmented.toByteArray();
                        int type = fragmentedOpcode;
                        fragmented = null;
                        if (type == 0x1 || type == 0x2) deliverText(full);
                    }
                    break;
                default:
                    throw new IOException("Unsupported WebSocket opcode: " + f.opcode);
            }
        }
    }

    private void deliverText(byte[] bytes) throws Exception {
        if (bytes.length > MAX_MESSAGE_BYTES) throw new IOException("Text frame too large");
        try {
            listener.onText(this, new String(bytes, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // Never let malformed application payloads kill the transport loop.
        }
    }

    private static final class Frame {
        final boolean fin;
        final int opcode;
        final byte[] payload;
        Frame(boolean fin, int opcode, byte[] payload) {
            this.fin = fin; this.opcode = opcode; this.payload = payload;
        }
    }

    private Frame readFrame(InputStream in) throws IOException {
        int b0 = readByte(in);
        int b1 = readByte(in);
        boolean fin = (b0 & 0x80) != 0;
        if ((b0 & 0x70) != 0) throw new IOException("RSV bits set without extension");
        int opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = (readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                int next = readByte(in);
                if (i == 0 && (next & 0x80) != 0) throw new IOException("Invalid 64-bit frame length");
                len = (len << 8) | next;
            }
        }
        boolean control = (opcode & 0x08) != 0;
        if (control && (!fin || len > 125)) throw new IOException("Invalid control frame");
        if (len > MAX_MESSAGE_BYTES) throw new IOException("Frame exceeds size limit");
        byte[] mask = masked ? readExact(in, 4) : null;
        byte[] payload = readExact(in, (int) len);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        }
        return new Frame(fin, opcode, payload);
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("Socket closed");
        return b;
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new EOFException("Socket closed mid-frame");
            off += n;
        }
        return buf;
    }

    private boolean writeFrameSafe(int opcode, byte[] payload) {
        try {
            writeFrame(opcode, payload);
            return true;
        } catch (Throwable t) {
            if (!closeRequested.get()) close();
            return false;
        }
    }

    private void writeFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            OutputStream output = out;
            Socket s = socket;
            if (output == null || s == null || s.isClosed()) throw new IOException("WebSocket not connected");
            int len = payload.length;
            ByteArrayOutputStream header = new ByteArrayOutputStream(14);
            header.write(0x80 | (opcode & 0x0F));
            if (len < 126) {
                header.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                header.write(0x80 | 126);
                header.write((len >> 8) & 0xFF);
                header.write(len & 0xFF);
            } else {
                header.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) header.write((int) (((long) len) >>> (8 * i)) & 0xFF); // long shift: int shifts mask by 0x1f!
            }
            byte[] mask = new byte[4];
            ThreadLocalRandom.current().nextBytes(mask);
            header.write(mask);
            byte[] masked = new byte[payload.length];
            for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
            output.write(header.toByteArray());
            output.write(masked);
            output.flush();
        }
    }

    private void closeSocketQuietly() {
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private static String computeAccept(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] digest = sha1.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(digest);
    }
}

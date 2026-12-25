import com.jrafina.pushassistant.net.WsClient;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** End-to-end test of the exact Android client's pure-Java WebSocket transport over public WSS. */
public class WsClientLiveTest {
    private static String wssUrl, apiUrl, statusUrl, token;

    static final class Listener implements WsClient.Listener {
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<String>();
        final CountDownLatch open = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final CountDownLatch pong = new CountDownLatch(1);
        final AtomicReference<String> pongPayload = new AtomicReference<String>();
        final AtomicReference<String> closeError = new AtomicReference<String>();
        final long initialLastSeq;
        volatile WsClient self;

        Listener(long lastSeq) { this.initialLastSeq = lastSeq; }

        @Override public void onOpen(WsClient c) {
            self = c;
            open.countDown();
            String hello = "{\"type\":\"hello\",\"device\":\"java-wsclient-live-test\",\"channel\":\"default\",\"last_seq\":"
                + initialLastSeq + ",\"version\":1}";
            c.sendText(hello);
        }

        @Override public void onText(WsClient c, String text) { texts.offer(text); }

        @Override public void onPong(WsClient c, String payload) {
            pongPayload.set(payload);
            pong.countDown();
        }

        @Override public void onClosed(WsClient c, int code, String reason, Throwable error) {
            if (error != null) closeError.set(error.getMessage());
            closed.countDown();
        }
    }

    public static void main(String[] args) throws Exception {
        String secretsPath = args.length > 0 ? args[0] : ".secrets/push-server.json";
        String json = new String(Files.readAllBytes(Paths.get(secretsPath)), StandardCharsets.UTF_8);
        wssUrl = jsonString(json, "wss_url");
        apiUrl = jsonString(json, "api_url");
        statusUrl = jsonString(json, "status_url");
        token = jsonString(json, "token");
        if (wssUrl == null || apiUrl == null || statusUrl == null || token == null) {
            throw new IllegalStateException("Incomplete .secrets/push-server.json");
        }

        long t0 = System.currentTimeMillis();
        String status0 = http("GET", statusUrl, null, token);
        long maxSeq0 = jsonLong(status0, "max_seq");
        System.out.println("[1/6] Initial server status OK, max_seq=" + maxSeq0);

        // 1) Connect + hello_ok + protocol ping/pong
        Listener l1 = new Listener(maxSeq0);
        WsClient c1 = new WsClient(URI.create(wssUrl), headers(token), 15000, l1);
        c1.start();
        if (!l1.open.await(20, TimeUnit.SECONDS)) throw new AssertionError("c1 open timeout");
        String helloOk = awaitMatch(l1.texts, "\"type\":\"hello_ok\"", 20);
        if (helloOk == null) throw new AssertionError("No hello_ok received");
        c1.sendPing("hello-ping".getBytes(StandardCharsets.UTF_8));
        if (!l1.pong.await(10, TimeUnit.SECONDS) || !"hello-ping".equals(l1.pongPayload.get())) {
            throw new AssertionError("Protocol pong payload mismatch");
        }
        System.out.println("[2/6] WSS TLS handshake + Authorization + hello_ok + RFC6455 ping/pong OK");

        // 2) Live push round-trip
        String marker1 = "JAVA_CLIENT_LIVE_" + System.currentTimeMillis();
        String send1 = http("POST", apiUrl, "{\"title\":\"Java WsClient 联调测试\",\"body\":\"" + marker1
            + "\",\"channel\":\"default\",\"priority\":\"high\"}", token);
        if (!send1.contains("\"ok\":true")) throw new AssertionError("POST 1 failed: " + send1);
        String msg1 = awaitMatch(l1.texts, marker1, 15);
        if (msg1 == null) throw new AssertionError("Did not receive live message 1");
        long seq1 = jsonLong(msg1, "seq");
        System.out.println("[3/6] Live HTTP POST -> WSS push round-trip OK (seq=" + seq1 + ")");

        // 3) Close, publish while offline, reconnect with last_seq and receive backlog
        c1.close();
        l1.closed.await(10, TimeUnit.SECONDS);
        String marker2 = "JAVA_OFFLINE_BACKLOG_" + System.currentTimeMillis();
        String send2 = http("POST", apiUrl, "{\"title\":\"离线补收测试\",\"body\":\"" + marker2
            + "\",\"channel\":\"default\"}", token);
        if (!send2.contains("\"ok\":true")) throw new AssertionError("POST 2 failed: " + send2);

        Listener l2 = new Listener(seq1);
        WsClient c2 = new WsClient(URI.create(wssUrl), headers(token), 15000, l2);
        c2.start();
        if (!l2.open.await(20, TimeUnit.SECONDS)) throw new AssertionError("c2 open timeout");
        String msg2 = awaitMatch(l2.texts, marker2, 20);
        if (msg2 == null) throw new AssertionError("Did not receive offline backlog message after reconnect");
        long seq2 = jsonLong(msg2, "seq");
        if (seq2 <= seq1) throw new AssertionError("Backlog seq not increasing: " + seq2 + " <= " + seq1);
        c2.close();
        l2.closed.await(10, TimeUnit.SECONDS);
        System.out.println("[4/6] Reconnect with last_seq and offline backlog resume OK (seq=" + seq2 + ")");

        // 4) Bad token must be rejected at HTTP upgrade (never fire onOpen)
        Listener bad = new Listener(0L);
        WsClient badClient = new WsClient(URI.create(wssUrl), headers("invalid-" + token), 15000, bad);
        badClient.start();
        boolean closedFast = bad.closed.await(20, TimeUnit.SECONDS);
        badClient.close();
        if (!closedFast) throw new AssertionError("Bad token connection did not close");
        if (bad.open.getCount() != 1) throw new AssertionError("Bad token reached onOpen()");
        System.out.println("[5/6] Unauthorized token rejected before upgrade OK");

        // 5) External close is clean and doesn't crash thread
        if (!c1.isOpen() && !c2.isOpen()) {
            System.out.println("[6/6] All transports closed cleanly. PASS in " + (System.currentTimeMillis() - t0) + " ms");
        } else {
            throw new AssertionError("Client still open after close");
        }
    }

    private static Map<String, String> headers(String bearer) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Authorization", "Bearer " + bearer);
        h.put("User-Agent", "PushAssistant-LiveTest/1.0");
        return h;
    }

    private static String awaitMatch(LinkedBlockingQueue<String> q, String needle, long timeoutSec) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (true) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return null;
            String s = q.poll(left, TimeUnit.MILLISECONDS);
            if (s == null) return null;
            if (s.contains(needle)) return s;
        }
    }

    private static String http(String method, String url, String body, String bearer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(10000);
            c.setReadTimeout(15000);
            c.setRequestProperty("Authorization", "Bearer " + bearer);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes(StandardCharsets.UTF_8));
                os.close();
            }
            int code = c.getResponseCode();
            String text = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + ": " + text);
            return text;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally { in.close(); }
    }

    private static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static long jsonLong(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : -1L;
    }
}

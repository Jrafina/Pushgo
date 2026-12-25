package com.jrafina.pushassistant;

import com.jrafina.pushassistant.net.WsClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Exercises Android HttpJson transport + clock-skew handling against live scheduled-task APIs. */
public class HttpJsonLiveTest {
    static String field(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }
    static long longField(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : -1L;
    }

    public static void main(String[] args) throws Exception {
        String cfg = new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8);
        String token = field(cfg, "token");
        String wss = field(cfg, "wss_url");
        String statusUrl = field(cfg, "status_url");
        String healthUrl = wss.replaceFirst("wss://", "https://").replaceAll("/ws$", "/health");
        String tasksUrl = wss.replaceFirst("wss://", "https://").replaceAll("/ws$", "/api/tasks");
        String ch = "httpjson_task_e2e";

        HttpJson.Result bad = HttpJson.request(tasksUrl + "?status=all", "GET", "wrong-token", null);
        if (bad.code != 401 || bad.body == null || !bad.body.contains("\"ok\":false")) throw new AssertionError("401 failed");
        HttpJson.Result st = HttpJson.request(statusUrl, "GET", token, null);
        long lastSeq = longField(st.body, "max_seq");

        // Connect WS before scheduling, like the phone's persistent PushService.
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<String>();
        final CountDownLatch hello = new CountDownLatch(1);
        Map<String, String> hdrs = new HashMap<String, String>();
        hdrs.put("Authorization", "Bearer " + token);
        WsClient ws = new WsClient(URI.create(wss), hdrs, 15000, new WsClient.Listener() {
            @Override public void onOpen(WsClient c) {
                c.sendText("{\"type\":\"hello\",\"device\":\"httpjson-test\",\"channel\":\"" + ch + "\",\"last_seq\":0}");
            }
            @Override public void onText(WsClient c, String text) { if (text.contains("\"type\":\"hello_ok\"")) hello.countDown(); texts.offer(text); }
            @Override public void onPong(WsClient c, String payload) {}
            @Override public void onClosed(WsClient c, int code, String reason, Throwable error) {}
        });
        ws.start();
        if (!hello.await(15, TimeUnit.SECONDS)) throw new AssertionError("WS hello timeout");

        long pcBefore = System.currentTimeMillis();
        HttpJson.Result health = HttpJson.request(healthUrl, "GET", null, null);
        long pcMid = (pcBefore + System.currentTimeMillis()) / 2;
        long serverNow = longField(health.body, "time");
        long skew = serverNow - pcMid; // same formula as Prefs.setServerClockOffset
        long localTarget = System.currentTimeMillis() + 12000L;
        long runAtForServer = localTarget + skew; // same formula as Prefs.toServerEpoch
        String marker = "HTTPJSON_LIVE_SCHED_" + localTarget;
        String createBody = "{\"title\":\"HTTPJson 定时联调\",\"body\":\"" + marker + "\",\"run_at\":" + runAtForServer + ",\"channel\":\"" + ch + "\"}";
        HttpJson.Result created = HttpJson.request(tasksUrl, "POST", token, createBody);
        if (created.code != 200 || !created.body.contains("\"status\":\"pending\"")) throw new AssertionError("create failed: " + created.body);
        String idA = field(created.body, "id");
        System.out.println("[1/5] WS online first; HttpJson create OK skew_ms=" + skew);

        long runAtB = localTarget + 120000L;
        HttpJson.Result cb = HttpJson.request(tasksUrl, "POST", token, "{\"title\":\"待取消\",\"body\":\"cancel me\",\"run_at\":" + (runAtB + skew) + ",\"channel\":\"" + ch + "\"}");
        String idB = field(cb.body, "id");
        HttpJson.Result cancelB = HttpJson.request(tasksUrl + "/cancel", "POST", token, "{\"id\":\"" + idB + "\"}");
        HttpJson.Result listPending = HttpJson.request(tasksUrl + "?status=pending", "GET", token, null);
        if (cancelB.code != 200 || listPending.body.contains(idB) || !listPending.body.contains(idA)) throw new AssertionError("pending/cancel failed");
        System.out.println("[2/5] Cancel + pending list OK");

        long deadline = System.currentTimeMillis() + 25000L;
        String got = null, gotTimePc = null;
        long pcReceiveAt = 0;
        while (System.currentTimeMillis() < deadline) {
            String s = texts.poll(2, TimeUnit.SECONDS);
            if (s != null && s.contains(marker)) { got = s; pcReceiveAt = System.currentTimeMillis(); break; }
        }
        ws.close();
        if (got == null) throw new AssertionError("Live scheduled push not received");
        long serverMsgTs = longField(got, "ts");
        long serverTriggerDelay = serverMsgTs - runAtForServer;
        long phoneObservedLateness = pcReceiveAt - localTarget;
        System.out.println("[3/5] Live push received seq=" + longField(got, "seq")
            + " server_trigger_delay_ms=" + serverTriggerDelay + " local_observed_delay_ms=" + phoneObservedLateness);
        if (serverTriggerDelay < -500 || serverTriggerDelay > 3000) throw new AssertionError("server trigger off: " + serverTriggerDelay);
        if (phoneObservedLateness < -1500 || phoneObservedLateness > 5000) throw new AssertionError("local observed delay off: " + phoneObservedLateness);

        HttpJson.Result cancelSent = HttpJson.request(tasksUrl + "/cancel", "POST", token, "{\"id\":\"" + idA + "\"}");
        if (cancelSent.code != 409 || !cancelSent.body.contains("task_already_sent")) throw new AssertionError("expected 409");
        System.out.println("[4/5] Cancel already-sent HTTP 409 OK");

        HttpJson.request(tasksUrl + "/delete", "POST", token, "{\"id\":\"" + idA + "\"}");
        HttpJson.request(tasksUrl + "/delete", "POST", token, "{\"id\":\"" + idB + "\"}");
        System.out.println("[5/5] Cleanup via API OK. HttpJson integration PASS");
    }
}

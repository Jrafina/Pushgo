package com.jrafina.pushassistant;

import com.jrafina.pushassistant.net.AiClient;
import com.jrafina.pushassistant.net.WsClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AiClientLiveTest {
    static String strField(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }
    static long longField(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : -1L;
    }

    public static void main(String[] args) throws Exception {
        String mockRoot = args[0]; // no /v1 -> tests 404 fallback to /v1
        String secrets = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8);
        String key = "mock-ai-secret-key";

        List<String> models = AiClient.listModels(mockRoot, key);
        if (!models.contains("demo-chat") || !models.contains("demo-fast")) throw new AssertionError("models list wrong: " + models);
        System.out.println("[1/5] listModels with /models->404->/v1/models fallback OK: " + models);

        boolean threw401 = false;
        try { AiClient.listModels(mockRoot + "/v1", "wrong-secret-123"); }
        catch (Exception e) {
            threw401 = true;
            String msg = String.valueOf(e.getMessage());
            if (!msg.contains("401")) throw new AssertionError("expected 401 message: " + msg);
            if (msg.contains("wrong-secret-123")) throw new AssertionError("secret key leaked in error: " + msg);
        }
        if (!threw401) throw new AssertionError("wrong AI key did not fail");
        System.out.println("[2/5] Wrong AI key 401 and secret redaction in errors OK");

        TimeZone tz = TimeZone.getDefault();
        long tStart = System.currentTimeMillis();
        AiClient.ParsedReminder r65 = AiClient.parseReminder("一分钟之后提醒我喝水", mockRoot, key, "demo-chat", tz);
        long tEnd = System.currentTimeMillis();
        if (!"喝水提醒".equals(r65.title) || !"记得喝水".equals(r65.body)) throw new AssertionError("title/body mismatch");
        if (r65.runAtLocalMs < tStart + 60000L || r65.runAtLocalMs > tEnd + 70000L) throw new AssertionError("runAt time mismatch: " + r65.formattedTime);
        System.out.println("[3/5] parseReminder markdown-fenced JSON + local time parse OK -> " + r65.title + " @ " + r65.formattedTime);

        boolean rejectedPast = false;
        try { AiClient.parseReminder("错误过去时间", mockRoot, key, "demo-chat", tz); }
        catch (Exception e) { rejectedPast = String.valueOf(e.getMessage()).contains("早于当前时间"); }
        if (!rejectedPast) throw new AssertionError("past AI date not rejected");
        System.out.println("[4/5] Hallucinated past timestamp rejected OK");

        // Full pipeline: AI parsed result -> real remote server task -> real WSS push on isolated channel.
        String token = strField(secrets, "token");
        String wss = strField(secrets, "wss_url");
        String httpBase = wss.replaceFirst("wss://", "https://").replaceAll("/ws$", "");
        HttpJson.Result health = HttpJson.request(httpBase + "/health", "GET", null, null);
        long skew = longField(health.body, "time") - System.currentTimeMillis();
        HttpJson.Result st = HttpJson.request(httpBase + "/api/status", "GET", token, null);
        long maxSeq0 = longField(st.body, "max_seq");

        final String ch = "ai_parse_e2e";
        final LinkedBlockingQueue<String> msgs = new LinkedBlockingQueue<String>();
        final CountDownLatch helloOk = new CountDownLatch(1);
        Map<String, String> hdrs = new HashMap<String, String>();
        hdrs.put("Authorization", "Bearer " + token);
        WsClient ws = new WsClient(URI.create(wss), hdrs, 15000, new WsClient.Listener() {
            @Override public void onOpen(WsClient c) {
                c.sendText("{\"type\":\"hello\",\"device\":\"ai-flow-test\",\"channel\":\"" + ch + "\",\"last_seq\":" + maxSeq0 + "}");
            }
            @Override public void onText(WsClient c, String text) { if (text.contains("\"type\":\"hello_ok\"")) helloOk.countDown(); msgs.offer(text); }
            @Override public void onPong(WsClient c, String payload) {}
            @Override public void onClosed(WsClient c, int code, String reason, Throwable error) {}
        });
        ws.start();
        if (!helloOk.await(15, TimeUnit.SECONDS)) throw new AssertionError("WS hello timeout");

        AiClient.ParsedReminder pr = AiClient.parseReminder("十秒之后提醒我喝水", mockRoot, key, "demo-chat", tz);
        long serverRunAt = pr.runAtLocalMs + skew;
        String body = "{\"title\":" + quoteJson(pr.title) + ",\"body\":" + quoteJson(pr.body)
            + ",\"run_at\":" + serverRunAt + ",\"channel\":\"" + ch + "\"}";
        HttpJson.Result created = HttpJson.request(httpBase + "/api/tasks", "POST", token, body);
        if (created.code != 200) throw new AssertionError("server task create failed: " + created.code + " " + created.body);
        String taskId = strField(created.body, "id");

        String got = null;
        long deadline = System.currentTimeMillis() + 25000L;
        while (System.currentTimeMillis() < deadline) {
            String s = msgs.poll(2, TimeUnit.SECONDS);
            if (s != null && s.contains("\"type\":\"message\"") && s.contains("喝水")) { got = s; break; }
        }
        ws.close();
        HttpJson.request(httpBase + "/api/tasks/delete", "POST", token, "{\"id\":\"" + taskId + "\"}");
        if (got == null) throw new AssertionError("AI-parsed task did not trigger WSS push on server");
        long msgTs = longField(got, "ts");
        System.out.println("[5/5] AI parsed result -> real server schedule -> WSS push OK, trigger offset_ms=" + (msgTs - serverRunAt));
    }

    private static String quoteJson(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else b.append(c);
        }
        return b.append('"').toString();
    }
}

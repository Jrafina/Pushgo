package com.jrafina.pushassistant.net;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/** OpenAI-compatible client for model discovery and natural-language reminder parsing. Pure Java, testable on JDK. */
public final class AiClient {
    public static final class ParsedReminder {
        public final String title;
        public final String body;
        public final long runAtLocalMs;
        public final String formattedTime;

        ParsedReminder(String title, String body, long runAtLocalMs) {
            this.title = title;
            this.body = body;
            this.runAtLocalMs = runAtLocalMs;
            this.formattedTime = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(runAtLocalMs));
        }
    }

    private AiClient() {}

    public static boolean isUsableHttpBase(String baseUrl) {
        if (baseUrl == null) return false;
        String b = baseUrl.trim();
        if (b.startsWith("https://")) return true;
        return b.startsWith("http://127.0.0.1") || b.startsWith("http://localhost") || b.startsWith("http://[::1]");
    }

    public static List<String> listModels(String baseUrl, String apiKey) throws Exception {
        String norm = normalizeBase(baseUrl);
        if (apiKey == null || apiKey.trim().isEmpty()) throw new Exception("请填写 API Key");

        List<String> urls = new ArrayList<>();
        if (norm.endsWith("/models")) urls.add(norm);
        else {
            String root = norm.endsWith("/chat/completions") ? norm.substring(0, norm.length() - "/chat/completions".length()) : norm;
            urls.add(root + "/models");
            if (!root.endsWith("/v1")) urls.add(root + "/v1/models");
        }

        Exception last = null;
        for (String u : urls) {
            try {
                HttpResult r = request("GET", u, apiKey.trim(), null, 10000, 20000);
                if (r.code == 404 && urls.size() > 1 && !u.equals(urls.get(urls.size() - 1))) {
                    continue;
                }
                if (r.code < 200 || r.code >= 300) throw httpError(r, apiKey);
                Object parsed = JsonMini.parse(r.body);
                List<?> arr = null;
                if (parsed instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) parsed;
                    if (m.get("data") instanceof List) arr = (List<?>) m.get("data");
                    else if (m.get("models") instanceof List) arr = (List<?>) m.get("models");
                } else if (parsed instanceof List) {
                    arr = (List<?>) parsed;
                }
                if (arr == null) throw new Exception("模型接口返回格式不是 OpenAI 兼容的 data 列表");
                Set<String> ids = new LinkedHashSet<>();
                for (Object item : arr) {
                    String id = null;
                    if (item instanceof Map) {
                        Object v = ((Map<?, ?>) item).get("id");
                        if (v == null) v = ((Map<?, ?>) item).get("name");
                        if (v != null) id = String.valueOf(v).trim();
                    } else if (item instanceof String) {
                        id = ((String) item).trim();
                    }
                    if (id != null && !id.isEmpty() && !id.contains("/models/")) ids.add(id);
                    else if (id != null && id.contains("/models/")) ids.add(id.substring(id.lastIndexOf('/') + 1));
                    if (ids.size() >= 500) break;
                }
                if (ids.isEmpty()) throw new Exception("接口成功返回，但模型列表为空，请检查 Base URL 是否正确");
                return new ArrayList<>(ids);
            } catch (Exception e) {
                last = e;
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.startsWith("AI 密钥无效") || msg.startsWith("AI 接口拒绝") || msg.startsWith("AI 请求过于频繁")) throw e;
            }
        }
        throw last != null ? last : new Exception("查询模型失败");
    }

    public static ParsedReminder parseReminder(String sentence, String baseUrl, String apiKey, String model, TimeZone tz) throws Exception {
        if (sentence == null || sentence.trim().isEmpty()) throw new Exception("请输入一句提醒内容");
        String norm = normalizeBase(baseUrl);
        if (apiKey == null || apiKey.trim().isEmpty()) throw new Exception("请先在设置中填写 API Key");
        if (model == null || model.trim().isEmpty()) throw new Exception("请先在设置中点击「查询模型」并选择模型");
        TimeZone zone = tz == null ? TimeZone.getDefault() : tz;

        SimpleDateFormat zFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE", Locale.CHINA);
        zFmt.setTimeZone(zone);
        String nowText = zFmt.format(new Date());
        int rawOffsetMin = zone.getOffset(System.currentTimeMillis()) / 60000;
        String offsetStr = String.format(Locale.US, "UTC%+03d:%02d", rawOffsetMin / 60, Math.abs(rawOffsetMin % 60));

        String systemPrompt =
            "你是精准的定时提醒解析器。当前用户本地时间是 " + nowText + "（时区 " + zone.getID() + "，" + offsetStr + "）。\n" +
            "用户输入一句提醒或定时通知请求，例如“一分钟之后提醒我喝水”。请解析出提醒标题、正文与绝对本地触发时间。\n" +
            "只输出一个 JSON 对象，不要输出任何解释、markdown 代码块或多余文字，格式严格为：\n" +
            "{\"title\":\"简短标题\",\"body\":\"提醒内容\",\"local_datetime\":\"yyyy-MM-dd HH:mm:ss\"}\n" +
            "规则：\n" +
            "1. 相对时间（如“一分钟之后”“半小时后”“2小时后”“明天早上八点”“今晚20:30”）必须以给定的当前本地时间为基准精确计算；今天已过去的钟点顺延到明天或下一个未来日期。\n" +
            "2. local_datetime 必须严格使用当前正确的年份和 24 小时制格式 yyyy-MM-dd HH:mm:ss，不得猜测成过去年份，不得输出时间戳。\n" +
            "3. title 简洁概括事项（20字以内）；body 是到时展示给用户的自然提醒内容（去掉“请/帮我/在…之后提醒我”等指令外壳，保留提醒事项本身）。\n" +
            "4. 目标时间必须晚于当前本地时间。";

        Map<String, Object> sysMsg = new LinkedHashMap<>();
        sysMsg.put("role", "system");
        sysMsg.put("content", systemPrompt);
        Map<String, Object> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", sentence.trim());
        List<Object> msgs = new ArrayList<>();
        msgs.add(sysMsg);
        msgs.add(userMsg);
        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", model.trim());
        reqBody.put("messages", msgs);
        reqBody.put("stream", Boolean.FALSE);

        List<String> urls = new ArrayList<>();
        if (norm.endsWith("/chat/completions")) urls.add(norm);
        else {
            urls.add(norm + "/chat/completions");
            if (!norm.endsWith("/v1")) urls.add(norm + "/v1/chat/completions");
        }

        Exception last = null;
        for (String u : urls) {
            HttpResult r;
            try {
                r = request("POST", u, apiKey.trim(), JsonMini.stringify(reqBody), 12000, 60000);
            } catch (Exception netErr) {
                last = netErr;
                continue;
            }
            if (r.code == 404 && urls.size() > 1 && !u.equals(urls.get(urls.size() - 1))) {
                last = httpError(r, apiKey);
                continue;
            }
            if (r.code < 200 || r.code >= 300) throw httpError(r, apiKey);
            try {
                return parseChatContent(r.body, sentence.trim(), zone);
            } catch (Exception parseErr) {
                last = parseErr;
            }
        }
        throw last != null ? last : new Exception("AI 解析失败");
    }

    private static ParsedReminder parseChatContent(String body, String originalSentence, TimeZone zone) throws Exception {
        Object rootObj = JsonMini.parse(body);
        if (!(rootObj instanceof Map)) throw new Exception("AI 返回不是 JSON 对象");
        Map<?, ?> root = (Map<?, ?>) rootObj;
        String content = null;
        if (root.get("choices") instanceof List && !((List<?>) root.get("choices")).isEmpty()) {
            Object c0 = ((List<?>) root.get("choices")).get(0);
            if (c0 instanceof Map) {
                Object msgObj = ((Map<?, ?>) c0).get("message");
                if (msgObj instanceof Map) {
                    Map<?, ?> msg = (Map<?, ?>) msgObj;
                    content = extractContentText(msg.get("content"));
                    if (content == null || content.trim().isEmpty()) content = extractContentText(msg.get("reasoning_content"));
                }
                if ((content == null || content.trim().isEmpty()) && ((Map<?, ?>) c0).get("text") instanceof String) {
                    content = (String) ((Map<?, ?>) c0).get("text");
                }
            }
        }
        if (content == null || content.trim().isEmpty()) {
            throw new Exception("AI 没有返回可解析的内容（请确认所选模型是对话模型而非纯 embedding/绘图模型）");
        }

        String trimmed = content.trim();
        String bt = String.valueOf((char) 96);
        if (trimmed.startsWith(bt)) { // Strip markdown backtick code fences without hardcoding backticks.
            int firstNl = trimmed.indexOf('\n');
            if (firstNl > 0) trimmed = trimmed.substring(firstNl + 1).trim();
            while (trimmed.endsWith(bt)) trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        int l = trimmed.indexOf('{');
        int r = trimmed.lastIndexOf('}');
        if (l < 0 || r <= l) throw new Exception("AI 未按要求返回 JSON，请重试");
        Object obj = JsonMini.parse(trimmed.substring(l, r + 1));
        if (!(obj instanceof Map)) throw new Exception("AI 返回的提醒 JSON 格式不正确");
        Map<?, ?> m = (Map<?, ?>) obj;

        String title = str(m.get("title"));
        String bodyText = str(m.get("body"));
        if (bodyText.isEmpty()) bodyText = str(m.get("content"));
        Object dtRaw = m.get("local_datetime");
        if (dtRaw == null) dtRaw = m.get("datetime");
        if (dtRaw == null) dtRaw = m.get("date_time");
        if (dtRaw == null) dtRaw = m.get("time");

        long runAt;
        String pretty;
        if (dtRaw instanceof Number) {
            long num = ((Number) dtRaw).longValue();
            runAt = num < 100000000000L ? num * 1000L : num;
            pretty = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(new Date(runAt));
        } else {
            String dt = dtRaw == null ? "" : String.valueOf(dtRaw).trim().replace('T', ' ');
            Date parsedDate = parseDate(dt, zone);
            if (parsedDate == null) throw new Exception("AI 解析出的时间格式无法识别：" + dt);
            runAt = parsedDate.getTime();
            pretty = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(parsedDate);
        }

        long now = System.currentTimeMillis();
        if (runAt < now - 60000L) throw new Exception("AI 解析出的时间早于当前时间（" + pretty + "），请换更明确的说法（如“5分钟后提醒我…”）重试");
        if (runAt > now + 3L * 365L * 86400_000L) throw new Exception("AI 解析出的时间过远（" + pretty + "），请检查后重试");
        if (title.isEmpty()) title = bodyText.isEmpty() ? "定时提醒" : (bodyText.length() > 20 ? bodyText.substring(0, 20) : bodyText);
        if (bodyText.isEmpty()) bodyText = originalSentence;
        if (title.length() > 60) title = title.substring(0, 60);
        if (bodyText.length() > 7800) bodyText = bodyText.substring(0, 7800);
        return new ParsedReminder(title, bodyText, runAt);
    }

    private static Date parseDate(String s, TimeZone zone) {
        String[] patterns = {"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"};
        for (String p : patterns) {
            try {
                SimpleDateFormat sdf = new SimpleDateFormat(p, Locale.US);
                sdf.setLenient(false);
                sdf.setTimeZone(zone);
                return sdf.parse(s);
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static String extractContentText(Object content) {
        if (content instanceof String) return (String) content;
        if (content instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object part : (List<?>) content) {
                if (part instanceof Map) {
                    Object t = ((Map<?, ?>) part).get("text");
                    if (t instanceof String) sb.append((String) t);
                }
            }
            return sb.toString();
        }
        return null;
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

    private static String normalizeBase(String baseUrl) throws Exception {
        if (!isUsableHttpBase(baseUrl)) throw new Exception("Base URL 需为 https:// 开头（本机测试可用 http://127.0.0.1）");
        String s = baseUrl.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) throw new Exception("Base URL 不能为空");
        return s;
    }

    private static final class HttpResult {
        final int code; final String body;
        HttpResult(int c, String b) { code = c; body = b; }
    }

    private static HttpResult request(String method, String url, String key, String body, int connectMs, int readMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod(method);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestProperty("Authorization", "Bearer " + key);
            c.setRequestProperty("Accept", "application/json");
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                OutputStream os = c.getOutputStream();
                os.write(data);
                os.close();
            }
            int code = c.getResponseCode();
            String text = readLimited(code >= 400 ? c.getErrorStream() : c.getInputStream());
            return new HttpResult(code, text);
        } finally {
            c.disconnect();
        }
    }

    private static String readLimited(InputStream in) throws Exception {
        if (in == null) return "";
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 4 * 1024 * 1024) throw new Exception("AI 响应过大");
                b.write(buf, 0, n);
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static Exception httpError(HttpResult r, String secretKey) {
        String safe = r.body == null ? "" : r.body.replace(secretKey, "***");
        if (safe.length() > 280) safe = safe.substring(0, 280) + "…";
        String prefix;
        if (r.code == 401) prefix = "AI 密钥无效或无权限（401）";
        else if (r.code == 403) prefix = "AI 接口拒绝访问（403），请检查密钥权限或模型权限";
        else if (r.code == 402) prefix = "AI 账户余额/额度不足（402）";
        else if (r.code == 404) prefix = "找不到模型或接口（404），请检查 Base URL 是否以 /v1 结尾以及模型名";
        else if (r.code == 429) prefix = "AI 请求过于频繁或额度受限（429），请稍后重试";
        else if (r.code >= 500) prefix = "AI 服务暂时异常（" + r.code + "），请稍后重试";
        else prefix = "AI 接口返回错误（HTTP " + r.code + "）";
        return new Exception(prefix + (safe.isEmpty() ? "" : "：" + safe));
    }
}

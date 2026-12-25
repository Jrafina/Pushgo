package com.jrafina.pushassistant;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Remote server task API client + small bounded local cache for instant UI rendering. */
public final class TaskApi {
    private static final String TAG = "PushTasks";
    private static final Object CACHE_LOCK = new Object();
    private static List<ScheduledTask> cache = null;

    private TaskApi() {}

    private static File cacheFile(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "tasks_cache.json");
    }

    private static List<ScheduledTask> loadCacheLocked(Context c) {
        if (cache != null) return cache;
        List<ScheduledTask> list = new ArrayList<>();
        if (cacheFile(c).exists()) {
            AtomicFile af = new AtomicFile(cacheFile(c));
            FileInputStream in = null;
            try {
                in = af.openRead();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                JSONArray arr = new JSONArray(new String(buf.toByteArray(), StandardCharsets.UTF_8));
                for (int i = 0; i < arr.length() && list.size() < 150; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) list.add(ScheduledTask.fromJson(o));
                }
            } catch (Throwable t) {
                Log.w(TAG, "cache read failed: " + t);
            } finally {
                if (in != null) try { in.close(); } catch (IOException ignored) {}
            }
        }
        cache = list;
        return list;
    }

    private static void persistLocked(Context c, List<ScheduledTask> list) {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < list.size() && i < 150; i++) arr.put(list.get(i).toJson());
        AtomicFile af = new AtomicFile(cacheFile(c));
        FileOutputStream out = null;
        try {
            out = af.startWrite();
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            af.finishWrite(out);
        } catch (IOException e) {
            if (out != null) af.failWrite(out);
        }
    }

    public static List<ScheduledTask> cached(Context c) {
        synchronized (CACHE_LOCK) {
            return new ArrayList<>(loadCacheLocked(c));
        }
    }

    public static int pendingCountInCache(Context c) {
        int n = 0;
        for (ScheduledTask t : cached(c)) if ("pending".equals(t.status)) n++;
        return n;
    }

    public static List<ScheduledTask> fetchFromServer(Context c) throws Exception {
        String url = Prefs.httpEndpointFromWs(Prefs.getServerUrl(c), "api/tasks") + "?status=all";
        HttpJson.Result r = HttpJson.request(url, "GET", Prefs.getToken(c), null);
        JSONObject root = parseOrThrow(r);
        long srvTime = root.optLong("server_time", 0L);
        if (srvTime > 0) Prefs.setServerClockOffset(c, srvTime - System.currentTimeMillis());
        JSONArray arr = root.optJSONArray("tasks");
        List<ScheduledTask> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length() && list.size() < 200; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) list.add(ScheduledTask.fromJson(o));
            }
        }
        synchronized (CACHE_LOCK) {
            cache = new ArrayList<>(list);
            if (cache.size() > 150) cache = new ArrayList<>(cache.subList(0, 150));
            persistLocked(c, cache);
        }
        return list;
    }

    public static ScheduledTask create(Context c, String title, String body, long runAtMs) throws Exception {
        JSONObject req = new JSONObject();
        req.put("title", title);
        req.put("body", body);
        req.put("run_at", Prefs.toServerEpoch(c, runAtMs)); // Convert phone local epoch to server clock domain.
        req.put("channel", Prefs.getChannel(c));
        req.put("priority", "high");
        req.put("ttl", 604800);
        String url = Prefs.httpEndpointFromWs(Prefs.getServerUrl(c), "api/tasks");
        HttpJson.Result r = HttpJson.request(url, "POST", Prefs.getToken(c), req.toString());
        JSONObject root = parseOrThrow(r);
        JSONObject obj = root.optJSONObject("task");
        if (obj == null) throw new Exception("服务器返回的数据缺少 task 字段");
        ScheduledTask t = ScheduledTask.fromJson(obj);
        synchronized (CACHE_LOCK) {
            List<ScheduledTask> list = loadCacheLocked(c);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).id.equals(t.id)) list.remove(i);
            }
            list.add(t);
            sortTasks(list);
            if (list.size() > 150) list = new ArrayList<>(list.subList(0, 150));
            cache = list;
            persistLocked(c, list);
        }
        return t;
    }

    public static ScheduledTask cancel(Context c, String id) throws Exception {
        JSONObject req = new JSONObject().put("id", id);
        String url = Prefs.httpEndpointFromWs(Prefs.getServerUrl(c), "api/tasks/cancel");
        HttpJson.Result r = HttpJson.request(url, "POST", Prefs.getToken(c), req.toString());
        JSONObject root = parseOrThrow(r);
        JSONObject obj = root.optJSONObject("task");
        ScheduledTask t = obj != null ? ScheduledTask.fromJson(obj) : null;
        if (t != null) replaceInCache(c, t);
        return t;
    }

    public static void deleteRecord(Context c, String id) throws Exception {
        JSONObject req = new JSONObject().put("id", id);
        String url = Prefs.httpEndpointFromWs(Prefs.getServerUrl(c), "api/tasks/delete");
        HttpJson.Result r = HttpJson.request(url, "POST", Prefs.getToken(c), req.toString());
        parseOrThrow(r);
        synchronized (CACHE_LOCK) {
            List<ScheduledTask> list = loadCacheLocked(c);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).id.equals(id)) list.remove(i);
            }
            persistLocked(c, list);
        }
    }

    private static void replaceInCache(Context c, ScheduledTask updated) {
        synchronized (CACHE_LOCK) {
            List<ScheduledTask> list = loadCacheLocked(c);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id.equals(updated.id)) {
                    list.set(i, updated);
                    break;
                }
            }
            sortTasks(list);
            persistLocked(c, list);
        }
    }

    private static void sortTasks(List<ScheduledTask> list) {
        list.sort((a, b) -> {
            boolean ap = "pending".equals(a.status), bp = "pending".equals(b.status);
            if (ap != bp) return ap ? -1 : 1;
            if (ap) return Long.compare(a.runAt, b.runAt);
            long ac = a.sentAt > 0 ? a.sentAt : (a.cancelledAt > 0 ? a.cancelledAt : a.createdAt);
            long bc = b.sentAt > 0 ? b.sentAt : (b.cancelledAt > 0 ? b.cancelledAt : b.createdAt);
            return Long.compare(bc, ac);
        });
    }

    private static JSONObject parseOrThrow(HttpJson.Result r) throws Exception {
        JSONObject obj = null;
        try { obj = new JSONObject(r.body == null ? "{}" : r.body); } catch (Throwable ignored) {}
        if (r.code < 200 || r.code >= 300 || obj == null || !obj.optBoolean("ok", false)) {
            String err = obj != null ? obj.optString("error", "") : "";
            String friendly;
            if (r.code == 401) friendly = "访问令牌 Token 无效（401），请到设置中检查";
            else if ("invalid_run_at".equals(err)) friendly = "推送时间无效或过于久远，请重新选择时间";
            else if ("task_already_sent".equals(err)) friendly = "这条任务已经推送了，无法取消";
            else if (r.code == 429) friendly = "操作过于频繁或待推送任务已达上限，请稍后再试";
            else friendly = (err == null || err.isEmpty() ? r.body : err);
            throw new Exception("HTTP " + r.code + "：" + friendly);
        }
        return obj;
    }
}

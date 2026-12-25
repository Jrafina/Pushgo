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

/** Bounded (200 entries), atomic JSON history. No database connection kept open in memory. */
public final class HistoryStore {
    public static final int MAX_ITEMS = 200;
    private static final Object LOCK = new Object();
    private static List<Entry> cache = null;

    public static final class Entry {
        public long seq;
        public String id = "";
        public String title = "";
        public String body = "";
        public String channel = "default";
        public long ts;
    }

    private static File file(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "messages.json");
    }

    private static List<Entry> loadLocked(Context c) {
        if (cache != null) return cache;
        List<Entry> list = new ArrayList<>();
        if (!file(c).exists()) { cache = list; return list; } // Fresh install: no warning log needed.
        AtomicFile af = new AtomicFile(file(c));
        FileInputStream in = null;
        try {
            in = af.openRead();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            String text = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim();
            if (!text.isEmpty()) {
                JSONArray arr = new JSONArray(text);
                for (int i = 0; i < arr.length() && list.size() < MAX_ITEMS; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Entry e = new Entry();
                    e.seq = o.optLong("seq", 0L);
                    e.id = o.optString("id", "");
                    e.title = o.optString("title", "");
                    e.body = o.optString("body", "");
                    e.channel = o.optString("channel", "default");
                    e.ts = o.optLong("ts", 0L);
                    list.add(e);
                }
            }
        } catch (Throwable t) {
            Log.w("PushHistory", "Failed to read history: " + t);
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }
        cache = list;
        return list;
    }

    /** Returns true if this message is new; duplicate seq/id are ignored safely. */
    public static boolean addIfAbsent(Context c, Entry e) {
        synchronized (LOCK) {
            List<Entry> list = loadLocked(c);
            for (Entry old : list) {
                if (e.seq > 0 && old.seq == e.seq) return false;
                if (e.id != null && !e.id.isEmpty() && e.id.equals(old.id)) return false;
            }
            list.add(0, e);
            while (list.size() > MAX_ITEMS) list.remove(list.size() - 1);
            persistLocked(c, list);
            return true;
        }
    }

    public static List<Entry> recent(Context c, int limit) {
        synchronized (LOCK) {
            List<Entry> src = loadLocked(c);
            int n = Math.min(limit, src.size());
            List<Entry> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) out.add(src.get(i));
            return out;
        }
    }

    public static Entry findBySeq(Context c, long seq) {
        if (seq <= 0) return null;
        synchronized (LOCK) {
            for (Entry e : loadLocked(c)) {
                if (e.seq == seq) return e;
            }
            return null;
        }
    }

    public static void removeBySeq(Context c, long seq) {
        synchronized (LOCK) {
            List<Entry> list = loadLocked(c);
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).seq == seq) list.remove(i);
            }
            persistLocked(c, list);
        }
    }

    public static void clear(Context c) {
        synchronized (LOCK) {
            cache = new ArrayList<>();
            file(c).delete();
        }
    }

    private static void persistLocked(Context c, List<Entry> list) {
        JSONArray arr = new JSONArray();
        for (Entry e : list) {
            JSONObject o = new JSONObject();
            try {
                o.put("seq", e.seq);
                o.put("id", e.id);
                o.put("title", e.title);
                o.put("body", e.body);
                o.put("channel", e.channel);
                o.put("ts", e.ts);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        AtomicFile af = new AtomicFile(file(c));
        FileOutputStream out = null;
        try {
            out = af.startWrite();
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            af.finishWrite(out);
        } catch (IOException e) {
            Log.w("PushHistory", "Failed to persist history", e);
            if (out != null) af.failWrite(out);
        }
    }
}

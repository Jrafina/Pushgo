package com.jrafina.pushassistant;

import org.json.JSONObject;

public final class ScheduledTask {
    public String id = "";
    public String title = "";
    public String body = "";
    public String channel = "default";
    public String priority = "high";
    public long ttl = 604800L;
    public long runAt;
    public long createdAt;
    public String status = "pending"; // pending, sent, cancelled
    public long sentAt;     // 0 means null
    public long cancelledAt; // 0 means null
    public long messageSeq;  // 0 means null

    public static ScheduledTask fromJson(JSONObject o) {
        ScheduledTask t = new ScheduledTask();
        t.id = o.optString("id", "");
        t.title = o.optString("title", "");
        t.body = o.optString("body", "");
        t.channel = o.optString("channel", "default");
        t.priority = o.optString("priority", "high");
        t.ttl = o.optLong("ttl", 604800L);
        t.runAt = o.optLong("run_at", 0L);
        t.createdAt = o.optLong("created_at", 0L);
        t.status = o.optString("status", "pending");
        t.sentAt = o.optLong("sent_at", 0L);
        t.cancelledAt = o.optLong("cancelled_at", 0L);
        t.messageSeq = o.optLong("message_seq", 0L);
        return t;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("title", title);
            o.put("body", body);
            o.put("channel", channel);
            o.put("priority", priority);
            o.put("ttl", ttl);
            o.put("run_at", runAt);
            o.put("created_at", createdAt);
            o.put("status", status);
            o.put("sent_at", sentAt > 0 ? sentAt : JSONObject.NULL);
            o.put("cancelled_at", cancelledAt > 0 ? cancelledAt : JSONObject.NULL);
            o.put("message_seq", messageSeq > 0 ? messageSeq : JSONObject.NULL);
        } catch (Throwable ignored) {}
        return o;
    }
}

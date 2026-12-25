package com.jrafina.pushassistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class Prefs {
    private static final String FILE = "push_settings";
    public static final String DEFAULT_CHANNEL = "default";
    public static final int DEFAULT_HEARTBEAT_SEC = 180;

    private Prefs() {}

    public static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context c) { return sp(c).getBoolean("enabled", false); }
    public static void setEnabled(Context c, boolean v) { sp(c).edit().putBoolean("enabled", v).apply(); }

    public static String getServerUrl(Context c) {
        String s = sp(c).getString("server_url", BuildConfig.DEFAULT_SERVER_URL);
        return s == null || s.trim().isEmpty() ? BuildConfig.DEFAULT_SERVER_URL : s.trim();
    }

    public static String getToken(Context c) {
        String s = sp(c).getString("token", BuildConfig.DEFAULT_TOKEN);
        return s == null ? "" : s.trim();
    }

    public static String getChannel(Context c) {
        return sanitizeChannel(sp(c).getString("channel", DEFAULT_CHANNEL));
    }

    public static String sanitizeChannel(String raw) {
        if (raw == null) return DEFAULT_CHANNEL;
        String s = raw.trim();
        return s.matches("[a-zA-Z0-9_.-]{1,64}") ? s : DEFAULT_CHANNEL;
    }

    public static String getDeviceId(Context c) {
        SharedPreferences p = sp(c);
        String id = p.getString("device_id", "");
        if (id == null || id.length() < 8) {
            id = UUID.randomUUID().toString();
            p.edit().putString("device_id", id).apply();
        }
        return id;
    }

    public static String getDeviceName(Context c) {
        String custom = sp(c).getString("device_name", "");
        if (custom != null && !custom.trim().isEmpty()) return custom.trim();
        String model = (Build.MODEL == null ? "Android" : Build.MODEL.trim());
        return model.length() > 48 ? model.substring(0, 48) : model;
    }

    // ---- AI one-sentence reminder parsing settings ----
    public static String getAiBaseUrl(Context c) { return sp(c).getString("ai_base_url", "").trim(); }
    public static String getAiApiKey(Context c) { return sp(c).getString("ai_api_key", "").trim(); }
    public static String getAiModel(Context c) { return sp(c).getString("ai_model", "").trim(); }

    public static void saveAiConnection(Context c, String baseUrl, String apiKey) {
        sp(c).edit().putString("ai_base_url", baseUrl == null ? "" : baseUrl.trim())
            .putString("ai_api_key", apiKey == null ? "" : apiKey.trim()).apply();
    }

    public static void setAiModel(Context c, String model) {
        sp(c).edit().putString("ai_model", model == null ? "" : model.trim()).apply();
    }

    public static boolean isAiConfigured(Context c) {
        return !getAiBaseUrl(c).isEmpty() && !getAiApiKey(c).isEmpty() && !getAiModel(c).isEmpty();
    }

    public static void setAiModelsList(Context c, List<String> models) {
        JSONArray arr = new JSONArray();
        if (models != null) for (String m : models) arr.put(m);
        sp(c).edit().putString("ai_models_json", arr.toString()).apply();
    }

    public static List<String> getAiModelsList(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp(c).getString("ai_models_json", "[]"));
            for (int i = 0; i < arr.length() && i < 500; i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static int getHeartbeatSec(Context c) {
        return Math.max(60, Math.min(900, sp(c).getInt("heartbeat_sec", DEFAULT_HEARTBEAT_SEC)));
    }

    public static boolean isAutoBoot(Context c) { return sp(c).getBoolean("auto_boot", true); }
    public static boolean isWakeLock(Context c) { return sp(c).getBoolean("wake_lock", true); }
    public static boolean isSound(Context c) { return sp(c).getBoolean("sound", true); }
    public static boolean isLockscreenContent(Context c) { return sp(c).getBoolean("lockscreen_content", true); }
    public static boolean isFullScreenWake(Context c) { return sp(c).getBoolean("full_screen_wake", false); }

    public static long getLastSeq(Context c) { return sp(c).getLong("last_seq", 0L); }

    /** server_epoch_ms - phone_epoch_ms, learned from hello_ok and task API responses. */
    public static long getServerClockOffset(Context c) {
        return sp(c).getLong("clock_offset_ms", 0L);
    }

    public static void setServerClockOffset(Context c, long offsetMs) {
        if (Math.abs(offsetMs) > 24L * 3600_000L) return;
        long prev = getServerClockOffset(c);
        if (Math.abs(offsetMs - prev) > 400L) { // Avoid flash writes for tiny network RTT jitter.
            sp(c).edit().putLong("clock_offset_ms", offsetMs).apply();
        }
    }

    public static long toServerEpoch(Context c, long localMs) { return localMs + getServerClockOffset(c); }
    public static long toLocalEpoch(Context c, long serverMs) { return serverMs - getServerClockOffset(c); }
    public static long getReceivedCount(Context c) { return sp(c).getLong("received_count", 0L); }

    public static void onMessageAccepted(Context c, long seq) {
        SharedPreferences p = sp(c);
        p.edit()
            .putLong("last_seq", Math.max(p.getLong("last_seq", 0L), seq))
            .putLong("received_count", p.getLong("received_count", 0L) + 1L)
            .apply();
    }

    public static void saveConfig(Context c, String url, String token, String channel,
                                  int heartbeatSec, String deviceName,
                                  boolean autoBoot, boolean wakeLock, boolean sound,
                                  boolean lockContent, boolean fullScreen) {
        SharedPreferences p = sp(c);
        String oldUrl = getServerUrl(c);
        String oldChannel = getChannel(c);
        String cleanChannel = sanitizeChannel(channel);
        SharedPreferences.Editor e = p.edit()
            .putString("server_url", url.trim())
            .putString("token", token.trim())
            .putString("channel", cleanChannel)
            .putInt("heartbeat_sec", Math.max(60, Math.min(900, heartbeatSec)))
            .putString("device_name", deviceName.trim())
            .putBoolean("auto_boot", autoBoot)
            .putBoolean("wake_lock", wakeLock)
            .putBoolean("sound", sound)
            .putBoolean("lockscreen_content", lockContent)
            .putBoolean("full_screen_wake", fullScreen);
        if (!oldUrl.equals(url.trim()) || !oldChannel.equals(cleanChannel)) {
            e.putLong("last_seq", 0L); // New source/channel: replay server backlog instead of skipping it.
        }
        e.apply();
    }

    public static void resetCursor(Context c) {
        sp(c).edit().putLong("last_seq", 0L).apply();
    }

    public static int nextNotificationId(Context c) {
        int n = sp(c).getInt("notif_id", 1000) + 1;
        if (n > 100000000) n = 1001;
        sp(c).edit().putInt("notif_id", n).apply();
        return n;
    }

    /** Derive https://host/push/api/... from wss://host/push/ws. */
    public static String httpEndpointFromWs(String wsUrl, String apiName) {
        String s = wsUrl == null ? "" : wsUrl.trim();
        if (s.startsWith("wss://")) s = "https://" + s.substring(6);
        else if (s.startsWith("ws://")) s = "http://" + s.substring(5);
        int slash = s.indexOf('/', s.indexOf("://") + 3);
        if (slash >= 0) {
            String suffix = s.substring(slash);
            if (suffix.endsWith("/ws")) {
                s = s.substring(0, s.length() - 3) + "/" + apiName;
                return s;
            }
        }
        return s.replaceAll("/+$", "") + "/" + apiName;
    }
}

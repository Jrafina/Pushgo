package com.jrafina.pushassistant;

import android.app.AlarmManager;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import com.jrafina.pushassistant.net.WsClient;

import org.json.JSONObject;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * CMFA-inspired lifecycle, intentionally without VpnService or a native proxy core:
 * - foreground service (specialUse) + START_STICKY + stopWithTask=false
 * - NetworkCallback reconnects on connectivity changes (no polling when connected)
 * - optional WakeLock with timeout renewal for lock-screen delivery
 * - bounded exponential backoff and delayed AlarmManager watchdog only while disconnected
 */
public class PushService extends Service {
    public static final String ACTION_START = "com.jrafina.pushassistant.action.START";
    public static final String ACTION_STOP = "com.jrafina.pushassistant.action.STOP";
    public static final String ACTION_RELOAD = "com.jrafina.pushassistant.action.RELOAD";
    public static final String ACTION_RECONNECT = "com.jrafina.pushassistant.action.RECONNECT";
    public static final String ACTION_APPLY_PREFS = "com.jrafina.pushassistant.action.APPLY_PREFS";

    private HandlerThread thread;
    private Handler handler;
    private final Object writeSync = new Object();
    private WsClient client;
    private int generation = 0;
    private boolean connected = false;
    private long reconnectAttempt = 0L;
    private long lastWatchdogScheduledElapsed = 0L;
    private PowerManager.WakeLock wakeLock;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Network lastDefaultNetwork;
    private final Random random = new Random();

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override public void run() {
            if (!Prefs.isEnabled(PushService.this)) return;
            WsClient c = client;
            if (c != null) {
                long now = System.currentTimeMillis();
                long hbMs = TimeUnit.SECONDS.toMillis(Prefs.getHeartbeatSec(PushService.this));
                if (now - c.getLastReceiveAt() > hbMs * 2L + 30000L) {
                    // Half-open TCP connection (typical after Doze / NAT expiry): force reconnect.
                    reconnectNow();
                    return;
                }
                byte[] payload = ByteBuffer.allocate(8).putLong(now).array();
                c.sendPing(payload);
            }
            scheduleHeartbeat();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        NotificationHelper.createChannels(this);
        Compat.startForeground(this, NotificationHelper.FOREGROUND_ID,
            NotificationHelper.buildForeground(this, "正在启动推送服务…"));
        RuntimeState.serviceRunning = true;
        RuntimeState.state = "CONNECTING";
        RuntimeState.detail = "正在启动推送服务…";

        thread = new HandlerThread("push-service-loop");
        thread.start();
        handler = new Handler(thread.getLooper());

        renewWakeLockIfNeeded();
        registerNetworkObserver();
        scheduleHeartbeat();
        handler.postDelayed(wakeRenewRunnable, TimeUnit.MINUTES.toMillis(4));
        StateBus.stateChanged(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopForUser();
            return START_NOT_STICKY;
        }
        if (ACTION_APPLY_PREFS.equals(action)) {
            if (Prefs.isEnabled(this) && handler != null) {
                handler.post(new Runnable() {
                    @Override public void run() { renewWakeLockIfNeeded(); scheduleHeartbeat(); }
                });
            }
            return Prefs.isEnabled(this) ? START_STICKY : START_NOT_STICKY;
        }
        if (!Prefs.isEnabled(this)) {
            // Stale intent or system redelivery after an explicit user stop.
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_RELOAD.equals(action) || ACTION_RECONNECT.equals(action) || ACTION_START.equals(action)
                || intent == null || action == null) {
            handler.post(new Runnable() {
                @Override public void run() { startFreshConnection(); }
            });
        }
        return START_STICKY;
    }

    private void stopForUser() {
        Prefs.setEnabled(this, false);
        generation++;
        WsClient old = client;
        client = null;
        connected = false;
        if (old != null) old.close();
        handler.removeCallbacksAndMessages(null);
        cancelWatchdog();
        releaseWakeLock();
        RuntimeState.state = "STOPPED";
        RuntimeState.detail = "服务已停止";
        RuntimeState.lastError = "";
        updateForeground("Pushgo已停止");
        StateBus.stateChanged(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void startFreshConnection() {
        if (!Prefs.isEnabled(this)) return;
        final int myGen = ++generation;
        WsClient old = client;
        client = null;
        connected = false;
        if (old != null) old.close();
        handler.removeCallbacks(reconnectRunnable);
        handler.removeCallbacks(connectTimeoutRunnable);

        String url = Prefs.getServerUrl(this);
        final String token = Prefs.getToken(this);
        String hostLabel = url;
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.US);
            if (!"wss".equals(scheme) && !"ws".equals(scheme)) throw new IllegalArgumentException("URL 必须以 wss:// 或 ws:// 开头");
            if (uri.getHost() == null) throw new IllegalArgumentException("URL 缺少主机名");
            hostLabel = uri.getHost();
            if (token.isEmpty()) {
                setWaitingState("未填写访问令牌", "请在 App 内填写服务器访问令牌后点击保存");
                scheduleReconnect(300000L);
                return;
            }

            if (!hasNetwork()) {
                RuntimeState.state = "NO_NETWORK";
                RuntimeState.detail = "等待网络连接…";
                RuntimeState.lastError = "";
                updateForeground("等待网络连接…");
                StateBus.stateChanged(this);
                scheduleReconnect(20000L);
                scheduleWatchdog(300000L);
                return;
            }

            final WsClient current = new WsClient(uri, buildHeaders(), 15000, new WsClient.Listener() {
                @Override public void onOpen(final WsClient c) {
                    handler.post(new Runnable() {
                        @Override public void run() { handleOpen(myGen, c); }
                    });
                }

                @Override public void onText(WsClient c, final String text) {
                    handler.post(new Runnable() {
                        @Override public void run() { handleText(myGen, text); }
                    });
                }

                @Override public void onPong(WsClient c, String payload) {
                    RuntimeState.lastPongAt = System.currentTimeMillis();
                }

                @Override public void onClosed(WsClient c, final int code, final String reason, final Throwable error) {
                    handler.post(new Runnable() {
                        @Override public void run() { handleClosed(myGen, code, reason, error); }
                    });
                }
            });
            client = current;
            RuntimeState.state = "CONNECTING";
            RuntimeState.detail = "正在连接 " + hostLabel + "…";
            RuntimeState.lastError = "";
            updateForeground(RuntimeState.detail);
            StateBus.stateChanged(this);
            current.start();

            connectTimeoutTarget = current;
            connectTimeoutGen = myGen;
            handler.postDelayed(connectTimeoutRunnable, 20000L);
        } catch (Throwable e) {
            RuntimeState.state = "WAITING";
            RuntimeState.detail = "服务器地址无效: " + safeMessage(e);
            RuntimeState.lastError = safeMessage(e);
            updateForeground(RuntimeState.detail);
            StateBus.stateChanged(this);
            scheduleReconnect(300000L);
        }
    }

    private WsClient connectTimeoutTarget;
    private int connectTimeoutGen = -1;
    private final Runnable connectTimeoutRunnable = new Runnable() {
        @Override public void run() {
            WsClient t = connectTimeoutTarget;
            if (t != null && client == t && connectTimeoutGen == generation && !connected) {
                try { t.close(); } catch (Throwable ignored) {}
            }
        }
    };

    private final Runnable reconnectRunnable = new Runnable() {
        @Override public void run() {
            startFreshConnection();
        }
    };

    private void handleOpen(int myGen, WsClient c) {
        if (myGen != generation || client != c || !Prefs.isEnabled(this)) return;
        try {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("device", Prefs.getDeviceId(this));
            hello.put("device_name", Prefs.getDeviceName(this));
            hello.put("channel", Prefs.getChannel(this));
            hello.put("last_seq", Prefs.getLastSeq(this));
            hello.put("version", 1);
            c.sendText(hello.toString());
            RuntimeState.detail = "安全通道已建立，正在同步消息…";
            updateForeground(RuntimeState.detail);
            StateBus.stateChanged(this);
        } catch (Throwable ignored) {
        }
    }

    private void handleText(int myGen, String text) {
        if (myGen != generation || !Prefs.isEnabled(this)) return;
        try {
            JSONObject o = new JSONObject(text);
            String type = o.optString("type", "");
            if ("hello_ok".equals(type)) {
                connected = true;
                reconnectAttempt = 0L;
                RuntimeState.lastConnectedAt = System.currentTimeMillis();
                long srvTime = o.optLong("server_time", 0L);
                if (srvTime > 0) Prefs.setServerClockOffset(this, srvTime - System.currentTimeMillis());
                RuntimeState.state = "CONNECTED";
                RuntimeState.detail = "已连接 · 正在实时接收消息";
                RuntimeState.lastError = "";
                cancelWatchdog();
                updateForeground("已连接 · 实时接收推送消息");
                scheduleHeartbeat(); // Reset heartbeat timer from a freshly active link.
                StateBus.stateChanged(this);
                StateBus.tasksChanged(this); // Refresh server task cache after reconnect.
            } else if ("tasks_changed".equals(type)) {
                StateBus.tasksChanged(this);
            } else if ("pong".equals(type)) {
                RuntimeState.lastPongAt = System.currentTimeMillis();
            } else if ("message".equals(type)) {
                HistoryStore.Entry e = new HistoryStore.Entry();
                e.seq = o.optLong("seq", 0L);
                e.id = o.optString("id", "");
                e.title = o.optString("title", "消息提醒");
                e.body = o.optString("body", "");
                e.channel = o.optString("channel", Prefs.getChannel(this));
                e.ts = o.optLong("ts", System.currentTimeMillis());
                String priority = o.optString("priority", "high");
                boolean added = HistoryStore.addIfAbsent(this, e);
                if (added) {
                    Prefs.onMessageAccepted(this, e.seq);
                    RuntimeState.lastMessageAt = System.currentTimeMillis();
                    RuntimeState.sessionMessages++;
                    NotificationHelper.notifyMessage(this, e.seq, e.title, e.body, e.ts, priority);
                    StateBus.messageArrived(this);
                } else {
                    Prefs.sp(this).edit().putLong("last_seq", Math.max(Prefs.getLastSeq(this), e.seq)).apply();
                }
            }
        } catch (Throwable t) {
            // Bad JSON or unexpected payload: ignore message without dropping healthy connection.
            RuntimeState.lastError = "忽略无法解析的消息: " + safeMessage(t);
        }
    }

    private void handleClosed(int myGen, int code, String reason, Throwable error) {
        if (myGen != generation) return;
        client = null;
        connected = false;
        handler.removeCallbacks(connectTimeoutRunnable);
        if (!Prefs.isEnabled(this)) return;

        String err = error == null ? "" : safeMessage(error);
        RuntimeState.lastError = err.isEmpty() ? (reason == null ? "" : reason) : err;
        boolean authFail = err.contains("HTTP 401") || code == 4401;
        RuntimeState.state = authFail ? "WAITING" : "CONNECTING";
        RuntimeState.detail = authFail ? "鉴权失败（401）：请检查 Token 是否正确"
            : (hasNetwork() ? "连接已断开，等待自动重连…" : "网络不可用，等待恢复…");
        updateForeground(RuntimeState.detail);
        StateBus.stateChanged(this);

        long delay;
        if (authFail) {
            delay = 300000L; // 5 minutes for bad credentials, not tight loop.
        } else {
            long[] steps = {2000L, 5000L, 10000L, 20000L, 40000L, 60000L, 120000L};
            int idx = (int) Math.min(reconnectAttempt, steps.length - 1);
            delay = steps[idx] + random.nextInt((int) Math.min(10000L, steps[idx] / 4L + 1L));
            reconnectAttempt++;
        }
        scheduleReconnect(delay);
        scheduleWatchdog(Math.max(delay * 2L, 60000L));
    }

    private void setWaitingState(String state, String detail) {
        RuntimeState.state = state;
        RuntimeState.detail = detail;
        updateForeground(detail);
        StateBus.stateChanged(this);
    }

    private void scheduleReconnect(long delayMs) {
        handler.removeCallbacks(reconnectRunnable);
        handler.postDelayed(reconnectRunnable, delayMs);
    }

    private void reconnectNow() {
        if (!Prefs.isEnabled(this)) return;
        scheduleReconnect(100L);
    }

    private final Runnable wakeRenewRunnable = new Runnable() {
        @Override public void run() {
            renewWakeLockIfNeeded();
            handler.postDelayed(wakeRenewRunnable, TimeUnit.MINUTES.toMillis(4));
        }
    };

    private void scheduleHeartbeat() {
        handler.removeCallbacks(heartbeatRunnable);
        long hbMs = TimeUnit.SECONDS.toMillis(Prefs.getHeartbeatSec(this));
        handler.postDelayed(heartbeatRunnable, hbMs);
    }

    private Map<String, String> buildHeaders() {
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", "Bearer " + Prefs.getToken(this));
        h.put("X-Device-Id", Prefs.getDeviceId(this));
        h.put("User-Agent", "PushAssistant/1.0 (Android)");
        return h;
    }

    private boolean hasNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            return caps == null || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable t) {
            return true; // Let socket connect be the final arbiter if ConnectivityManager fails.
        }
    }

    private void registerNetworkObserver() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            lastDefaultNetwork = cm.getActiveNetwork();
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(final Network network) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (!Prefs.isEnabled(PushService.this)) return;
                            Network prev = lastDefaultNetwork;
                            lastDefaultNetwork = network;
                            // Reconnect only on default network switch or when disconnected (not secondary Wi-Fi events).
                            boolean switched = prev != null && !prev.equals(network);
                            if (!connected || switched) {
                                handler.removeCallbacks(reconnectRunnable);
                                handler.postDelayed(reconnectRunnable, 800L);
                            }
                        }
                    });
                }

                @Override public void onLost(final Network network) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (!Prefs.isEnabled(PushService.this)) return;
                            if (!hasNetwork()) {
                                lastDefaultNetwork = null;
                                WsClient c = client;
                                if (c != null) c.close(); // Unblock reader immediately when last network lost.
                            }
                        }
                    });
                }
            };
            // Tracks only the default route; avoids waking on background/secondary network callbacks.
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable ignored) {
            networkCallback = null;
        }
    }

    private void renewWakeLockIfNeeded() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            if (Prefs.isWakeLock(this)) {
                if (wakeLock == null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pushassistant:ws");
                    wakeLock.setReferenceCounted(false);
                }
                // Explicit release+acquire resets the timeout on non-reference-counted locks.
                // Auto-expires within 10 minutes even if Android kills our process without onDestroy().
                if (wakeLock.isHeld()) wakeLock.release();
                wakeLock.acquire(TimeUnit.MINUTES.toMillis(10));
            } else {
                releaseWakeLock();
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        wakeLock = null;
    }

    private void updateForeground(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NotificationHelper.FOREGROUND_ID,
                NotificationHelper.buildForeground(this, text));
        } catch (Throwable ignored) {}
    }

    private void scheduleWatchdog(long delayMs) {
        long nowElapsed = SystemClock.elapsedRealtime();
        if (nowElapsed - lastWatchdogScheduledElapsed < TimeUnit.MINUTES.toMillis(5)) return;
        lastWatchdogScheduledElapsed = nowElapsed;
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(this, WatchdogReceiver.class).setAction(WatchdogReceiver.ACTION_WATCHDOG);
            PendingIntent pi = PendingIntent.getBroadcast(this, 77, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi);
        } catch (Throwable ignored) {}
    }

    private void cancelWatchdog() {
        try {
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            Intent i = new Intent(this, WatchdogReceiver.class).setAction(WatchdogReceiver.ACTION_WATCHDOG);
            PendingIntent pi = PendingIntent.getBroadcast(this, 77, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            if (am != null) am.cancel(pi);
            pi.cancel();
            lastWatchdogScheduledElapsed = 0L;
        } catch (Throwable ignored) {}
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) m = t.getClass().getSimpleName();
        return m.length() > 140 ? m.substring(0, 140) : m;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        // stopWithTask=false keeps the service running; schedule a gentle fallback if disconnected.
        if (Prefs.isEnabled(this) && !connected) scheduleWatchdog(TimeUnit.MINUTES.toMillis(3));
    }

    @Override public void onDestroy() {
        generation++;
        RuntimeState.serviceRunning = false;
        if (Prefs.isEnabled(this)) {
            RuntimeState.state = "CONNECTING";
            RuntimeState.detail = "后台服务被系统回收，尝试恢复…";
            scheduleWatchdog(TimeUnit.MINUTES.toMillis(1));
        } else {
            RuntimeState.state = "STOPPED";
            RuntimeState.detail = "服务未开启";
        }
        WsClient old = client;
        client = null;
        connected = false;
        if (old != null) old.close();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {}
            networkCallback = null;
        }
        releaseWakeLock();
        if (thread != null) thread.quitSafely();
        StateBus.stateChanged(this);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    public static boolean isRunning() { return RuntimeState.serviceRunning; }
}

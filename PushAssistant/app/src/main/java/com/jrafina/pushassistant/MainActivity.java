package com.jrafina.pushassistant;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

@android.annotation.SuppressLint({"SetTextI18n", "BatteryLife"}) // Sideloaded personal push client; Chinese UI built programmatically.
public class MainActivity extends Activity {
    private static final int COLOR_ACCENT = 0xFF1F65F5;
    private static final int COLOR_BG = 0xFFF3F5F9;
    private static final int COLOR_TEXT = 0xFF1B1F27;
    private static final int COLOR_SUB = 0xFF687286;
    private static final int COLOR_GREEN = 0xFF129A56;
    private static final int COLOR_ORANGE = 0xFFD97B00;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;
    private boolean receiverRegistered = false;
    private boolean suppressSwitch = false;

    private LinearLayout historyContainer;
    private LinearLayout uiRoot;
    private TextView tvStatusBadge, tvStatusDetail, tvStatusMeta, tvBattery, tvNotify, tvSaveHint;
    private Switch swEnabled, swAutoBoot, swWakeLock, swSound, swLockContent, swFullScreen;
    private EditText etUrl, etToken, etHeartbeat, etChannel, etDeviceName;
    private boolean tokenVisible = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshStatus();
            if (intent != null && StateBus.ACTION_MESSAGE.equals(intent.getAction())) {
                refreshHistory();
            }
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        excludeCurrentTasksFromRecents();
        ioExecutor = Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "push-ui-http");
                t.setDaemon(true);
                return t;
            }
        });
        NotificationHelper.createChannels(this);
        buildUi();
        refreshStatus();
        refreshHistory();
    }

    @Override protected void onResume() {
        super.onResume();
        excludeCurrentTasksFromRecents();
        refreshStatus();
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(StateBus.ACTION_STATE);
            f.addAction(StateBus.ACTION_MESSAGE);
            Compat.registerInternalReceiver(this, stateReceiver, f);
            receiverRegistered = true;
        }
        refreshStatus();
    }

    @Override protected void onStop() {
        if (receiverRegistered) {
            try { unregisterReceiver(stateReceiver); } catch (IllegalArgumentException ignored) {}
            receiverRegistered = false;
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (ioExecutor != null) ioExecutor.shutdownNow();
        super.onDestroy();
    }

    private void excludeCurrentTasksFromRecents() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                for (ActivityManager.AppTask task : am.getAppTasks()) {
                    task.setExcludeFromRecents(true);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(COLOR_BG);
        sv.setClipToPadding(false);
        uiRoot = new LinearLayout(this);
        LinearLayout root = uiRoot;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(36));
        sv.addView(root);
        setContentView(sv);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), 0, dp(2), dp(12));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        iconLp.setMargins(0, 0, dp(12), 0);
        header.addView(icon, iconLp);
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(label("推送助手", 23, COLOR_TEXT, true));
        titleCol.addView(label("低功耗长连接 · 控制中心磁贴直启 · 不占任务列表", 12, COLOR_SUB, false));
        header.addView(titleCol);
        root.addView(header);

        // Status card
        LinearLayout status = card();
        tvStatusBadge = label("● 服务未开启", 20, COLOR_TEXT, true);
        status.addView(tvStatusBadge);
        tvStatusDetail = label("", 14, COLOR_SUB, false);
        tvStatusDetail.setPadding(0, dp(6), 0, dp(10));
        status.addView(tvStatusDetail);

        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView swTitle = label("开启消息推送服务", 16, COLOR_TEXT, true);
        LinearLayout.LayoutParams swTitleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        swRow.addView(swTitle, swTitleLp);
        swEnabled = new Switch(this);
        swRow.addView(swEnabled);
        status.addView(swRow);

        tvStatusMeta = label("", 12, COLOR_SUB, false);
        tvStatusMeta.setPadding(0, dp(8), 0, dp(10));
        status.addView(tvStatusMeta);
        tvNotify = label("", 13, COLOR_TEXT, false);
        tvNotify.setPadding(0, dp(4), 0, dp(4));
        status.addView(tvNotify);
        tvBattery = label("", 13, COLOR_TEXT, false);
        tvBattery.setPadding(0, 0, 0, dp(8));
        status.addView(tvBattery);

        LinearLayout row1 = buttonRow();
        Button btnBattery = button("电池优化白名单", false);
        btnBattery.setOnClickListener(v -> openBatteryOptimizationSettings());
        row1.addView(btnBattery, weightLp(1, dp(6)));
        Button btnNotif = button("通知权限/设置", false);
        btnNotif.setOnClickListener(v -> openNotificationSettings());
        row1.addView(btnNotif, weightLp(1, 0));
        status.addView(row1);

        LinearLayout row2 = buttonRow();
        Button btnTile = button("请求添加控制中心磁贴", true);
        btnTile.setOnClickListener(v -> requestAddTile());
        row2.addView(btnTile, weightLp(1, dp(6)));
        Button btnTileHelp = button("磁贴/自启说明", false);
        btnTileHelp.setOnClickListener(v -> showTileAndOemGuide());
        row2.addView(btnTileHelp, weightLp(1, 0));
        status.addView(row2);

        // Connection config card
        LinearLayout cfg = card();
        cfg.addView(label("连接配置", 18, COLOR_TEXT, true));
        etUrl = addField(cfg, "服务器 WSS 地址", Prefs.getServerUrl(this), InputType.TYPE_TEXT_VARIATION_URI, false);
        etToken = addField(cfg, "访问令牌 Token", Prefs.getToken(this),
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, true);
        LinearLayout tokenRow = buttonRow();
        Button btnTokenVis = button(tokenVisible ? "隐藏 Token" : "显示 Token", false);
        btnTokenVis.setOnClickListener(v -> {
            tokenVisible = !tokenVisible;
            etToken.setInputType(tokenVisible ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            etToken.setSelection(etToken.getText().length());
            btnTokenVis.setText(tokenVisible ? "隐藏 Token" : "显示 Token");
        });
        tokenRow.addView(btnTokenVis, weightLp(1, 0));
        cfg.addView(tokenRow);

        etChannel = addField(cfg, "接收频道（字母/数字/._-，默认 default）", Prefs.getChannel(this),
            InputType.TYPE_TEXT_VARIATION_URI, false);
        etHeartbeat = addField(cfg, "心跳间隔（秒，60–900，默认 180；移动网络建议 180）",
            String.valueOf(Prefs.getHeartbeatSec(this)), InputType.TYPE_CLASS_NUMBER, false);
        etDeviceName = addField(cfg, "本机备注名称", Prefs.getDeviceName(this), InputType.TYPE_CLASS_TEXT, false);

        swAutoBoot = addSwitchRow(cfg, "开机/升级后自动恢复", "设备重启或 App 更新后，若之前已开启则自动拉起服务",
            Prefs.isAutoBoot(this), "auto_boot");
        swWakeLock = addSwitchRow(cfg, "锁屏深度保活（WakeLock）", "开启：锁屏深度睡眠时也能更快收到消息（推荐）；关闭更省电但深睡可能延迟",
            Prefs.isWakeLock(this), "wake_lock");
        swSound = addSwitchRow(cfg, "声音与振动提醒", "关闭后使用静默通知渠道，仍会弹出横幅/进入通知栏",
            Prefs.isSound(this), "sound");
        swLockContent = addSwitchRow(cfg, "锁屏界面显示消息内容", "关闭后锁屏仅显示“有一条新消息”，保护隐私",
            Prefs.isLockscreenContent(this), "lockscreen_content");
        swFullScreen = addSwitchRow(cfg, "锁屏全屏弹窗亮屏（可选）", "默认关闭。普通高优先级通知已会响铃振动；部分 ROM 需单独授予全屏意图权限",
            Prefs.isFullScreenWake(this), "full_screen_wake");
        if (Prefs.isFullScreenWake(this) && !NotificationHelper.canUseFullScreenIntent(this)) {
            cfg.addView(label("提示：当前系统尚未授予全屏意图权限，点“保存配置并应用”时会尝试跳转授权页。", 11, COLOR_ORANGE, false), matchLpTop(dp(6)));
        }

        tvSaveHint = label("修改以上配置后请点击保存；服务开关与通知偏好即时生效由系统自动管理。", 12, COLOR_SUB, false);
        tvSaveHint.setPadding(0, dp(4), 0, dp(8));
        cfg.addView(tvSaveHint);

        LinearLayout saveRow = buttonRow();
        Button btnSave = button("保存配置并应用", true);
        btnSave.setOnClickListener(v -> saveConfigFromUi());
        saveRow.addView(btnSave, weightLp(1, dp(6)));
        Button btnReconnect = button("立即重连", false);
        btnReconnect.setOnClickListener(v -> {
            if (!Prefs.isEnabled(this)) ServiceController.start(this);
            else ServiceController.reload(this);
            Toast.makeText(this, "正在重新连接服务器…", Toast.LENGTH_SHORT).show();
        });
        saveRow.addView(btnReconnect, weightLp(1, 0));
        cfg.addView(saveRow);

        LinearLayout testRow = buttonRow();
        Button btnLocalTest = button("本地通知测试", false);
        btnLocalTest.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
            }
            NotificationHelper.notifyLocalTest(this);
            refreshHistory();
            refreshStatus();
            Toast.makeText(this, "已生成本地测试通知并写入下方历史", Toast.LENGTH_SHORT).show();
        });
        testRow.addView(btnLocalTest, weightLp(1, dp(6)));
        Button btnCloudTest = button("云端端到端测试", false);
        btnCloudTest.setOnClickListener(v -> sendCloudTest());
        testRow.addView(btnCloudTest, weightLp(1, 0));
        cfg.addView(testRow);

        // OEM keep-alive card
        LinearLayout oem = card();
        oem.addView(label("国产 ROM 后台保活必看（荣耀 / 华为 / 小米 / OPPO / vivo）", 16, COLOR_TEXT, true));
        TextView tip = label("系统设置里的“一键清理/省电模式”可能绕过 START_STICKY。建议完成两步：\n"
            + "1. 点下方“电池优化白名单”，允许本 App 后台不被优化。\n"
            + "2. 在系统「应用启动管理」中将本 App 设为手动管理，勾选「自启动、后台活动」，并允许锁屏显示通知。", 13, COLOR_SUB, false);
        tip.setPadding(0, dp(8), 0, dp(10));
        oem.addView(tip);
        Button btnOem = button("尝试打开厂商「应用启动管理」", false);
        btnOem.setOnClickListener(v -> openOemAutoStartSettings());
        oem.addView(btnOem, matchLp());

        // History card
        LinearLayout hist = card();
        LinearLayout histHead = new LinearLayout(this);
        histHead.setOrientation(LinearLayout.HORIZONTAL);
        histHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView hTitle = label("最近收到的消息", 18, COLOR_TEXT, true);
        histHead.addView(hTitle, weightLp(1, 0));
        Button btnClear = button("清空", false);
        btnClear.setOnClickListener(v -> new AlertDialog.Builder(this)
            .setTitle("清空本地消息记录？")
            .setMessage("只清除本机保存的历史和重连游标（不影响服务器）。清空后下次连接会重新补收最近未过期的消息。")
            .setPositiveButton("清空", (d, w) -> {
                HistoryStore.clear(this);
                Prefs.resetCursor(this);
                refreshHistory();
            })
            .setNegativeButton("取消", null).show());
        histHead.addView(btnClear);
        hist.addView(histHead);

        Button btnCopyAll = button("复制当前显示的记录", false);
        btnCopyAll.setOnClickListener(v -> copyVisibleHistory());
        hist.addView(btnCopyAll, matchLpTop(dp(6)));

        historyContainer = new LinearLayout(this);
        historyContainer.setOrientation(LinearLayout.VERTICAL);
        historyContainer.setPadding(0, dp(8), 0, 0);
        hist.addView(historyContainer);
    }

    private void saveConfigFromUi() {
        String url = etUrl.getText().toString().trim();
        String token = etToken.getText().toString().trim();
        String channel = etChannel.getText().toString().trim();
        int hb = 180;
        try { hb = Integer.parseInt(etHeartbeat.getText().toString().trim()); } catch (Exception ignored) {}
        if (!url.startsWith("wss://") && !url.startsWith("ws://")) {
            toast("服务器地址需以 wss:// 开头（公网推荐加密 wss）");
            return;
        }
        try {
            URI u = URI.create(url);
            if (u.getHost() == null) throw new Exception("missing host");
        } catch (Exception e) {
            toast("服务器地址格式不正确");
            return;
        }
        if (token.isEmpty()) {
            toast("请填写访问令牌 Token");
            return;
        }
        if (hb < 60 || hb > 900) {
            toast("心跳间隔建议在 60–900 秒之间");
            return;
        }
        if (!channel.matches("[a-zA-Z0-9_.-]{1,64}")) {
            toast("频道名只能包含字母、数字、点、下划线、短横线，最长 64 位");
            return;
        }
        Prefs.saveConfig(this, url, token, channel, hb, etDeviceName.getText().toString(),
            swAutoBoot.isChecked(), swWakeLock.isChecked(), swSound.isChecked(),
            swLockContent.isChecked(), swFullScreen.isChecked());
        if (swFullScreen.isChecked() && Build.VERSION.SDK_INT >= 31
                && !NotificationHelper.canUseFullScreenIntent(this)) {
            try {
                Intent i = new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT",
                    Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) {}
        }
        tvSaveHint.setText("配置已保存 · " + timeNow());
        tvSaveHint.setTextColor(COLOR_GREEN);
        toast("配置已保存");
        if (Prefs.isEnabled(this)) {
            ServiceController.reload(this);
        }
        refreshStatus();
    }

    private void sendCloudTest() {
        // Persist current fields first so testing matches what user sees on screen.
        saveConfigFromUi();
        if (!Prefs.isEnabled(this)) ServiceController.start(this);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
        toast("已提交测试任务，正在通过服务器推送回本机…");
        ioExecutor.execute(new Runnable() {
            @Override public void run() {
                try {
                    Thread.sleep(1800L); // Give the just-started foreground service time to connect.
                    String endpoint = Prefs.httpEndpointFromWs(Prefs.getServerUrl(MainActivity.this), "api/send");
                    String marker = "端到端测试成功 · " + timeNow() + " · #" + (System.currentTimeMillis() % 10000);
                    JSONObject body = new JSONObject();
                    body.put("title", "推送助手 · 测试消息");
                    body.put("body", marker);
                    body.put("channel", Prefs.getChannel(MainActivity.this));
                    body.put("priority", "high");

                    HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
                    try {
                        conn.setRequestMethod("POST");
                        conn.setConnectTimeout(10000);
                        conn.setReadTimeout(15000);
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Authorization", "Bearer " + Prefs.getToken(MainActivity.this));
                        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                        OutputStream os = conn.getOutputStream();
                        os.write(data);
                        os.close();
                        int code = conn.getResponseCode();
                        String resp = readSmall(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                        mainHandler.post(new Runnable() {
                            @Override public void run() {
                                if (code == 200 && resp.contains("\"ok\":true")) {
                                    toast("服务器已接收并投递，等待通知到达…");
                                } else {
                                    toast("云端发送失败 HTTP " + code + "：" + resp);
                                }
                            }
                        });
                    } finally {
                        conn.disconnect();
                    }
                } catch (Throwable e) {
                    mainHandler.post(new Runnable() {
                        @Override public void run() { toast("云端测试异常：" + e.getMessage()); }
                    });
                }
            }
        });
    }

    private static String readSmall(InputStream in) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[1024];
            int n, total = 0;
            while ((n = in.read(tmp)) > 0 && total < 8192) {
                buf.write(tmp, 0, n);
                total += n;
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return e.getMessage() == null ? "" : e.getMessage();
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private void refreshStatus() {
        if (tvStatusBadge == null) return;
        boolean enabled = Prefs.isEnabled(this);
        suppressSwitch = true;
        swEnabled.setChecked(enabled);
        suppressSwitch = false;
        swEnabled.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressSwitch) return;
            if (isChecked) {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
                }
                if (!ServiceController.start(this)) {
                    toast("系统阻止了后台服务启动，请从桌面图标打开后重试");
                }
            } else {
                ServiceController.stop(this);
            }
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() { refreshStatus(); }
            }, 300L);
        });

        String state = RuntimeState.state;
        String badge, detail;
        int color;
        if (!enabled || state.equals("STOPPED")) {
            badge = "● 已关闭";
            color = COLOR_SUB;
            detail = "可直接下拉控制中心点击「推送助手」磁贴开启，无需打开本界面。";
        } else if (state.equals("CONNECTED")) {
            badge = "● 运行中 · 已连接";
            color = COLOR_GREEN;
            detail = RuntimeState.detail;
        } else {
            badge = "● 运行中 · 连接中/待恢复";
            color = COLOR_ORANGE;
            detail = RuntimeState.detail;
        }
        tvStatusBadge.setText(badge);
        tvStatusBadge.setTextColor(color);
        tvStatusDetail.setText(detail + (RuntimeState.lastError.isEmpty() ? "" : "\n提示：" + RuntimeState.lastError));

        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA);
        String connTime = RuntimeState.lastConnectedAt > 0 ? fmt.format(new Date(RuntimeState.lastConnectedAt)) : "尚未连接";
        String msgTime = RuntimeState.lastMessageAt > 0 ? fmt.format(new Date(RuntimeState.lastMessageAt)) : "暂无";
        tvStatusMeta.setText("频道 " + Prefs.getChannel(this) + "  ·  累计收到 " + Prefs.getReceivedCount(this)
            + " 条  ·  续传游标 " + Prefs.getLastSeq(this) + "\n最近连上：" + connTime + "  ·  最近收消息：" + msgTime);

        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            boolean nOk = nm != null && nm.areNotificationsEnabled();
            tvNotify.setText(nOk ? "✓ 通知权限已开启" : "⚠ 通知权限未开启：能收到并保存消息，但不会弹出提醒（点此上方按钮开启）");
            tvNotify.setTextColor(nOk ? COLOR_GREEN : COLOR_ORANGE);
        } catch (Throwable t) {
            tvNotify.setText("");
        }

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            tvBattery.setText(ignoring ? "✓ 已加入电池优化白名单（锁屏保活有利）"
                : "⚠ 未加入电池优化白名单（荣耀/小米等机型锁屏后强烈建议开启）");
            tvBattery.setTextColor(ignoring ? COLOR_GREEN : COLOR_ORANGE);
        } catch (Throwable t) {
            tvBattery.setText("");
        }
    }

    private void refreshHistory() {
        if (historyContainer == null) return;
        historyContainer.removeAllViews();
        List<HistoryStore.Entry> items = HistoryStore.recent(this, 30);
        if (items.isEmpty()) {
            historyContainer.addView(label("还没有收到消息。点「本地通知测试」可验证通知链路，点「云端端到端测试」可验证服务器到手机锁屏推送。",
                13, COLOR_SUB, false));
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        for (HistoryStore.Entry e : items) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable bg = roundBg(0xFFF6F8FC, 12, 0xFFE8ECF4);
            item.setBackground(bg);
            item.setPadding(dp(12), dp(10), dp(12), dp(10));
            TextView title = label((e.title == null || e.title.isEmpty() ? "消息提醒" : e.title), 15, COLOR_TEXT, true);
            item.addView(title);
            TextView body = label(e.body == null ? "" : e.body, 14, COLOR_TEXT, false);
            body.setPadding(0, dp(4), 0, dp(4));
            item.addView(body);
            String meta = (e.ts > 0 ? fmt.format(new Date(e.ts)) : "") + "  ·  频道 " + e.channel
                + (e.seq > 0 ? "  ·  seq #" + e.seq : "  ·  本机测试");
            item.addView(label(meta, 11, COLOR_SUB, false));
            final String copyText = e.title + "\n" + e.body;
            item.setOnLongClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("message", copyText));
                toast("已复制这条消息");
                return true;
            });
            LinearLayout.LayoutParams lp = matchLpTop(dp(8));
            historyContainer.addView(item, lp);
        }
        historyContainer.addView(label("显示最近 30 条；本机最多保留 200 条。长按任意消息可复制。", 11, COLOR_SUB, false),
            matchLpTop(dp(8)));
    }

    private void copyVisibleHistory() {
        List<HistoryStore.Entry> items = HistoryStore.recent(this, 30);
        StringBuilder sb = new StringBuilder();
        for (HistoryStore.Entry e : items) {
            sb.append(e.title).append('\n').append(e.body).append("\n\n");
        }
        if (sb.length() == 0) { toast("暂无消息可复制"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("push_history", sb.toString()));
        toast("已复制");
    }

    private void openBatteryOptimizationSettings() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean already = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        if (already) {
            toast("已在电池优化白名单中");
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ex) {
                toast("请手动前往系统电池设置允许本 App 后台运行");
            }
        }
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() { refreshStatus(); }
        }, 1500L);
    }

    private void openNotificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        }
    }

    private void requestAddTile() {
        if (Build.VERSION.SDK_INT < 33) {
            showTileManualDialog();
            return;
        }
        try {
            StatusBarManager sbm = (StatusBarManager) getSystemService(StatusBarManager.class);
            if (sbm == null) { showTileManualDialog(); return; }
            Consumer<Integer> cb = new Consumer<Integer>() {
                @Override public void accept(Integer result) {
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "磁贴添加请求结果：" + result + "（若未弹出确认，请在控制中心编辑页手动添加）",
                                Toast.LENGTH_LONG).show();
                        }
                    });
                }
            };
            sbm.requestAddTileService(new ComponentName(this, PushTileService.class), "推送助手",
                Icon.createWithResource(this, R.drawable.ic_tile_bell),
                new Executor() { @Override public void execute(Runnable command) { mainHandler.post(command); } }, cb);
            toast("请在弹出的系统提示中确认添加「推送助手」磁贴");
        } catch (Throwable t) {
            showTileManualDialog();
        }
    }

    private void showTileManualDialog() {
        new AlertDialog.Builder(this)
            .setTitle("手动添加控制中心磁贴")
            .setMessage("1. 从屏幕顶部下拉打开控制中心，再下拉一次展开全部开关。\n"
                + "2. 点击右上角「编辑/铅笔」图标。\n"
                + "3. 在可用开关中找到「推送助手」（铃铛图标），拖到常用区域并保存。\n\n"
                + "以后像 Clash Meta 一样：点一下磁贴变蓝=开启推送；再点一下变灰=停止。直接后台运行，不会打开界面，也不会出现在上滑最近任务列表中。\n"
                + "长按磁贴可打开本设置页。")
            .setPositiveButton("知道了", null).show();
    }

    private void showTileAndOemGuide() {
        new AlertDialog.Builder(this)
            .setTitle("磁贴使用与荣耀/国产 ROM 设置")
            .setMessage("【磁贴与最近任务】\n"
                + "• 点击磁贴只启动后台前台服务，不启动 Activity；同时主界面设置了 excludeFromRecents，因此上滑最近任务不会出现本 App。\n"
                + "• 这是正常现象，不代表 App 没在运行。下拉通知栏可看到低调的「推送助手」常驻状态（锁屏时自动隐藏）。\n\n"
                + "【荣耀 MagicOS（与你截图一致的机型）】\n"
                + "1. 设置 → 应用 → 应用启动管理 → 找到「推送助手」→ 关闭自动管理 → 手动开启「自启动、关联启动、后台活动」。\n"
                + "2. 设置 → 电池 → 应用耗电排行/应用耗电管理 → 推送助手 → 允许后台运行（不要允许一键清理后结束它）。\n"
                + "3. 设置 → 通知和状态栏 → 锁屏通知 → 选择显示通知内容；再确认「推送助手」的通知权限允许锁屏显示与横幅。\n\n"
                + "【锁屏延迟排查】\n"
                + "若仅在长时间锁屏后延迟，优先检查电池优化白名单、厂商应用启动管理和是否开启了超级省电模式。")
            .setPositiveButton("知道了", null)
            .setNeutralButton("去应用启动管理", (d, w) -> openOemAutoStartSettings()).show();
    }

    private void openOemAutoStartSettings() {
        String[][] candidates = {
            {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProcessFilterActivity"},
            {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
            {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"}
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                toast("请在列表中找到「推送助手」并允许自启动/后台活动");
                return;
            } catch (Throwable ignored) {}
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
            toast("未找到厂商专用入口，请在「应用启动管理」或系统电池设置中手动允许后台运行");
        } catch (Exception ignored) {}
    }

    // ---- UI helpers ----
    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(roundBg(Color.WHITE, 18, 0xFFE9EDF5));
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(14));
        uiRoot.addView(c, lp);
        return c;
    }

    private EditText addField(LinearLayout parent, String labelText, String value, int inputType, boolean password) {
        TextView l = label(labelText, 13, COLOR_SUB, false);
        l.setPadding(0, dp(10), 0, dp(4));
        parent.addView(l);
        EditText e = new EditText(this);
        e.setText(value == null ? "" : value);
        e.setTextSize(14);
        e.setTextColor(COLOR_TEXT);
        e.setSingleLine(true);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setInputType(inputType);
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(roundBg(0xFFF6F8FC, 10, 0xFFDDE3EE));
        parent.addView(e, matchLpTop(dp(2)));
        return e;
    }

    private Switch addSwitchRow(LinearLayout parent, String title, String subtitle, boolean checked, String key) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(label(title, 14, COLOR_TEXT, true));
        texts.addView(label(subtitle, 11, COLOR_SUB, false));
        row.addView(texts, weightLp(1, dp(8)));
        Switch s = new Switch(this);
        s.setChecked(checked);
        s.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Prefs.sp(this).edit().putBoolean(key, isChecked).apply();
            if ("sound".equals(key)) NotificationHelper.createChannels(this);
            tvSaveHint.setText("偏好已保存；连接类开关会在下次重连/保存配置后完全生效。");
        });
        row.addView(s);
        parent.addView(row, matchLpTop(dp(4)));
        return s;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setLineSpacing(0f, 1.2f);
        return t;
    }

    private Button button(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable content = roundBg(primary ? COLOR_ACCENT : 0xFFF0F4FF, 11, 0);
        b.setTextColor(primary ? Color.WHITE : COLOR_ACCENT);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x553366CC : 0x221F65F5), content, null));
        b.setStateListAnimator(null);
        return b;
    }

    private LinearLayout buttonRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private LinearLayout.LayoutParams weightLp(float weight, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), weight);
        lp.setMargins(0, dp(6), rightMargin, 0);
        return lp;
    }

    private LinearLayout.LayoutParams matchLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        lp.setMargins(0, dp(8), 0, 0);
        return lp;
    }

    private LinearLayout.LayoutParams matchLpTop(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, topMargin, 0, 0);
        return lp;
    }

    private GradientDrawable roundBg(int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(1), strokeColor);
        return g;
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    private String timeNow() {
        return new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
    }

    private void toast(String s) {
        Toast.makeText(this, s == null ? "" : s, Toast.LENGTH_SHORT).show();
    }

}

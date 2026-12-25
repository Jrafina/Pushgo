package com.jrafina.pushassistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import com.jrafina.pushassistant.net.AiClient;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** All former home-page settings live here with generous spacing and non-clipped rows. */
@SuppressLint({"SetTextI18n", "BatteryLife"})
public class SettingsActivity extends Activity {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;
    private boolean receiverRegistered = false;
    private boolean suppressSwitch = false;

    private Switch swEnabled, swAutoBoot, swWakeLock, swSound, swLockContent, swFullScreen;
    private EditText etUrl, etToken, etChannel, etHeartbeat, etDeviceName;
    private boolean tokenVisible = false;
    private TextView tvServiceSummary, tvStatusMeta, tvBattery, tvNotify, tvSavedHint;
    private EditText etAiBaseUrl, etAiApiKey;
    private Button btnQueryModels;
    private TextView tvAiModelSelected;
    private LinearLayout aiModelsContainer;
    private boolean aiKeyVisible = false;
    private boolean showAllAiModels = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshRuntimeViews();
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        NotificationHelper.createChannels(this);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "settings-http");
            t.setDaemon(true);
            return t;
        });
        buildUi();
        refreshRuntimeViews();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
        refreshRuntimeViews();
        renderAiModelsList();
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(StateBus.ACTION_STATE);
            Compat.registerInternalReceiver(this, stateReceiver, f);
            receiverRegistered = true;
        }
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

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 32));
        sv.addView(root);
        setContentView(sv);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, 0, 0, Ui.dp(this, 12));
        ImageButtonCompatBack(bar);
        TextView title = Ui.text(this, "设置", 23, Ui.TEXT, true);
        title.setPadding(Ui.dp(this, 4), 0, 0, 0);
        bar.addView(title, Ui.wrapWeight(this, 1f, 0));
        root.addView(bar);

        // Master service card
        LinearLayout master = addCard(root, null);
        LinearLayout masterRow = new LinearLayout(this);
        masterRow.setOrientation(LinearLayout.HORIZONTAL);
        masterRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout mt = new LinearLayout(this);
        mt.setOrientation(LinearLayout.VERTICAL);
        mt.addView(Ui.text(this, "消息推送服务", 17, Ui.TEXT, true));
        TextView ms = Ui.text(this, "与控制中心「Pushgo」磁贴同步", 12, Ui.SUB, false);
        ms.setPadding(0, Ui.dp(this, 5), 0, 0);
        mt.addView(ms);
        masterRow.addView(mt, Ui.wrapWeight(this, 1f, 14));
        swEnabled = new Switch(this);
        swEnabled.setOnCheckedChangeListener((b, checked) -> {
            if (suppressSwitch) return;
            if (checked) {
                requestNotifyPermission();
                ServiceController.start(this);
            } else {
                ServiceController.stop(this);
            }
            mainHandler.postDelayed(this::refreshRuntimeViews, 250L);
        });
        masterRow.addView(swEnabled);
        master.addView(masterRow);
        tvServiceSummary = Ui.text(this, "", 14, Ui.TEXT, true);
        tvServiceSummary.setPadding(0, Ui.dp(this, 14), 0, 0);
        master.addView(tvServiceSummary);
        tvStatusMeta = Ui.text(this, "", 12, Ui.SUB, false);
        tvStatusMeta.setLineSpacing(0f, 1.35f);
        tvStatusMeta.setPadding(0, Ui.dp(this, 6), 0, 0);
        master.addView(tvStatusMeta);
        tvSavedHint = Ui.text(this, "偏好开关即时保存；服务器地址、Token、心跳等参数修改后请点击下方保存。", 12, Ui.SUB, false);
        tvSavedHint.setPadding(0, Ui.dp(this, 12), 0, 0);
        master.addView(tvSavedHint);

        // Behavior preferences
        LinearLayout prefsCard = addCard(root, "运行与提醒偏好");
        swAutoBoot = switchItem(prefsCard, false, "开机/升级后自动恢复", "设备重启或 App 更新后，若推送服务原本已开启则自动恢复连接", Prefs.isAutoBoot(this), "auto_boot");
        swWakeLock = switchItem(prefsCard, true, "锁屏深度保活（WakeLock）", "开启后锁屏深度睡眠时也能更快收到消息（推荐）。关闭更省电，但深度休眠可能延迟", Prefs.isWakeLock(this), "wake_lock");
        swSound = switchItem(prefsCard, true, "声音与振动提醒", "关闭后使用静默通知渠道：仍会显示消息和横幅，但不响铃、不振动", Prefs.isSound(this), "sound");
        swLockContent = switchItem(prefsCard, true, "锁屏界面显示消息内容", "关闭后锁屏仅提示收到新消息，不展示具体正文，保护隐私", Prefs.isLockscreenContent(this), "lockscreen_content");
        swFullScreen = switchItem(prefsCard, true, "锁屏全屏弹窗亮屏（可选）", "默认关闭。普通高优先级通知已会响铃振动；部分机型需单独授予全屏意图权限", Prefs.isFullScreenWake(this), "full_screen_wake");

        buildAiCard(root);

        // Server config
        LinearLayout cfg = addCard(root, "服务器与连接配置");
        etUrl = field(cfg, "服务器 WSS 地址", Prefs.getServerUrl(this), InputType.TYPE_TEXT_VARIATION_URI);
        addTokenField(cfg);
        etChannel = field(cfg, "接收频道（字母/数字/._-，默认 default）", Prefs.getChannel(this), InputType.TYPE_TEXT_VARIATION_URI);
        etHeartbeat = field(cfg, "心跳间隔（秒，60–900；移动网络建议 180）", String.valueOf(Prefs.getHeartbeatSec(this)), InputType.TYPE_CLASS_NUMBER);
        etDeviceName = field(cfg, "本机备注名称", Prefs.getDeviceName(this), InputType.TYPE_CLASS_TEXT);

        LinearLayout saveRow = new LinearLayout(this);
        saveRow.setOrientation(LinearLayout.HORIZONTAL);
        saveRow.setGravity(Gravity.CENTER_VERTICAL);
        saveRow.setPadding(0, Ui.dp(this, 12), 0, 0);
        Button btnSave = Ui.button(this, "保存配置并应用", true);
        btnSave.setOnClickListener(v -> saveConfigFromUi(true));
        saveRow.addView(btnSave, Ui.btnWeight(this, 8));
        Button btnReconnect = Ui.button(this, "立即重连", false);
        btnReconnect.setOnClickListener(v -> {
            if (saveConfigFromUi(false)) {
                if (!Prefs.isEnabled(this)) ServiceController.start(this);
                else ServiceController.reload(this);
                Ui.toast(this, "正在重新连接服务器…");
            }
        });
        saveRow.addView(btnReconnect, Ui.btnWeight(this, 0));
        cfg.addView(saveRow);

        // System settings / keep-alive
        LinearLayout sys = addCard(root, "后台保活与系统权限");
        tvBattery = Ui.text(this, "", 13, Ui.TEXT, false);
        sys.addView(tvBattery);
        tvNotify = Ui.text(this, "", 13, Ui.TEXT, false);
        tvNotify.setPadding(0, Ui.dp(this, 8), 0, 0);
        sys.addView(tvNotify);
        LinearLayout r1 = rowTop(12);
        Button bBatt = Ui.button(this, "电池优化白名单", false);
        bBatt.setOnClickListener(v -> openBatteryOptimizationSettings());
        r1.addView(bBatt, Ui.btnWeight(this, 8));
        Button bNotif = Ui.button(this, "通知权限与设置", false);
        bNotif.setOnClickListener(v -> openNotificationSettings());
        r1.addView(bNotif, Ui.btnWeight(this, 0));
        sys.addView(r1);

        LinearLayout r2 = rowTop(10);
        Button bOem = Ui.button(this, "厂商应用启动管理", false);
        bOem.setOnClickListener(v -> openOemAutoStartSettings());
        r2.addView(bOem, Ui.btnWeight(this, 8));
        Button bTile = Ui.button(this, "控制中心磁贴说明", false);
        bTile.setOnClickListener(v -> showTileDialog());
        r2.addView(bTile, Ui.btnWeight(this, 0));
        sys.addView(r2);

        TextView oemTip = Ui.text(this, "荣耀/华为/小米等机型提示：在系统「应用启动管理」中将Pushgo改为手动管理并允许自启动、后台活动；系统清理软件执行「强行停止」后，需要重新点磁贴或打开 App 恢复。", 12, Ui.SUB, false);
        oemTip.setLineSpacing(0f, 1.35f);
        oemTip.setPadding(0, Ui.dp(this, 14), 0, 0);
        sys.addView(oemTip);

        // Test tools & local history maintenance
        LinearLayout tests = addCard(root, "测试与本地数据");
        LinearLayout tr1 = new LinearLayout(this);
        tr1.setOrientation(LinearLayout.HORIZONTAL);
        Button localBtn = Ui.button(this, "本地通知测试", false);
        localBtn.setOnClickListener(v -> {
            requestNotifyPermission();
            NotificationHelper.notifyLocalTest(this);
            Ui.toast(this, "已生成测试通知并写入首页消息列表");
        });
        tr1.addView(localBtn, Ui.btnWeight(this, 8));
        Button cloudBtn = Ui.button(this, "云端端到端测试", false);
        cloudBtn.setOnClickListener(v -> runCloudTest(cloudBtn));
        tr1.addView(cloudBtn, Ui.btnWeight(this, 0));
        tests.addView(tr1);

        Button clearBtn = Ui.outlineButton(this, "清空本机消息历史（不影响服务器定时任务）", Ui.RED);
        clearBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
            .setTitle("清空本机消息记录？")
            .setMessage("只删除这台手机上已展示的消息历史，保留续传游标，不会把旧消息重新拉下来通知。")
            .setPositiveButton("清空", (d, w) -> {
                HistoryStore.clear(this);
                Ui.toast(this, "本机历史已清空");
            })
            .setNegativeButton("取消", null).show());
        tests.addView(clearBtn, wrapButtonTop(12));
    }

    private void ImageButtonCompatBack(LinearLayout bar) {
        bar.addView(Ui.iconButton(this, R.drawable.ic_back_arrow, "返回", v -> finish()));
    }

    private LinearLayout addCard(LinearLayout root, String heading) {
        LinearLayout c = Ui.card(this);
        if (heading != null) {
            TextView h = Ui.text(this, heading, 17, Ui.TEXT, true);
            h.setPadding(0, 0, 0, Ui.dp(this, 8));
            c.addView(h);
        }
        root.addView(c, Ui.cardLp(this));
        return c;
    }

    private LinearLayout rowTop(int topMarginDp) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Ui.dp(this, topMarginDp), 0, 0);
        return r;
    }

    private LinearLayout.LayoutParams wrapButtonTop(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, topMarginDp), 0, 0);
        return lp;
    }

    private Switch switchItem(LinearLayout parent, boolean dividerBefore, String title, String subtitle,
                              boolean checked, String prefsKey) {
        if (dividerBefore) parent.addView(Ui.divider(this));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 15), 0, Ui.dp(this, 15));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(Ui.text(this, title, 15, Ui.TEXT, true));
        TextView sub = Ui.text(this, subtitle, 12, Ui.SUB, false);
        sub.setPadding(0, Ui.dp(this, 5), 0, 0);
        sub.setLineSpacing(0f, 1.3f);
        col.addView(sub);
        // Critical: WRAP_CONTENT height on text column so two-line subtitles never get clipped.
        row.addView(col, Ui.wrapWeight(this, 1f, 14));
        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            Prefs.sp(this).edit().putBoolean(prefsKey, isChecked).apply();
            if ("sound".equals(prefsKey)) NotificationHelper.createChannels(this);
            if ("wake_lock".equals(prefsKey)) ServiceController.applyPreferences(this);
            if ("full_screen_wake".equals(prefsKey) && isChecked && Build.VERSION.SDK_INT >= 31
                    && !NotificationHelper.canUseFullScreenIntent(this)) {
                openFullScreenPermission();
            }
            tvSavedHint.setText("偏好已保存 · " + new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date()));
            tvSavedHint.setTextColor(Ui.GREEN);
        });
        row.addView(sw);
        parent.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return sw;
    }

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        TextView l = Ui.text(this, label, 13, Ui.SUB, false);
        l.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        parent.addView(l);
        EditText e = new EditText(this);
        e.setText(value == null ? "" : value);
        e.setTextSize(14);
        e.setTextColor(Ui.TEXT);
        e.setSingleLine(true);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setInputType(inputType);
        e.setMinHeight(Ui.dp(this, 48));
        e.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        e.setBackground(Ui.round(this, 0xFFF7F8FC, 10, 0xFFDDE4EF));
        parent.addView(e, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private void addTokenField(LinearLayout parent) {
        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setGravity(Gravity.CENTER_VERTICAL);
        labelRow.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        labelRow.addView(Ui.text(this, "访问令牌 Token", 13, Ui.SUB, false), Ui.wrapWeight(this, 1f, 8));
        TextView toggle = Ui.text(this, "显示", 13, Ui.ACCENT, true);
        toggle.setGravity(Gravity.CENTER);
        toggle.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        toggle.setOnClickListener(v -> {
            tokenVisible = !tokenVisible;
            etToken.setInputType(tokenVisible ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            etToken.setSelection(etToken.getText().length());
            toggle.setText(tokenVisible ? "隐藏" : "显示");
        });
        labelRow.addView(toggle);
        parent.addView(labelRow);

        etToken = new EditText(this);
        etToken.setText(Prefs.getToken(this));
        etToken.setTextSize(14);
        etToken.setTextColor(Ui.TEXT);
        etToken.setSingleLine(true);
        etToken.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etToken.setMinHeight(Ui.dp(this, 48));
        etToken.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        etToken.setBackground(Ui.round(this, 0xFFF7F8FC, 10, 0xFFDDE4EF));
        parent.addView(etToken, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void buildAiCard(LinearLayout root) {
        LinearLayout card = addCard(root, "AI 一句话解析设置");
        TextView help = Ui.text(this, "在首页点 + 后输入一句话（如“一分钟之后提醒我喝水”），回车后由 AI 解析时间与内容并交给服务器定时。API Key 只保存在本机，直接发给你填写的 AI 服务，不会发给推送服务器。", 12, Ui.SUB, false);
        help.setLineSpacing(0f, 1.35f);
        help.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 6));
        card.addView(help);

        etAiBaseUrl = field(card, "AI Base URL（兼容 OpenAI 接口，例如 https://api.deepseek.com 或 https://api.openai.com/v1）",
            Prefs.getAiBaseUrl(this), InputType.TYPE_TEXT_VARIATION_URI);
        etAiBaseUrl.setHint("https://api.deepseek.com 或 https://api.openai.com/v1");

        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setGravity(Gravity.CENTER_VERTICAL);
        labelRow.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 6));
        labelRow.addView(Ui.text(this, "API Key（密钥）", 13, Ui.SUB, false), Ui.wrapWeight(this, 1f, 8));
        TextView toggle = Ui.text(this, "显示", 13, Ui.ACCENT, true);
        toggle.setGravity(Gravity.CENTER);
        toggle.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
        toggle.setOnClickListener(v -> {
            aiKeyVisible = !aiKeyVisible;
            etAiApiKey.setInputType(aiKeyVisible ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            etAiApiKey.setSelection(etAiApiKey.getText().length());
            toggle.setText(aiKeyVisible ? "隐藏" : "显示");
        });
        labelRow.addView(toggle);
        card.addView(labelRow);

        etAiApiKey = new EditText(this);
        etAiApiKey.setHint("sk-...");
        etAiApiKey.setText(Prefs.getAiApiKey(this));
        etAiApiKey.setTextSize(14);
        etAiApiKey.setTextColor(Ui.TEXT);
        etAiApiKey.setSingleLine(true);
        etAiApiKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etAiApiKey.setMinHeight(Ui.dp(this, 48));
        etAiApiKey.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
        etAiApiKey.setBackground(Ui.round(this, 0xFFF7F8FC, 10, 0xFFDDE4EF));
        card.addView(etAiApiKey, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        btnQueryModels = Ui.button(this, "查询模型", true);
        btnQueryModels.setOnClickListener(v -> queryAiModels());
        card.addView(btnQueryModels, wrapButtonTop(14));

        TextView hint = Ui.text(this, "点击查询后，模型会自动显示在下方供你选择（默认选中第一个，可点击其他模型切换）。", 12, Ui.SUB, false);
        hint.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(hint);

        tvAiModelSelected = Ui.text(this, "", 13, Ui.ACCENT, true);
        tvAiModelSelected.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        card.addView(tvAiModelSelected);

        aiModelsContainer = new LinearLayout(this);
        aiModelsContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(aiModelsContainer, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        renderAiModelsList();
    }

    private void renderAiModelsList() {
        if (aiModelsContainer == null || tvAiModelSelected == null) return;
        List<String> models = Prefs.getAiModelsList(this);
        String current = Prefs.getAiModel(this);
        if (current.isEmpty()) {
            tvAiModelSelected.setText("当前模型：尚未选择");
            tvAiModelSelected.setTextColor(Ui.ORANGE);
        } else {
            tvAiModelSelected.setText("当前模型：" + current);
            tvAiModelSelected.setTextColor(Ui.ACCENT);
        }
        aiModelsContainer.removeAllViews();
        if (models.isEmpty()) {
            TextView empty = Ui.text(this, "暂无模型列表：填写 Base URL 和 API Key 后点击「查询模型」。", 12, Ui.SUB, false);
            empty.setPadding(0, Ui.dp(this, 8), 0, 0);
            aiModelsContainer.addView(empty);
            return;
        }
        int limit = showAllAiModels ? models.size() : Math.min(models.size(), 30);
        for (int i = 0; i < limit; i++) {
            final String model = models.get(i);
            boolean selected = model.equals(current);
            TextView row = Ui.text(this, (selected ? "●  " : "○  ") + model, 13, selected ? Ui.ACCENT : Ui.TEXT, selected);
            row.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
            row.setBackground(Ui.round(this, selected ? Ui.SOFT_BLUE : 0xFFF7F8FC, 9, selected ? 0xFFC9D9FA : 0xFFE7ECF4));
            row.setOnClickListener(v -> {
                Prefs.saveAiConnection(this, etAiBaseUrl.getText().toString(), etAiApiKey.getText().toString());
                Prefs.setAiModel(this, model);
                renderAiModelsList();
                Ui.toast(this, "已选择模型：" + model);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, Ui.dp(this, 6), 0, 0);
            aiModelsContainer.addView(row, lp);
        }
        if (models.size() > 30) {
            TextView more = Ui.text(this, showAllAiModels ? "收起模型列表" : ("展开全部 " + models.size() + " 个模型"), 13, Ui.ACCENT, true);
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
            more.setOnClickListener(v -> {
                showAllAiModels = !showAllAiModels;
                renderAiModelsList();
            });
            aiModelsContainer.addView(more);
        }
    }

    private void queryAiModels() {
        final String base = etAiBaseUrl.getText().toString().trim();
        final String key = etAiApiKey.getText().toString().trim();
        if (!AiClient.isUsableHttpBase(base)) {
            Ui.toast(this, "请填写 https:// 开头的 AI Base URL");
            return;
        }
        if (key.isEmpty()) { Ui.toast(this, "请填写 API Key"); return; }
        Prefs.saveAiConnection(this, base, key);
        btnQueryModels.setEnabled(false);
        btnQueryModels.setText("正在查询模型…");
        ioExecutor.execute(() -> {
            try {
                final List<String> models = AiClient.listModels(base, key);
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Prefs.setAiModelsList(this, models);
                    String current = Prefs.getAiModel(this);
                    if (!models.contains(current)) {
                        current = models.get(0);
                        Prefs.setAiModel(this, current);
                    }
                    showAllAiModels = false;
                    btnQueryModels.setEnabled(true);
                    btnQueryModels.setText("查询模型");
                    renderAiModelsList();
                    Ui.toast(this, "查询成功：共 " + models.size() + " 个模型，已显示在下方供选择");
                });
            } catch (final Throwable e) {
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    btnQueryModels.setEnabled(true);
                    btnQueryModels.setText("查询模型");
                    new AlertDialog.Builder(this)
                        .setTitle("查询模型失败")
                        .setMessage((e.getMessage() == null ? String.valueOf(e) : e.getMessage())
                            + "\n\n提示：Base URL 通常填 OpenAI 兼容根地址（如 https://api.deepseek.com 或 https://api.openai.com/v1），程序会自动查找 /models 与 /v1/models。")
                        .setPositiveButton("知道了", null).show();
                });
            }
        });
    }

    private boolean saveConfigFromUi(boolean showToast) {
        String url = etUrl.getText().toString().trim();
        String token = etToken.getText().toString().trim();
        String channel = etChannel.getText().toString().trim();
        int hb;
        try { hb = Integer.parseInt(etHeartbeat.getText().toString().trim()); } catch (Exception e) { hb = -1; }
        try {
            URI u = URI.create(url);
            if ((!url.startsWith("wss://") && !url.startsWith("ws://")) || u.getHost() == null) {
                throw new Exception("bad scheme");
            }
        } catch (Exception e) {
            Ui.toast(this, "服务器地址格式不正确（需 wss:// 或 ws:// 开头）");
            return false;
        }
        if (token.isEmpty()) { Ui.toast(this, "请填写访问令牌 Token"); return false; }
        if (hb < 60 || hb > 900) { Ui.toast(this, "心跳间隔应在 60–900 秒之间"); return false; }
        if (!channel.matches("[a-zA-Z0-9_.-]{1,64}")) { Ui.toast(this, "频道名格式不正确"); return false; }

        Prefs.saveAiConnection(this, etAiBaseUrl.getText().toString(), etAiApiKey.getText().toString());
        Prefs.saveConfig(this, url, token, channel, hb, etDeviceName.getText().toString(),
            swAutoBoot.isChecked(), swWakeLock.isChecked(), swSound.isChecked(),
            swLockContent.isChecked(), swFullScreen.isChecked());
        tvSavedHint.setText("连接配置已保存 · " + new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date()));
        tvSavedHint.setTextColor(Ui.GREEN);
        ServiceController.applyPreferences(this);
        if (showToast) {
            Ui.toast(this, Prefs.isEnabled(this) ? "配置已保存并重新连接" : "配置已保存");
            if (Prefs.isEnabled(this)) ServiceController.reload(this);
        }
        refreshRuntimeViews();
        return true;
    }

    private void runCloudTest(Button btn) {
        if (!saveConfigFromUi(false)) return;
        btn.setEnabled(false);
        btn.setText("正在发送…");
        requestNotifyPermission();
        if (!Prefs.isEnabled(this)) ServiceController.start(this);
        boolean wasConnected = "CONNECTED".equals(RuntimeState.state);
        ioExecutor.execute(() -> {
            try {
                if (!wasConnected) Thread.sleep(2000L);
                String url = Prefs.httpEndpointFromWs(Prefs.getServerUrl(this), "api/send");
                String marker = "来自设置页的云端测试 · " + new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
                JSONObject body = new JSONObject();
                body.put("title", "Pushgo · 云端测试");
                body.put("body", marker);
                body.put("channel", Prefs.getChannel(this));
                body.put("priority", "high");
                HttpJson.Result r = HttpJson.request(url, "POST", Prefs.getToken(this), body.toString());
                mainHandler.post(() -> {
                    btn.setEnabled(true);
                    btn.setText("云端端到端测试");
                    if (r.code == 200 && r.body != null && r.body.contains("\"ok\":true")) {
                        Ui.toast(this, "服务器已投递，等待本机接收并弹通知…");
                    } else {
                        new AlertDialog.Builder(this).setTitle("云端发送失败")
                            .setMessage("HTTP " + r.code + "\n" + r.body).setPositiveButton("知道了", null).show();
                    }
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    btn.setEnabled(true);
                    btn.setText("云端端到端测试");
                    Ui.toast(this, "发送失败：" + e.getMessage());
                });
            }
        });
    }

    private void refreshRuntimeViews() {
        if (tvServiceSummary == null) return;
        boolean enabled = Prefs.isEnabled(this);
        suppressSwitch = true;
        swEnabled.setChecked(enabled);
        suppressSwitch = false;

        String st = RuntimeState.state;
        if (enabled && "CONNECTED".equals(st)) {
            tvServiceSummary.setText("状态：运行中 · 已连接服务器");
            tvServiceSummary.setTextColor(Ui.GREEN);
        } else if (enabled) {
            tvServiceSummary.setText("状态：服务运行中 · " + RuntimeState.detail);
            tvServiceSummary.setTextColor(Ui.ORANGE);
        } else {
            tvServiceSummary.setText("状态：已关闭");
            tvServiceSummary.setTextColor(Ui.SUB);
        }
        String lastErr = RuntimeState.lastError.isEmpty() ? "" : "\n最近提示：" + RuntimeState.lastError;
        tvStatusMeta.setText("频道 " + Prefs.getChannel(this) + "  ·  累计收到 " + Prefs.getReceivedCount(this)
            + " 条  ·  续传游标 " + Prefs.getLastSeq(this) + lastErr);

        try {
            android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            boolean ok = nm != null && nm.areNotificationsEnabled();
            tvNotify.setText(ok ? "✓ 系统通知权限已开启" : "⚠ 通知权限未开启（建议开启以显示提醒）");
            tvNotify.setTextColor(ok ? Ui.GREEN : Ui.ORANGE);
        } catch (Throwable ignored) {}
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            boolean ok = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            tvBattery.setText(ok ? "✓ 已加入电池优化白名单" : "⚠ 未加入电池优化白名单（锁屏保活建议开启）");
            tvBattery.setTextColor(ok ? Ui.GREEN : Ui.ORANGE);
        } catch (Throwable ignored) {}
    }

    private void requestNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }

    private void openBatteryOptimizationSettings() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Ui.toast(this, "已在电池优化白名单中");
                return;
            }
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception ignored) {}
        }
    }

    private void openNotificationSettings() {
        requestNotifyPermission();
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        }
    }

    private void openFullScreenPermission() {
        try {
            Intent i = new Intent("android.settings.MANAGE_APP_USE_FULL_SCREEN_INTENT",
                Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception ignored) {}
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
                Intent i = new Intent().setComponent(new ComponentName(c[0], c[1])).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                Ui.toast(this, "请允许「Pushgo」自启动与后台活动");
                return;
            } catch (Throwable ignored) {}
        }
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        Ui.toast(this, "未找到厂商专用页，请在应用启动管理中手动设置");
    }

    private void showTileDialog() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                StatusBarManager sbm = getSystemService(StatusBarManager.class);
                if (sbm != null) {
                    sbm.requestAddTileService(new ComponentName(this, PushTileService.class), "Pushgo",
                        Icon.createWithResource(this, R.drawable.ic_tile_bell),
                        Runnable::run, result -> Ui.toast(this, "磁贴添加请求结果：" + result));
                    Ui.toast(this, "如系统弹出确认框，请点击允许添加");
                    return;
                }
            } catch (Throwable ignored) {}
        }
        new AlertDialog.Builder(this)
            .setTitle("添加「Pushgo」磁贴")
            .setMessage("1. 从屏幕顶部下拉打开控制中心，再下拉一次展开全部开关。\n\n"
                + "2. 点击右上角「编辑/铅笔」图标。\n\n"
                + "3. 在可用开关中找到铃铛图标的「Pushgo」，拖到常用区域并保存。\n\n"
                + "点一下磁贴变蓝开启后台推送；再点一下变灰停止。长按磁贴可直接进入本设置页。")
            .setPositiveButton("知道了", null).show();
    }
}

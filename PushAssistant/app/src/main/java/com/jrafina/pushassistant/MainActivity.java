package com.jrafina.pushassistant;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressLint({"SetTextI18n", "RtlHardcoded"}) // User explicitly requested a physical right-side drawer.
public class MainActivity extends Activity {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;
    private boolean receiverRegistered = false;

    private TextView tvHeaderTitle, tvHeaderStatus;
    private LinearLayout listContainer, scheduledToolbar, drawerItemsBox;
    private TextView tabPending, tabAll, tvDrawerBadge;
    private FrameLayout drawerOverlay;
    private LinearLayout drawerPanel;
    private View drawerBackdrop;

    private boolean scheduledMode = false; // false = received messages, true = 已安排
    private boolean showAllTasks = false;
    private boolean drawerOpen = false;

    private final Runnable inboxRenderRunnable = this::renderInboxIfActive;
    private final Runnable tasksFetchRunnable = new Runnable() {
        @Override public void run() { fetchTasksFromServer(false); }
    };
    private final Runnable tasksRenderRunnable = this::renderTasksIfActive;

    private final android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent == null ? "" : intent.getAction();
            refreshHeaderStatus();
            if (StateBus.ACTION_MESSAGE.equals(action)) {
                mainHandler.removeCallbacks(inboxRenderRunnable);
                mainHandler.postDelayed(inboxRenderRunnable, 150L); // Coalesce burst backlogs into one redraw.
                mainHandler.removeCallbacks(tasksRenderRunnable);
                mainHandler.postDelayed(tasksRenderRunnable, 300L);
            } else if (StateBus.ACTION_STATE.equals(action)) {
                mainHandler.removeCallbacks(inboxRenderRunnable);
                mainHandler.postDelayed(inboxRenderRunnable, 200L);
            } else if (StateBus.ACTION_TASKS.equals(action)) {
                scheduleTasksFetch(600L); // Server pushed a tasks_changed hint.
            }
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "main-io");
            t.setDaemon(true);
            return t;
        });
        buildUi();
        renderCurrentView();
        refreshHeaderStatus();
        handleDeepLink(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleDeepLink(intent);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(StateBus.ACTION_STATE);
            f.addAction(StateBus.ACTION_MESSAGE);
            f.addAction(StateBus.ACTION_TASKS);
            Compat.registerInternalReceiver(this, receiver, f);
            receiverRegistered = true;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
        refreshHeaderStatus();
        renderCurrentView();
        scheduleTasksFetch(150L);
    }

    @Override protected void onStop() {
        if (receiverRegistered) {
            try { unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) {}
            receiverRegistered = false;
        }
        super.onStop();
    }

    @Override protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (ioExecutor != null) ioExecutor.shutdownNow();
        super.onDestroy();
    }

    private void handleDeepLink(Intent in) {
        if (in == null) return;
        long seq = in.getLongExtra("seq", -1L);
        boolean explicitOpen = "com.jrafina.pushassistant.OPEN_MESSAGE".equals(in.getAction());
        if (seq > 0 && (explicitOpen || in.hasExtra("seq"))) {
            Intent d = new Intent(this, MessageDetailActivity.class);
            d.putExtra("seq", seq);
            d.putExtra("title", in.getStringExtra("title"));
            d.putExtra("body", in.getStringExtra("body"));
            d.putExtra("ts", in.getLongExtra("ts", 0L));
            in.removeExtra("seq");
            mainHandler.post(() -> startActivity(d));
        }
    }

    private void buildUi() {
        FrameLayout rootOverlay = new FrameLayout(this);

        LinearLayout mainColumn = new LinearLayout(this);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        mainColumn.setBackgroundColor(Ui.BG);
        rootOverlay.addView(mainColumn, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top app bar: hamburger (left) | title + connection status | gear (right)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        topBar.setMinimumHeight(Ui.dp(this, 64));
        topBar.setBackgroundColor(Color.WHITE);

        topBar.addView(Ui.iconButton(this, R.drawable.ic_menu_hamburger, "菜单",
            v -> toggleDrawer()), new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setPadding(Ui.dp(this, 6), 0, 0, 0);
        tvHeaderTitle = Ui.text(this, "消息", 22, Ui.TEXT, true);
        titleCol.addView(tvHeaderTitle);
        tvHeaderStatus = Ui.text(this, "● 状态查询中", 12, Ui.SUB, false);
        tvHeaderStatus.setPadding(0, Ui.dp(this, 2), 0, 0);
        tvHeaderStatus.setContentDescription("运行状态，点按进入设置");
        tvHeaderStatus.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        titleCol.addView(tvHeaderStatus);
        topBar.addView(titleCol, Ui.wrapWeight(this, 1f, 6));

        ImageButton gear = Ui.iconButton(this, R.drawable.ic_gear, "设置",
            v -> startActivity(new Intent(this, SettingsActivity.class)));
        topBar.addView(gear, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        mainColumn.addView(topBar);

        // Scheduled mode filter bar (hidden on inbox)
        scheduledToolbar = new LinearLayout(this);
        scheduledToolbar.setOrientation(LinearLayout.HORIZONTAL);
        scheduledToolbar.setGravity(Gravity.CENTER_VERTICAL);
        scheduledToolbar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 2));
        tabPending = Ui.text(this, "待推送", 13, Ui.ACCENT, true);
        tabPending.setGravity(Gravity.CENTER);
        tabPending.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        tabPending.setOnClickListener(v -> {
            showAllTasks = false;
            updateFilterTabs();
            renderTasks();
        });
        scheduledToolbar.addView(tabPending);

        tabAll = Ui.text(this, "全部", 13, Ui.SUB, false);
        tabAll.setGravity(Gravity.CENTER);
        tabAll.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        LinearLayout.LayoutParams allLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        allLp.setMargins(Ui.dp(this, 8), 0, 0, 0);
        tabAll.setOnClickListener(v -> {
            showAllTasks = true;
            updateFilterTabs();
            renderTasks();
        });
        scheduledToolbar.addView(tabAll, allLp);

        View spacer = new View(this);
        scheduledToolbar.addView(spacer, Ui.wrapWeight(this, 1f, 0));
        TextView refresh = Ui.text(this, "刷新", 13, Ui.ACCENT, true);
        refresh.setGravity(Gravity.CENTER);
        refresh.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        refresh.setOnClickListener(v -> fetchTasksFromServer(true));
        scheduledToolbar.addView(refresh);
        scheduledToolbar.setVisibility(View.GONE);
        mainColumn.addView(scheduledToolbar);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 104));
        sv.addView(listContainer);
        mainColumn.addView(sv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom-right blue circle with white plus
        ImageView fab = new ImageView(this);
        fab.setImageResource(R.drawable.ic_plus_white);
        fab.setScaleType(ImageView.ScaleType.FIT_CENTER);
        fab.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));
        GradientDrawable oval = new GradientDrawable();
        oval.setShape(GradientDrawable.OVAL);
        oval.setColor(Ui.ACCENT);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(Color.WHITE);
        fab.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), oval, mask));
        fab.setElevation(Ui.dp(this, 8));
        fab.setContentDescription("新建定时推送");
        fab.setOnClickListener(v -> {
            requestNotifyPermission();
            startActivity(new Intent(this, CreateTaskActivity.class));
        });
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58),
            Gravity.BOTTOM | Gravity.END);
        fabLp.setMargins(0, 0, Ui.dp(this, 22), Ui.dp(this, 24));
        rootOverlay.addView(fab, fabLp);

        // Right-side slide-out drawer (partial width, not full screen)
        drawerOverlay = new FrameLayout(this);
        drawerOverlay.setVisibility(View.GONE);
        drawerOverlay.setClickable(true); // Prevent taps passing through to home list.

        drawerBackdrop = new View(this);
        drawerBackdrop.setBackgroundColor(0x66000000);
        drawerBackdrop.setOnClickListener(v -> closeDrawer());
        drawerOverlay.addView(drawerBackdrop, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int drawerW = Math.max(Ui.dp(this, 250), Math.min(Ui.dp(this, 320), (int) (screenW * 0.78f)));
        drawerPanel = new LinearLayout(this);
        drawerPanel.setOrientation(LinearLayout.VERTICAL);
        drawerPanel.setBackgroundColor(Color.WHITE);
        drawerPanel.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        drawerPanel.setElevation(Ui.dp(this, 18));
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(drawerW, ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.RIGHT | Gravity.TOP);
        drawerOverlay.addView(drawerPanel, panelLp);
        rootOverlay.addView(drawerOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(rootOverlay);
        buildDrawerContents();
    }

    private void buildDrawerContents() {
        drawerPanel.removeAllViews();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 16));
        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.ic_launcher_art);
        head.addView(art, new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46)));
        LinearLayout ht = new LinearLayout(this);
        ht.setOrientation(LinearLayout.VERTICAL);
        ht.setPadding(Ui.dp(this, 12), 0, 0, 0);
        ht.addView(Ui.text(this, "推送助手", 18, Ui.TEXT, true));
        TextView sub = Ui.text(this, Prefs.getDeviceName(this), 11, Ui.SUB, false);
        sub.setPadding(0, Ui.dp(this, 3), 0, 0);
        ht.addView(sub);
        head.addView(ht, Ui.wrapWeight(this, 1f, 0));
        drawerPanel.addView(head);

        drawerPanel.addView(Ui.divider(this));

        drawerItemsBox = new LinearLayout(this);
        drawerItemsBox.setOrientation(LinearLayout.VERTICAL);
        drawerItemsBox.setPadding(0, Ui.dp(this, 12), 0, 0);
        drawerPanel.addView(drawerItemsBox);
        populateDrawerItems();

        TextView foot = Ui.text(this, "定时任务保存在服务器上，由服务器到点推送。", 11, Ui.SUB, false);
        foot.setLineSpacing(0f, 1.35f);
        foot.setPadding(Ui.dp(this, 4), 0, 0, Ui.dp(this, 8));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.setMargins(0, 0, 0, 0);
        foot.setLayoutParams(flp);
        // Pin footer near bottom with weight spacer.
        View gap = new View(this);
        drawerPanel.addView(gap, new LinearLayout.LayoutParams(1, 0, 1f));
        drawerPanel.addView(foot);
    }

    private void populateDrawerItems() {
        if (drawerItemsBox == null) return;
        drawerItemsBox.removeAllViews();
        drawerItemsBox.addView(drawerItem(R.drawable.ic_chat_bubble, "消息", !scheduledMode, 0, v -> {
            closeDrawer();
            if (scheduledMode) setMode(false);
        }));
        drawerItemsBox.addView(drawerItem(R.drawable.ic_schedule_clock, "已安排", scheduledMode,
            TaskApi.pendingCountInCache(this), v -> {
                closeDrawer();
                if (!scheduledMode) setMode(true);
            }));
        View d = Ui.divider(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
        dlp.setMargins(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        drawerItemsBox.addView(d, dlp);
        drawerItemsBox.addView(drawerItem(R.drawable.ic_gear, "设置", false, 0, v -> {
            closeDrawer();
            startActivity(new Intent(this, SettingsActivity.class));
        }));
    }

    private LinearLayout drawerItem(int iconRes, String labelText, boolean active, int badge, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Ui.dp(this, 54));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        GradientDrawable bg = Ui.round(this, active ? 0xFFEAF1FF : 0x00FFFFFF, 12, 0);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x181F65F5), bg, null));

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(active ? Ui.ACCENT : 0xFF5B6475, android.graphics.PorterDuff.Mode.SRC_IN);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24)));

        TextView t = Ui.text(this, labelText, 16, active ? Ui.ACCENT : Ui.TEXT, active);
        t.setPadding(Ui.dp(this, 14), 0, 0, 0);
        row.addView(t, Ui.wrapWeight(this, 1f, 6));

        if (badge > 0) {
            TextView b = Ui.text(this, String.valueOf(badge), 12, Color.WHITE, true);
            b.setGravity(Gravity.CENTER);
            b.setBackground(Ui.round(this, Ui.ACCENT, 11, 0));
            b.setPadding(Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2));
            row.addView(b);
            if (labelText.equals("已安排")) tvDrawerBadge = b;
        } else if (labelText.equals("已安排")) {
            tvDrawerBadge = null;
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, Ui.dp(this, 6));
        row.setLayoutParams(lp);
        row.setOnClickListener(click);
        return row;
    }

    private void toggleDrawer() {
        if (drawerOpen) closeDrawer();
        else openDrawer();
    }

    private void openDrawer() {
        if (drawerOpen || drawerOverlay == null) return;
        drawerOpen = true;
        populateDrawerItems();
        drawerOverlay.setVisibility(View.VISIBLE);
        drawerOverlay.bringToFront();
        drawerOverlay.post(() -> {
            if (!drawerOpen) return;
            float w = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : Ui.dp(this, 280);
            drawerPanel.animate().cancel();
            drawerBackdrop.animate().cancel();
            drawerPanel.setTranslationX(w);
            drawerBackdrop.setAlpha(0f);
            drawerPanel.animate().translationX(0f).setDuration(230)
                .setInterpolator(new DecelerateInterpolator()).start();
            drawerBackdrop.animate().alpha(1f).setDuration(200).start();
        });
    }

    private void closeDrawer() {
        if (!drawerOpen || drawerOverlay == null) return;
        drawerOpen = false;
        float w = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : Ui.dp(this, 280);
        drawerPanel.animate().cancel();
        drawerBackdrop.animate().cancel();
        drawerPanel.animate().translationX(w).setDuration(190).start();
        drawerBackdrop.animate().alpha(0f).setDuration(180).setListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (!drawerOpen) drawerOverlay.setVisibility(View.GONE);
            }
        }).start();
    }

    @Override public void onBackPressed() {
        if (drawerOpen) { closeDrawer(); return; }
        if (scheduledMode) { setMode(false); return; }
        super.onBackPressed();
    }

    private void setMode(boolean scheduled) {
        scheduledMode = scheduled;
        tvHeaderTitle.setText(scheduled ? "已安排" : "消息");
        scheduledToolbar.setVisibility(scheduled ? View.VISIBLE : View.GONE);
        if (scheduled) {
            renderTasks();
            updateFilterTabs();
            fetchTasksFromServer(false);
        } else {
            renderInbox();
        }
    }

    private void renderCurrentView() {
        if (listContainer == null) return;
        tvHeaderTitle.setText(scheduledMode ? "已安排" : "消息");
        scheduledToolbar.setVisibility(scheduledMode ? View.VISIBLE : View.GONE);
        if (scheduledMode) {
            updateFilterTabs();
            renderTasks();
        } else {
            renderInbox();
        }
    }

    private void renderInboxIfActive() {
        if (!scheduledMode) renderInbox();
    }

    private void renderTasksIfActive() {
        if (scheduledMode) renderTasks();
    }

    private void refreshHeaderStatus() {
        if (tvHeaderStatus == null) return;
        boolean enabled = Prefs.isEnabled(this);
        if (!enabled || "STOPPED".equals(RuntimeState.state)) {
            tvHeaderStatus.setText("● 服务未开启（点按进入设置开启）");
            tvHeaderStatus.setTextColor(Ui.SUB);
        } else if ("CONNECTED".equals(RuntimeState.state)) {
            tvHeaderStatus.setText("● 已连接 · 实时接收消息中");
            tvHeaderStatus.setTextColor(Ui.GREEN);
        } else {
            tvHeaderStatus.setText("● 运行中 · " + RuntimeState.detail);
            tvHeaderStatus.setTextColor(Ui.ORANGE);
        }
    }

    private void renderInbox() {
        if (listContainer == null || scheduledMode) return;
        listContainer.removeAllViews();

        if (!Prefs.isEnabled(this)) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.HORIZONTAL);
            banner.setGravity(Gravity.CENTER_VERTICAL);
            banner.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
            banner.setBackground(Ui.round(this, 0xFFFFF6E8, 14, 0xFFF5DFB9));
            TextView msg = Ui.text(this, "推送服务尚未开启，点这里开启后台接收", 13, 0xFF9C5B00, true);
            banner.addView(msg, Ui.wrapWeight(this, 1f, 8));
            TextView go = Ui.text(this, "开启", 14, Ui.ACCENT, true);
            banner.addView(go);
            banner.setOnClickListener(v -> {
                requestNotifyPermission();
                ServiceController.start(this);
                Ui.toast(this, "正在开启后台推送服务…");
                mainHandler.postDelayed(this::refreshHeaderStatus, 400L);
            });
            listContainer.addView(banner, itemLp(0, 12));
        }

        List<HistoryStore.Entry> items = HistoryStore.recent(this, 100);
        if (items.isEmpty()) {
            LinearLayout empty = emptyCard("还没有收到消息",
                "收到的服务器推送和定时提醒都会显示在这里。\n点击右下角蓝色 + 可以创建定时推送。",
                "本地测试一条", v -> {
                    requestNotifyPermission();
                    NotificationHelper.notifyLocalTest(this);
                    renderInbox();
                });
            listContainer.addView(empty, itemLp(4, 0));
            return;
        }

        for (HistoryStore.Entry e : items) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(Ui.dp(this, 16), Ui.dp(this, 15), Ui.dp(this, 16), Ui.dp(this, 15));
            card.setBackground(new RippleDrawable(ColorStateList.valueOf(0x141F65F5),
                Ui.round(this, Color.WHITE, 16, 0xFFE8EDF5), null));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = Ui.text(this, e.title == null || e.title.isEmpty() ? "消息提醒" : e.title, 16, Ui.TEXT, true);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(title, Ui.wrapWeight(this, 1f, 8));
            TextView time = Ui.text(this, Ui.shortTime(e.ts), 12, Ui.SUB, false);
            row.addView(time);
            card.addView(row);

            TextView preview = Ui.text(this, e.body == null ? "" : e.body, 14, 0xFF4B5565, false);
            preview.setMaxLines(2);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            preview.setLineSpacing(0f, 1.25f);
            preview.setPadding(0, Ui.dp(this, 7), 0, 0);
            card.addView(preview);

            String channel = e.channel == null || e.channel.isEmpty() ? "default" : e.channel;
            TextView meta = Ui.text(this, "频道 " + channel + (e.seq > 0 ? "  ·  #" + e.seq : "  ·  本机测试"), 11, 0xFF98A1B3, false);
            meta.setPadding(0, Ui.dp(this, 9), 0, 0);
            card.addView(meta);

            card.setOnClickListener(v -> {
                Intent d = new Intent(this, MessageDetailActivity.class);
                d.putExtra("seq", e.seq);
                d.putExtra("title", e.title);
                d.putExtra("body", e.body);
                d.putExtra("ts", e.ts);
                startActivity(d);
            });
            card.setOnLongClickListener(v -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("message", e.title + "\n" + e.body));
                Ui.toast(this, "已复制这条消息");
                return true;
            });
            listContainer.addView(card, itemLp(0, 12));
        }
    }

    private void updateFilterTabs() {
        if (tabPending == null) return;
        tabPending.setText("待推送 (" + TaskApi.pendingCountInCache(this) + ")");
        tabPending.setBackground(Ui.round(this, showAllTasks ? 0xFFF0F2F6 : Ui.SOFT_BLUE, 10, 0));
        tabPending.setTextColor(showAllTasks ? Ui.SUB : Ui.ACCENT);
        tabAll.setBackground(Ui.round(this, showAllTasks ? Ui.SOFT_BLUE : 0xFFF0F2F6, 10, 0));
        tabAll.setTextColor(showAllTasks ? Ui.ACCENT : Ui.SUB);
    }

    private void renderTasks() {
        if (listContainer == null || !scheduledMode) return;
        updateFilterTabs();
        listContainer.removeAllViews();

        List<ScheduledTask> all = TaskApi.cached(this);
        List<ScheduledTask> visible = new ArrayList<>();
        for (ScheduledTask t : all) {
            if (showAllTasks || "pending".equals(t.status)) {
                visible.add(t);
                if (visible.size() >= 100) break;
            }
        }

        if (visible.isEmpty()) {
            LinearLayout empty = emptyCard(
                showAllTasks ? "还没有定时推送记录" : "没有待推送的定时任务",
                showAllTasks ? "在首页右下角点击蓝色 + 创建你的第一个定时推送。" : "可切换右上角「全部」查看已推送或已取消的记录，或点右下角 + 新建。",
                "新建定时推送", v -> startActivity(new Intent(this, CreateTaskActivity.class)));
            listContainer.addView(empty, itemLp(8, 0));
            return;
        }

        for (ScheduledTask t : visible) {
            listContainer.addView(taskCard(t), itemLp(0, 12));
        }
    }

    private LinearLayout taskCard(ScheduledTask t) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 14));
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(0x141F65F5),
            Ui.round(this, Color.WHITE, 16, 0xFFE8EDF5), null));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, t.title.isEmpty() ? "定时提醒" : t.title, 16, Ui.TEXT, true);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(title, Ui.wrapWeight(this, 1f, 10));
        TextView badge = statusBadge(t.status);
        head.addView(badge);
        card.addView(head);

        if (!t.body.isEmpty()) {
            TextView body = Ui.text(this, t.body, 14, 0xFF4B5565, false);
            body.setMaxLines(2);
            body.setEllipsize(TextUtils.TruncateAt.END);
            body.setPadding(0, Ui.dp(this, 8), 0, 0);
            card.addView(body);
        }

        LinearLayout timeBox = new LinearLayout(this);
        timeBox.setOrientation(LinearLayout.VERTICAL);
        timeBox.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        timeBox.setBackground(Ui.round(this, 0xFFF6F8FC, 10, 0));
        long localRunAt = Prefs.toLocalEpoch(this, t.runAt);
        TextView rt = Ui.text(this, "推送时间：" + Ui.fullTime(localRunAt), 13, Ui.TEXT, true);
        timeBox.addView(rt);
        if ("pending".equals(t.status)) {
            TextView left = Ui.text(this, relativeRemaining(localRunAt), 11, Ui.ACCENT, false);
            left.setPadding(0, Ui.dp(this, 4), 0, 0);
            timeBox.addView(left);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(0, Ui.dp(this, 12), 0, 0);
        card.addView(timeBox, tlp);

        if ("pending".equals(t.status)) {
            LinearLayout foot = new LinearLayout(this);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            foot.setGravity(Gravity.CENTER_VERTICAL);
            foot.setPadding(0, Ui.dp(this, 12), 0, 0);
            TextView tip = Ui.text(this, "由服务器定时执行", 11, Ui.SUB, false);
            foot.addView(tip, Ui.wrapWeight(this, 1f, 10));
            Button cancel = Ui.outlineButton(this, "取消任务", Ui.RED);
            cancel.setTextSize(13);
            cancel.setMinimumHeight(Ui.dp(this, 38));
            cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
            cancel.setOnClickListener(v -> confirmCancel(t));
            foot.addView(cancel);
            card.addView(foot);
        }

        card.setOnClickListener(v -> showTaskDetail(t));
        return card;
    }

    private TextView statusBadge(String status) {
        String label;
        if ("sent".equals(status)) label = "已推送";
        else if ("cancelled".equals(status)) label = "已取消";
        else label = "待推送";
        int bgColor, fgColor;
        if ("sent".equals(status)) { bgColor = 0xFFE9F8EF; fgColor = Ui.GREEN; }
        else if ("cancelled".equals(status)) { bgColor = 0xFFF0F2F6; fgColor = Ui.SUB; }
        else { bgColor = 0xFFEAF1FF; fgColor = Ui.ACCENT; }
        TextView v = Ui.text(this, label, 11, fgColor, true);
        v.setBackground(Ui.round(this, bgColor, 8, 0));
        v.setPadding(Ui.dp(this, 9), Ui.dp(this, 4), Ui.dp(this, 9), Ui.dp(this, 4));
        return v;
    }

    private String relativeRemaining(long runAt) {
        long diffSec = (runAt - System.currentTimeMillis()) / 1000L;
        if (diffSec <= 5) return "即将推送";
        if (diffSec < 60) return "约 " + diffSec + " 秒后推送";
        long mins = diffSec / 60L;
        if (mins < 60) return "约 " + mins + " 分钟后推送";
        long hours = mins / 60L;
        if (hours < 24) return "约 " + hours + " 小时 " + (mins % 60) + " 分钟后推送";
        return "约 " + (hours / 24) + " 天后推送";
    }

    private void confirmCancel(ScheduledTask t) {
        new AlertDialog.Builder(this)
            .setTitle("取消这个定时推送？")
            .setMessage(t.title + "\n\n原定推送时间：" + Ui.fullTime(Prefs.toLocalEpoch(this, t.runAt)) + "\n取消后服务器将不会再推送此条。")
            .setPositiveButton("取消推送", (d, w) -> doCancelTask(t))
            .setNegativeButton("保留", null).show();
    }

    private void doCancelTask(ScheduledTask t) {
        Ui.toast(this, "正在取消服务器任务…");
        ioExecutor.execute(() -> {
            try {
                TaskApi.cancel(this, t.id);
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    Ui.toast(this, "已取消该定时推送");
                    renderTasks();
                    updateFilterTabs();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    Ui.toast(this, "取消失败：" + e.getMessage());
                    fetchTasksFromServer(false);
                });
            }
        });
    }

    private void showTaskDetail(ScheduledTask t) {
        String status = "pending".equals(t.status) ? "待推送" : ("sent".equals(t.status) ? "已推送" : "已取消");
        StringBuilder sb = new StringBuilder();
        sb.append("状态：").append(status).append("\n");
        sb.append("推送时间：").append(Ui.fullTime(Prefs.toLocalEpoch(this, t.runAt))).append("\n");
        if (t.sentAt > 0) sb.append("实际推送：").append(Ui.fullTime(Prefs.toLocalEpoch(this, t.sentAt))).append("\n");
        sb.append("频道：").append(t.channel).append("\n\n").append(t.body);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
            .setTitle(t.title.isEmpty() ? "定时提醒" : t.title)
            .setMessage(sb.toString())
            .setNegativeButton("关闭", null);
        if ("pending".equals(t.status)) {
            b.setPositiveButton("取消推送", (d, w) -> doCancelTask(t));
        } else {
            b.setPositiveButton("删除这条记录", (d, w) -> deleteTaskRecord(t));
        }
        b.show();
    }

    private void deleteTaskRecord(ScheduledTask t) {
        ioExecutor.execute(() -> {
            try {
                TaskApi.deleteRecord(this, t.id);
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    Ui.toast(this, "记录已删除");
                    renderTasks();
                    updateFilterTabs();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> Ui.toast(this, "删除失败：" + e.getMessage()));
            }
        });
    }

    private void scheduleTasksFetch(long delayMs) {
        mainHandler.removeCallbacks(tasksFetchRunnable);
        mainHandler.postDelayed(tasksFetchRunnable, delayMs);
    }

    private void fetchTasksFromServer(boolean manual) {
        if (Prefs.getToken(this).isEmpty()) return;
        ioExecutor.execute(() -> {
            try {
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    updateFilterTabs();
                    renderTasksIfActive();
                    if (drawerOpen) populateDrawerItems();
                });
            } catch (Throwable e) {
                if (manual) {
                    mainHandler.post(() -> Ui.toast(this, "刷新失败：" + e.getMessage()));
                }
            }
        });
    }

    private LinearLayout emptyCard(String title, String hint, String btnText, View.OnClickListener click) {
        LinearLayout card = Ui.card(this);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(Ui.dp(this, 24), Ui.dp(this, 30), Ui.dp(this, 24), Ui.dp(this, 26));
        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.ic_launcher_art);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(Ui.dp(this, 76), Ui.dp(this, 76));
        alp.setMargins(0, 0, 0, Ui.dp(this, 14));
        card.addView(art, alp);
        TextView t = Ui.text(this, title, 17, Ui.TEXT, true);
        t.setGravity(Gravity.CENTER);
        card.addView(t);
        TextView h = Ui.text(this, hint, 13, Ui.SUB, false);
        h.setGravity(Gravity.CENTER);
        h.setLineSpacing(0f, 1.4f);
        h.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 18));
        card.addView(h);
        Button b = Ui.button(this, btnText, false);
        b.setOnClickListener(click);
        card.addView(b);
        return card;
    }

    private LinearLayout.LayoutParams itemLp(int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, topDp), 0, Ui.dp(this, bottomDp));
        return lp;
    }

    private void requestNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }
}

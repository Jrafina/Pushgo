package com.jrafina.pushassistant;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.app.Activity;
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

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@SuppressLint({"SetTextI18n", "RtlHardcoded"}) // User explicitly requested physical LEFT-side drawer.
public class MainActivity extends Activity {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;
    private boolean receiverRegistered = false;

    private TextView tvHeaderStatus;
    private LinearLayout listContainer;
    private FrameLayout drawerOverlay;
    private LinearLayout drawerPanel;
    private View drawerBackdrop;
    private boolean drawerOpen = false;

    private final Runnable renderRunnable = this::renderInbox;

    private final android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            refreshHeaderStatus();
            mainHandler.removeCallbacks(renderRunnable);
            mainHandler.postDelayed(renderRunnable, 150L);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "home-badge-http");
            t.setDaemon(true);
            return t;
        });
        buildUi();
        renderInbox();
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
            Compat.registerInternalReceiver(this, receiver, f);
            receiverRegistered = true;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
        refreshHeaderStatus();
        renderInbox();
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
        if (seq > 0 && ("com.jrafina.pushassistant.OPEN_MESSAGE".equals(in.getAction()) || in.hasExtra("seq"))) {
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
        titleCol.addView(Ui.text(this, "Pushgo", 22, Ui.TEXT, true));
        tvHeaderStatus = Ui.text(this, "● 状态查询中", 12, Ui.SUB, false);
        tvHeaderStatus.setPadding(0, Ui.dp(this, 2), 0, 0);
        tvHeaderStatus.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        titleCol.addView(tvHeaderStatus);
        topBar.addView(titleCol, Ui.wrapWeight(this, 1f, 6));

        topBar.addView(Ui.iconButton(this, R.drawable.ic_gear, "设置",
            v -> startActivity(new Intent(this, SettingsActivity.class))),
            new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        mainColumn.addView(topBar);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 108));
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
        fab.setContentDescription("新建安排");
        fab.setOnClickListener(v -> {
            requestNotifyPermission();
            startActivity(new Intent(this, CreateTaskActivity.class));
        });
        FrameLayout.LayoutParams fabLp = new FrameLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 58),
            Gravity.BOTTOM | Gravity.END);
        fabLp.setMargins(0, 0, Ui.dp(this, 22), Ui.dp(this, 24));
        rootOverlay.addView(fab, fabLp);

        // Left-side drawer panel (physical left edge, slides in dynamically from left).
        drawerOverlay = new FrameLayout(this);
        drawerOverlay.setVisibility(View.GONE);
        drawerOverlay.setClickable(true);

        drawerBackdrop = new View(this);
        drawerBackdrop.setBackgroundColor(0x66000000);
        drawerBackdrop.setOnClickListener(v -> closeDrawer());
        drawerOverlay.addView(drawerBackdrop, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int drawerW = Math.max(Ui.dp(this, 240), Math.min(Ui.dp(this, 300), (int) (screenW * 0.80f)));
        drawerPanel = new LinearLayout(this);
        drawerPanel.setOrientation(LinearLayout.VERTICAL);
        drawerPanel.setBackgroundColor(Color.WHITE);
        drawerPanel.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20));
        drawerPanel.setElevation(Ui.dp(this, 18));
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(drawerW, ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.LEFT | Gravity.TOP);
        panelLp.leftMargin = 0;
        drawerOverlay.addView(drawerPanel, panelLp);

        buildDrawerItems();
        rootOverlay.addView(drawerOverlay, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootOverlay);
    }

    private void buildDrawerItems() {
        drawerPanel.removeAllViews();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 18));
        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.ic_launcher_art);
        art.setScaleType(ImageView.ScaleType.FIT_CENTER);
        head.addView(art, new LinearLayout.LayoutParams(Ui.dp(this, 46), Ui.dp(this, 46)));
        TextView appName = Ui.text(this, "Pushgo", 18, Ui.TEXT, true);
        appName.setPadding(Ui.dp(this, 12), 0, 0, 0);
        head.addView(appName, Ui.wrapWeight(this, 1f, 0));
        drawerPanel.addView(head, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        drawerPanel.addView(Ui.divider(this), new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1)));

        // Vertical category list pinned directly under the header divider, stacked top-to-bottom.
        // Future categories only need one more addDrawerCategory(...) line here.
        drawerMenuBox = new LinearLayout(this);
        drawerMenuBox.setOrientation(LinearLayout.VERTICAL);
        drawerMenuBox.setPadding(0, Ui.dp(this, 12), 0, 0);
        addDrawerCategory(R.drawable.ic_schedule_clock, "已安排", ScheduledTasksActivity.class);
        addDrawerCategory(R.drawable.ic_gear, "设置", SettingsActivity.class);
        drawerPanel.addView(drawerMenuBox, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout drawerMenuBox;

    private void addDrawerCategory(int iconRes, String labelText, Class<?> targetActivity) {
        LinearLayout row = drawerCategoryRow(iconRes, labelText, v -> {
            closeDrawer();
            startActivity(new Intent(MainActivity.this, targetActivity));
        });
        drawerMenuBox.addView(row, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout drawerCategoryRow(int iconRes, String labelText, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x181F65F5),
            Ui.round(this, 0x00FFFFFF, 12, 0), null));

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(Ui.ACCENT, android.graphics.PorterDuff.Mode.SRC_IN);
        row.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 25), Ui.dp(this, 25)));

        // TextView (with intrinsic text measurement) takes weight=1 to push chevron right.
        // Never use a plain View(width=0, height=WRAP, weight=1) spacer: it causes bogus full-parent-height measurement.
        TextView t = Ui.text(this, labelText, 17, Ui.TEXT, true);
        t.setSingleLine(true);
        t.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 8), 0);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(t, tLp);

        TextView chevron = Ui.text(this, "›", 22, 0xFFB0B7C6, false);
        row.addView(chevron, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, Ui.dp(this, 8));
        row.setOnClickListener(click);
        row.setContentDescription(labelText);
        row.setLayoutParams(rowLp);
        return row;
    }

    private void toggleDrawer() {
        if (drawerOpen) closeDrawer();
        else openDrawer();
    }

    private void openDrawer() {
        if (drawerOpen) return;
        drawerOpen = true;
        drawerOverlay.animate().cancel();
        drawerPanel.animate().cancel();
        drawerBackdrop.animate().cancel();
        drawerOverlay.setVisibility(View.VISIBLE);
        drawerOverlay.bringToFront();
        drawerOverlay.post(() -> {
            if (!drawerOpen) return;
            float w = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : Ui.dp(this, 280);
            drawerPanel.setTranslationX(-w); // Start off the LEFT edge, slide rightwards into screen.
            drawerBackdrop.setAlpha(0f);
            drawerPanel.animate().translationX(0f).setDuration(220)
                .setInterpolator(new DecelerateInterpolator()).start();
            drawerBackdrop.animate().alpha(1f).setDuration(200).start();
        });
        // Safety net against OEM animation quirk: final resting state guaranteed on-screen.
        mainHandler.postDelayed(() -> {
            if (drawerOpen && drawerOverlay != null) {
                drawerOverlay.setVisibility(View.VISIBLE);
                drawerPanel.setTranslationX(0f);
                drawerBackdrop.setAlpha(1f);
            }
        }, 350L);
    }

    private void closeDrawer() {
        if (!drawerOpen || drawerOverlay == null) return;
        drawerOpen = false;
        float w = drawerPanel.getWidth() > 0 ? drawerPanel.getWidth() : Ui.dp(this, 280);
        drawerPanel.animate().cancel();
        drawerBackdrop.animate().cancel();
        drawerPanel.animate().translationX(-w).setDuration(180).start();
        drawerBackdrop.animate().alpha(0f).setDuration(170).setListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (!drawerOpen) drawerOverlay.setVisibility(View.GONE);
            }
        }).start();
        mainHandler.postDelayed(() -> {
            if (!drawerOpen && drawerOverlay != null) drawerOverlay.setVisibility(View.GONE);
        }, 260L);
    }

    @Override public void onBackPressed() {
        if (drawerOpen) { closeDrawer(); return; }
        super.onBackPressed();
    }

    private void refreshHeaderStatus() {
        if (tvHeaderStatus == null) return;
        if (!Prefs.isEnabled(this) || "STOPPED".equals(RuntimeState.state)) {
            tvHeaderStatus.setText("● 服务未开启（点按进入设置）");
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
        if (listContainer == null) return;
        listContainer.removeAllViews();
        if (!Prefs.isEnabled(this)) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.HORIZONTAL);
            banner.setGravity(Gravity.CENTER_VERTICAL);
            banner.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
            banner.setBackground(Ui.round(this, 0xFFFFF6E8, 14, 0xFFF5DFB9));
            TextView msg = Ui.text(this, "推送服务尚未开启，点这里开启后台接收", 13, 0xFF9C5B00, true);
            banner.addView(msg, Ui.wrapWeight(this, 1f, 8));
            banner.addView(Ui.text(this, "开启", 14, Ui.ACCENT, true));
            banner.setOnClickListener(v -> {
                requestNotifyPermission();
                ServiceController.start(this);
                Ui.toast(this, "正在开启后台推送服务…");
                mainHandler.postDelayed(this::refreshHeaderStatus, 400L);
            });
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bLp.setMargins(0, 0, 0, Ui.dp(this, 12));
            listContainer.addView(banner, bLp);
        }

        List<HistoryStore.Entry> items = HistoryStore.recent(this, 100);
        if (items.isEmpty()) {
            LinearLayout card = Ui.card(this);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(Ui.dp(this, 24), Ui.dp(this, 30), Ui.dp(this, 24), Ui.dp(this, 26));
            ImageView art = new ImageView(this);
            art.setImageResource(R.drawable.ic_launcher_art);
            art.setScaleType(ImageView.ScaleType.FIT_CENTER);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(Ui.dp(this, 76), Ui.dp(this, 76));
            alp.setMargins(0, 0, 0, Ui.dp(this, 14));
            card.addView(art, alp);
            TextView t = Ui.text(this, "还没有收到消息", 17, Ui.TEXT, true);
            t.setGravity(Gravity.CENTER);
            card.addView(t);
            TextView h = Ui.text(this, "收到的推送与定时提醒会显示在这里。\n点右下角蓝色 + 可直接输入一句话创建安排。", 13, Ui.SUB, false);
            h.setGravity(Gravity.CENTER);
            h.setLineSpacing(0f, 1.4f);
            h.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 18));
            card.addView(h);
            listContainer.addView(card, itemLp(4));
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
            row.addView(Ui.text(this, Ui.shortTime(e.ts), 12, Ui.SUB, false));
            card.addView(row);

            TextView preview = Ui.text(this, e.body == null ? "" : e.body, 14, 0xFF4B5565, false);
            preview.setMaxLines(2);
            preview.setEllipsize(TextUtils.TruncateAt.END);
            preview.setLineSpacing(0f, 1.25f);
            preview.setPadding(0, Ui.dp(this, 7), 0, 0);
            card.addView(preview);

            TextView meta = Ui.text(this, "频道 " + (e.channel == null ? "default" : e.channel)
                + (e.seq > 0 ? "  ·  #" + e.seq : "  ·  本机测试"), 11, 0xFF98A1B3, false);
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
            listContainer.addView(card, itemLp(12));
        }
    }

    private LinearLayout.LayoutParams itemLp(int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, Ui.dp(this, bottomDp));
        return lp;
    }

    private void requestNotifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);
        }
    }
}

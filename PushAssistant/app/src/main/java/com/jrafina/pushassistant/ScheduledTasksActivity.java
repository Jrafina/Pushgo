package com.jrafina.pushassistant;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dedicated "已安排" screen opened from the left drawer menu item "已安排". */
@SuppressLint("SetTextI18n")
public class ScheduledTasksActivity extends Activity {
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;
    private LinearLayout listContainer;
    private TextView tabPending, tabAll, tvFetchStatus;
    private boolean showAllTasks = false;
    private boolean receiverRegistered = false;

    private final android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent != null && StateBus.ACTION_TASKS.equals(intent.getAction())) {
                scheduleFetch(500L);
            }
        }
    };
    private final Runnable fetchRunnable = () -> fetchFromServer(false);
    private final Runnable renderRunnable = this::renderList;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "scheduled-list-http");
            t.setDaemon(true);
            return t;
        });
        buildUi();
        renderList();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
        fetchFromServer(false);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter(StateBus.ACTION_TASKS);
            Compat.registerInternalReceiver(this, receiver, f);
            receiverRegistered = true;
        }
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

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(0, Ui.dp(this, 10), 0, 0);
        setContentView(root);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 14), Ui.dp(this, 6));
        bar.addView(Ui.iconButton(this, R.drawable.ic_back_arrow, "返回", v -> finish()));
        TextView title = Ui.text(this, "已安排", 23, Ui.TEXT, true);
        title.setPadding(Ui.dp(this, 6), 0, 0, 0);
        bar.addView(title, Ui.wrapWeight(this, 1f, 8));
        TextView add = Ui.text(this, "新建", 13, Ui.ACCENT, true);
        add.setGravity(Gravity.CENTER);
        add.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
        add.setOnClickListener(v -> startActivity(new Intent(this, CreateTaskActivity.class)));
        bar.addView(add);
        TextView refresh = Ui.text(this, "刷新", 13, Ui.ACCENT, true);
        refresh.setGravity(Gravity.CENTER);
        refresh.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8));
        refresh.setOnClickListener(v -> fetchFromServer(true));
        bar.addView(refresh);
        root.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        tabs.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4));
        tabPending = tabText("待推送");
        tabPending.setOnClickListener(v -> { showAllTasks = false; renderList(); });
        tabs.addView(tabPending, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tabAll = tabText("全部");
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        alp.setMargins(Ui.dp(this, 8), 0, 0, 0);
        tabAll.setOnClickListener(v -> { showAllTasks = true; renderList(); });
        tabs.addView(tabAll, alp);
        root.addView(tabs, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        tvFetchStatus = Ui.text(this, "", 11, Ui.SUB, false);
        tvFetchStatus.setPadding(Ui.dp(this, 18), Ui.dp(this, 2), Ui.dp(this, 18), Ui.dp(this, 4));
        root.addView(tvFetchStatus, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 32));
        sv.addView(listContainer, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private TextView tabText(String s) {
        TextView t = Ui.text(this, s, 13, Ui.SUB, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        return t;
    }

    private void renderList() {
        List<ScheduledTask> all = TaskApi.cached(this);
        int pendingCount = 0;
        List<ScheduledTask> shown = new ArrayList<>();
        for (ScheduledTask t : all) {
            if ("pending".equals(t.status)) pendingCount++;
            if (showAllTasks || "pending".equals(t.status)) {
                if (shown.size() < 120) shown.add(t);
            }
        }
        tabPending.setText("待推送 (" + pendingCount + ")");
        tabPending.setBackground(Ui.round(this, showAllTasks ? 0xFFF0F2F6 : Ui.SOFT_BLUE, 10, 0));
        tabPending.setTextColor(showAllTasks ? Ui.SUB : Ui.ACCENT);
        tabAll.setBackground(Ui.round(this, showAllTasks ? Ui.SOFT_BLUE : 0xFFF0F2F6, 10, 0));
        tabAll.setTextColor(showAllTasks ? Ui.ACCENT : Ui.SUB);

        listContainer.removeAllViews();
        if (shown.isEmpty()) {
            LinearLayout card = Ui.card(this);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setPadding(Ui.dp(this, 24), Ui.dp(this, 30), Ui.dp(this, 24), Ui.dp(this, 26));
            android.widget.ImageView art = new android.widget.ImageView(this);
            art.setImageResource(R.drawable.ic_launcher_art);
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(Ui.dp(this, 76), Ui.dp(this, 76));
            alp.setMargins(0, 0, 0, Ui.dp(this, 14));
            card.addView(art, alp);
            TextView t = Ui.text(this, showAllTasks ? "还没有定时安排记录" : "暂无待推送的安排", 17, Ui.TEXT, true);
            card.addView(t);
            TextView h = Ui.text(this, "在首页点右下角蓝色 + 输入一句话（例如“一分钟之后提醒我喝水”），AI 会自动解析并添加到这里。", 13, Ui.SUB, false);
            h.setGravity(Gravity.CENTER);
            h.setLineSpacing(0f, 1.4f);
            h.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 18));
            card.addView(h);
            Button b = Ui.button(this, "新建一个安排", true);
            b.setOnClickListener(v -> startActivity(new Intent(this, CreateTaskActivity.class)));
            card.addView(b);
            listContainer.addView(card, cardLp());
            return;
        }

        for (ScheduledTask task : shown) listContainer.addView(taskCard(task), cardLp());
    }

    private LinearLayout taskCard(ScheduledTask t) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 14));
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(0x141F65F5), Ui.round(this, Color.WHITE, 16, 0xFFE8EDF5), null));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, t.title.isEmpty() ? "定时提醒" : t.title, 16, Ui.TEXT, true);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(title, Ui.wrapWeight(this, 1f, 10));
        TextView badge;
        if ("sent".equals(t.status)) {
            badge = pill("已推送", 0xFFE9F8EF, Ui.GREEN);
        } else if ("cancelled".equals(t.status)) {
            badge = pill("已取消", 0xFFF0F2F6, Ui.SUB);
        } else {
            badge = pill("待推送", 0xFFEAF1FF, Ui.ACCENT);
        }
        head.addView(badge);
        card.addView(head);

        TextView body = Ui.text(this, t.body, 14, 0xFF4B5565, false);
        body.setMaxLines(3);
        body.setEllipsize(TextUtils.TruncateAt.END);
        body.setPadding(0, Ui.dp(this, 8), 0, 0);
        card.addView(body);

        long localRun = Prefs.toLocalEpoch(this, t.runAt);
        TextView time = Ui.text(this, "推送时间：" + Ui.fullTime(localRun), 13, Ui.ACCENT, true);
        time.setBackground(Ui.round(this, 0xFFF5F8FF, 10, 0));
        time.setPadding(Ui.dp(this, 12), Ui.dp(this, 9), Ui.dp(this, 12), Ui.dp(this, 9));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(0, Ui.dp(this, 12), 0, 0);
        card.addView(time, tlp);

        if ("pending".equals(t.status)) {
            LinearLayout foot = new LinearLayout(this);
            foot.setOrientation(LinearLayout.HORIZONTAL);
            foot.setGravity(Gravity.CENTER_VERTICAL);
            foot.setPadding(0, Ui.dp(this, 12), 0, 0);
            TextView hint = Ui.text(this, "由远端服务器定时推送", 11, Ui.SUB, false);
            foot.addView(hint, Ui.wrapWeight(this, 1f, 8));
            Button cancel = Ui.outlineButton(this, "取消任务", Ui.RED);
            cancel.setTextSize(13);
            cancel.setMinimumHeight(Ui.dp(this, 38));
            cancel.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
            cancel.setOnClickListener(v -> confirmCancel(t));
            foot.addView(cancel);
            card.addView(foot);
        }
        card.setOnClickListener(v -> showDetail(t));
        return card;
    }

    private TextView pill(String text, int bg, int fg) {
        TextView v = Ui.text(this, text, 11, fg, true);
        v.setBackground(Ui.round(this, bg, 8, 0));
        v.setPadding(Ui.dp(this, 9), Ui.dp(this, 4), Ui.dp(this, 9), Ui.dp(this, 4));
        return v;
    }

    private LinearLayout.LayoutParams cardLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, Ui.dp(this, 12));
        return lp;
    }

    private void confirmCancel(ScheduledTask t) {
        new AlertDialog.Builder(this)
            .setTitle("取消这个安排？")
            .setMessage(t.title + "\n原定时间：" + Ui.fullTime(Prefs.toLocalEpoch(this, t.runAt)))
            .setPositiveButton("取消推送", (d, w) -> doCancel(t))
            .setNegativeButton("保留", null).show();
    }

    private void doCancel(ScheduledTask t) {
        ioExecutor.execute(() -> {
            try {
                TaskApi.cancel(this, t.id);
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    Ui.toast(this, "已取消");
                    renderList();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> Ui.toast(this, "取消失败：" + e.getMessage()));
            }
        });
    }

    private void showDetail(ScheduledTask t) {
        String st = "pending".equals(t.status) ? "待推送" : ("sent".equals(t.status) ? "已推送" : "已取消");
        String msg = "状态：" + st + "\n推送时间：" + Ui.fullTime(Prefs.toLocalEpoch(this, t.runAt)) + "\n\n" + t.body;
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(t.title).setMessage(msg).setNegativeButton("关闭", null);
        if ("pending".equals(t.status)) b.setPositiveButton("取消推送", (d, w) -> doCancel(t));
        else b.setPositiveButton("删除记录", (d, w) -> deleteRecord(t));
        b.show();
    }

    private void deleteRecord(ScheduledTask t) {
        ioExecutor.execute(() -> {
            try {
                TaskApi.deleteRecord(this, t.id);
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    Ui.toast(this, "记录已删除");
                    renderList();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> Ui.toast(this, "删除失败：" + e.getMessage()));
            }
        });
    }

    private void scheduleFetch(long delay) {
        mainHandler.removeCallbacks(fetchRunnable);
        mainHandler.postDelayed(fetchRunnable, delay);
    }

    private void fetchFromServer(boolean manual) {
        if (Prefs.getToken(this).isEmpty()) {
            tvFetchStatus.setText("请先在设置中填写推送服务器的 Token");
            return;
        }
        tvFetchStatus.setText("正在同步服务器数据…");
        ioExecutor.execute(() -> {
            try {
                TaskApi.fetchFromServer(this);
                mainHandler.post(() -> {
                    tvFetchStatus.setText("数据已与服务器同步");
                    renderList();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    tvFetchStatus.setText("同步失败（显示本机缓存）：" + e.getMessage());
                    renderList();
                    if (manual) Ui.toast(this, "刷新失败：" + e.getMessage());
                });
            }
        });
    }
}

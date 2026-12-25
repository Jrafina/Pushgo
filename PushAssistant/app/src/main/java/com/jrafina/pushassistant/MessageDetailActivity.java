package com.jrafina.pushassistant;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MessageDetailActivity extends Activity {
    private long seq;
    private String title = "";
    private String body = "";
    private String channel = "";
    private long ts;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        loadData(getIntent());
        buildUi();
    }

    private void loadData(Intent in) {
        seq = in.getLongExtra("seq", -1L);
        HistoryStore.Entry e = HistoryStore.findBySeq(this, seq);
        if (e != null) {
            title = e.title;
            body = e.body;
            channel = e.channel;
            ts = e.ts;
        } else {
            title = in.getStringExtra("title");
            body = in.getStringExtra("body");
            ts = in.getLongExtra("ts", System.currentTimeMillis());
            channel = getString(R.string.app_name);
            if (title == null || title.isEmpty()) title = "消息详情";
            if (body == null) body = "";
        }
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
        bar.setPadding(0, 0, 0, Ui.dp(this, 14));
        bar.addView(Ui.iconButton(this, R.drawable.ic_back_arrow, "返回", v -> finish()));
        TextView h = Ui.text(this, "消息详情", 22, Ui.TEXT, true);
        h.setPadding(Ui.dp(this, 6), 0, 0, 0);
        bar.addView(h);
        root.addView(bar);

        LinearLayout card = Ui.card(this);
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 22), Ui.dp(this, 20), Ui.dp(this, 20));
        TextView tag = Ui.text(this, "频道 " + (channel == null || channel.isEmpty() ? "default" : channel), 12, Ui.ACCENT, true);
        tag.setBackground(Ui.round(this, Ui.SOFT_BLUE, 8, 0));
        tag.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
        card.addView(tag, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView t = Ui.text(this, title == null || title.isEmpty() ? "消息提醒" : title, 22, Ui.TEXT, true);
        t.setLineSpacing(0f, 1.3f);
        t.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 8));
        card.addView(t);

        String timeStr = ts > 0 ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(new Date(ts)) : "";
        TextView meta = Ui.text(this, timeStr + (seq > 0 ? "   ·   #" + seq : ""), 12, Ui.SUB, false);
        meta.setPadding(0, 0, 0, Ui.dp(this, 16));
        card.addView(meta);
        card.addView(Ui.divider(this));

        TextView content = Ui.text(this, body == null || body.isEmpty() ? "（无正文）" : body, 17, Ui.TEXT, false);
        content.setLineSpacing(0f, 1.38f);
        content.setTextIsSelectable(true);
        content.setPadding(0, Ui.dp(this, 18), 0, Ui.dp(this, 6));
        card.addView(content);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, Ui.dp(this, 18), 0, 0);
        Button copy = Ui.button(this, "复制内容", true);
        copy.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("message", title + "\n" + body));
            Ui.toast(this, "已复制到剪贴板");
        });
        actions.addView(copy, Ui.btnWeight(this, 8));
        Button share = Ui.button(this, "分享", false);
        share.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, title);
            send.putExtra(Intent.EXTRA_TEXT, (title != null ? title + "\n\n" : "") + body);
            startActivity(Intent.createChooser(send, "分享消息"));
        });
        actions.addView(share, Ui.btnWeight(this, 0));
        card.addView(actions);

        if (seq > 0 && HistoryStore.findBySeq(this, seq) != null) {
            Button del = Ui.outlineButton(this, "删除这条本地记录", Ui.RED);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, Ui.dp(this, 12), 0, 0);
            del.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("删除这条本地消息？")
                .setMessage("只从本机历史中删除，不影响服务器上的其他记录。")
                .setPositiveButton("删除", (d, w) -> {
                    HistoryStore.removeBySeq(this, seq);
                    Ui.toast(this, "已删除");
                    finish();
                })
                .setNegativeButton("取消", null).show());
            card.addView(del, lp);
        }
        root.addView(card, Ui.cardLp(this));
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
    }
}

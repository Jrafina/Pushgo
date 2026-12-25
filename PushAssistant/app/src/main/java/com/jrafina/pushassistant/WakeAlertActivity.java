package com.jrafina.pushassistant;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

@android.annotation.SuppressLint("SetTextI18n")
public class WakeAlertActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);

        int pad = dp(22);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView tag = new TextView(this);
        tag.setText("Pushgo · 锁屏提醒");
        tag.setTextSize(14);
        tag.setTextColor(0xFF1F65F5);
        root.addView(tag);

        String title = getIntent().getStringExtra("title");
        String body = getIntent().getStringExtra("body");
        TextView t = new TextView(this);
        t.setText(title == null || title.isEmpty() ? "消息提醒" : title);
        t.setTextSize(22);
        t.setTextColor(0xFF1A1D24);
        t.setPadding(0, dp(16), 0, dp(8));
        root.addView(t);

        TextView b = new TextView(this);
        b.setText(body == null ? "" : body);
        b.setTextSize(16);
        b.setTextColor(0xFF333A47);
        b.setPadding(0, 0, 0, dp(24));
        root.addView(b);

        Button open = new Button(this);
        open.setText("打开Pushgo");
        open.setOnClickListener(v -> {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(i);
            finish();
        });
        root.addView(open);

        Button close = new Button(this);
        close.setText("知道了（不解锁屏幕）");
        close.setOnClickListener(v -> finish());
        root.addView(close);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}

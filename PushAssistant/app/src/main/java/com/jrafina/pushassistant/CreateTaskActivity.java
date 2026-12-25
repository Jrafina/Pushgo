package com.jrafina.pushassistant;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jrafina.pushassistant.net.AiClient;

import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Minimal AI flow: auto-popup keyboard -> ONE top input box -> Enter -> AI parse -> server scheduled task. */
@SuppressLint("SetTextI18n")
public class CreateTaskActivity extends Activity {
    private EditText etSentence;
    private ProgressBar progressBar;
    private TextView tvStatus, tvResult;
    private LinearLayout aiSettingLink;
    private boolean parsing = false;
    private boolean destroyed = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ai-reminder-parse");
            t.setDaemon(true);
            return t;
        });
        buildUi();
        etSentence.requestFocus();
        mainHandler.postDelayed(this::showKeyboard, 150L);
        mainHandler.postDelayed(this::showKeyboard, 450L);
    }

    private void showKeyboard() {
        if (destroyed || parsing || etSentence == null) return;
        etSentence.requestFocus();
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(etSentence, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) {}
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && etSentence != null) imm.hideSoftInputFromWindow(etSentence.getWindowToken(), 0);
        } catch (Throwable ignored) {}
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        if (ioExecutor != null) ioExecutor.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 40));
        sv.addView(root);
        setContentView(sv);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, 0, 0, Ui.dp(this, 16));
        bar.addView(Ui.iconButton(this, R.drawable.ic_back_arrow, "返回", v -> finish()));
        TextView title = Ui.text(this, "新建安排", 22, Ui.TEXT, true);
        title.setPadding(Ui.dp(this, 6), 0, 0, 0);
        bar.addView(title, Ui.wrapWeight(this, 1f, 8));
        TextView aiTag = Ui.text(this, "AI 解析", 12, Ui.ACCENT, true);
        aiTag.setBackground(Ui.round(this, Ui.SOFT_BLUE, 10, 0));
        aiTag.setPadding(Ui.dp(this, 10), Ui.dp(this, 5), Ui.dp(this, 10), Ui.dp(this, 5));
        bar.addView(aiTag);
        root.addView(bar);

        // The ONLY input box at the top of the page.
        etSentence = new EditText(this);
        etSentence.setHint("输入一句话，例如：一分钟之后提醒我喝水");
        etSentence.setTextSize(18);
        etSentence.setTextColor(Ui.TEXT);
        etSentence.setHintTextColor(0xFF98A2B8);
        etSentence.setGravity(Gravity.TOP | Gravity.START);
        etSentence.setMinLines(2);
        etSentence.setMaxLines(4);
        etSentence.setMinHeight(Ui.dp(this, 108));
        etSentence.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        etSentence.setImeOptions(EditorInfo.IME_ACTION_GO);
        etSentence.setImeActionLabel("AI解析", EditorInfo.IME_ACTION_GO);
        etSentence.setPadding(Ui.dp(this, 18), Ui.dp(this, 16), Ui.dp(this, 18), Ui.dp(this, 16));
        etSentence.setBackground(Ui.round(this, Color.WHITE, 16, 0xFF9DBBF9));
        etSentence.setOnEditorActionListener((v, actionId, event) -> {
            submitOnce();
            return true;
        });
        etSentence.setOnKeyListener((v, keyCode, event) -> {
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) submitOnce();
                return true; // Enter always means submit to AI, never insert a newline.
            }
            return false;
        });
        root.addView(etSentence, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 22), Ui.dp(this, 4), 0);
        progressBar = new ProgressBar(this);
        progressBar.setIndeterminateTintList(ColorStateList.valueOf(Ui.ACCENT));
        progressBar.setVisibility(ProgressBar.GONE);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(Ui.dp(this, 22), Ui.dp(this, 22));
        pLp.setMargins(0, 0, Ui.dp(this, 10), 0);
        statusRow.addView(progressBar, pLp);
        tvStatus = Ui.text(this, "输入后点击键盘回车，AI 会自动解析并添加到服务器", 13, Ui.SUB, false);
        tvStatus.setLineSpacing(0f, 1.3f);
        statusRow.addView(tvStatus, Ui.wrapWeight(this, 1f, 0));
        root.addView(statusRow);

        tvResult = Ui.text(this, "", 15, Ui.GREEN, true);
        tvResult.setLineSpacing(0f, 1.4f);
        tvResult.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 14));
        tvResult.setBackground(Ui.round(this, 0xFFEAF8F0, 14, 0xFFC5EBD3));
        tvResult.setVisibility(View.GONE);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.setMargins(0, Ui.dp(this, 18), 0, 0);
        root.addView(tvResult, rLp);

        aiSettingLink = new LinearLayout(this);
        aiSettingLink.setGravity(Gravity.CENTER);
        aiSettingLink.setPadding(Ui.dp(this, 16), Ui.dp(this, 24), Ui.dp(this, 16), Ui.dp(this, 16));
        TextView linkText = Ui.text(this, "AI 解析服务设置（Base URL / API Key / 模型）", 12, Ui.ACCENT, false);
        aiSettingLink.addView(linkText);
        aiSettingLink.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        root.addView(aiSettingLink);
    }

    private void submitOnce() {
        if (parsing || destroyed) return;
        String sentence = etSentence.getText().toString().trim();
        if (sentence.isEmpty()) { Ui.toast(this, "请先输入一句提醒内容"); return; }
        if (!Prefs.isAiConfigured(this)) {
            hideKeyboard();
            new AlertDialog.Builder(this)
                .setTitle("请先配置 AI 解析服务")
                .setMessage("需要在「设置」中填写 AI Base URL 和 API Key，并点击「查询模型」选择一个模型，才能使用一句话自动解析。\n\n配置好后返回本页，你刚才输入的话会保留，直接点回车即可。")
                .setPositiveButton("去设置", (d, w) -> startActivity(new Intent(this, SettingsActivity.class)))
                .setNegativeButton("取消", null).show();
            return;
        }

        final String baseUrl = Prefs.getAiBaseUrl(this);
        final String apiKey = Prefs.getAiApiKey(this);
        final String model = Prefs.getAiModel(this);
        parsing = true;
        etSentence.setEnabled(false);
        progressBar.setVisibility(ProgressBar.VISIBLE);
        tvStatus.setText("AI（" + model + "）正在理解时间、标题与内容…");
        tvStatus.setTextColor(Ui.SUB);
        tvResult.setVisibility(View.GONE);
        hideKeyboard();

        ioExecutor.execute(() -> {
            try {
                final AiClient.ParsedReminder parsed = AiClient.parseReminder(
                    sentence, baseUrl, apiKey, model, TimeZone.getDefault());
                if (destroyed) return; // User pressed Back: do not silently schedule an unwanted task.
                mainHandler.post(() -> {
                    if (!destroyed) tvStatus.setText("解析完成，正在保存到远端服务器…");
                });
                // TaskApi.create persists on the remote server with clock-offset compensation (never local alarms).
                TaskApi.create(this, parsed.title, parsed.body, parsed.runAtLocalMs);
                mainHandler.post(() -> {
                    if (destroyed) return;
                    parsing = false;
                    etSentence.setEnabled(true); // Stay on page: user can continue typing another or press Back.
                    progressBar.setVisibility(View.GONE);
                    tvStatus.setText("已添加成功，由服务器到点推送（可继续输入下一条，或点左上角返回）");
                    tvStatus.setTextColor(Ui.GREEN);
                    tvResult.setText("✓ " + parsed.title + "\n" + parsed.body + "\n推送时间：" + parsed.formattedTime);
                    tvResult.setVisibility(View.VISIBLE);
                    Ui.toast(this, "已安排成功：" + parsed.formattedTime);
                });
            } catch (final Throwable e) {
                mainHandler.post(() -> {
                    if (destroyed) return;
                    parsing = false;
                    etSentence.setEnabled(true);
                    progressBar.setVisibility(View.GONE);
                    String msg = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
                    tvStatus.setText("解析/保存失败，可修改后再次回车重试");
                    tvStatus.setTextColor(Ui.RED);
                    etSentence.requestFocus();
                    new AlertDialog.Builder(this)
                        .setTitle("AI 自动添加失败")
                        .setMessage(msg + "\n\n提示：你刚才输入的内容已保留，没有创建任何本地定时。")
                        .setPositiveButton("重试", (d, w) -> submitOnce())
                        .setNegativeButton("修改输入", null)
                        .setNeutralButton("AI 设置", (d, w) -> startActivity(new Intent(this, SettingsActivity.class)))
                        .show();
                });
            }
        });
    }
}

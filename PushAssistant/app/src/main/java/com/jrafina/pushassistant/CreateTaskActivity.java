package com.jrafina.pushassistant;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Calendar;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Form for 1. push time, 2. title, 3. content — saved to the remote server, never locally timed. */
@SuppressLint("SetTextI18n")
public class CreateTaskActivity extends Activity {
    private EditText etTitle, etBody;
    private TextView tvRunAt;
    private Button btnSave;
    private long selectedRunAt;
    private boolean saving = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService ioExecutor;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Ui.excludeFromRecents(this);
        ioExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "create-task-http");
            t.setDaemon(true);
            return t;
        });
        Calendar def = Calendar.getInstance();
        def.add(Calendar.MINUTE, 10);
        def.set(Calendar.SECOND, 0);
        def.set(Calendar.MILLISECOND, 0);
        selectedRunAt = def.getTimeInMillis();
        buildUi();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.excludeFromRecents(this);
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
        bar.setPadding(0, 0, 0, Ui.dp(this, 14));
        bar.addView(Ui.iconButton(this, R.drawable.ic_back_arrow, "返回", v -> finish()));
        TextView h = Ui.text(this, "新建定时推送", 22, Ui.TEXT, true);
        h.setPadding(Ui.dp(this, 6), 0, 0, 0);
        bar.addView(h);
        root.addView(bar);

        LinearLayout card = Ui.card(this);
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 22));

        TextView intro = Ui.text(this, "设定后由服务器定时执行，不在本机定时", 13, Ui.ACCENT, true);
        intro.setBackground(Ui.round(this, Ui.SOFT_BLUE, 8, 0));
        intro.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8));
        card.addView(intro, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView timeLabel = label("推送时间");
        timeLabel.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 8));
        card.addView(timeLabel);
        LinearLayout timeBox = new LinearLayout(this);
        timeBox.setOrientation(LinearLayout.HORIZONTAL);
        timeBox.setGravity(Gravity.CENTER_VERTICAL);
        timeBox.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        timeBox.setBackground(Ui.round(this, 0xFFF7F8FC, 12, 0xFFD6E2FA));
        timeBox.setMinimumHeight(Ui.dp(this, 56));
        ImageView clock = new ImageView(this);
        clock.setImageResource(R.drawable.ic_schedule_clock);
        timeBox.addView(clock, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        tvRunAt = Ui.text(this, Ui.fullTime(selectedRunAt), 17, Ui.TEXT, true);
        tvRunAt.setPadding(Ui.dp(this, 12), 0, 0, 0);
        timeBox.addView(tvRunAt, Ui.wrapWeight(this, 1f, 8));
        timeBox.addView(Ui.text(this, "修改", 13, Ui.ACCENT, true));
        timeBox.setOnClickListener(v -> pickDateTime());
        card.addView(timeBox, fullWrap());

        TextView quickLabel = label("快捷时间");
        quickLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        card.addView(quickLabel);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        addChip(chips, "1分钟后", 1, 8);
        addChip(chips, "5分钟后", 5, 8);
        addChip(chips, "30分钟后", 30, 0);
        card.addView(chips, fullWrap());

        TextView titleLabel = label("推送标题");
        titleLabel.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 8));
        card.addView(titleLabel);
        etTitle = new EditText(this);
        etTitle.setHint("例如：喝水提醒");
        etTitle.setTextSize(15);
        etTitle.setTextColor(Ui.TEXT);
        etTitle.setHintTextColor(0xFFA2AABD);
        etTitle.setSingleLine(true);
        etTitle.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        etTitle.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        styleInput(etTitle);
        card.addView(etTitle, fullWrap());

        TextView bodyLabel = label("推送内容");
        bodyLabel.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 8));
        card.addView(bodyLabel);
        etBody = new EditText(this);
        etBody.setHint("例如：记得起身倒一杯温水");
        etBody.setTextSize(15);
        etBody.setTextColor(Ui.TEXT);
        etBody.setHintTextColor(0xFFA2AABD);
        etBody.setGravity(Gravity.TOP | Gravity.START);
        etBody.setMinLines(3);
        etBody.setMaxLines(8);
        etBody.setMinHeight(Ui.dp(this, 112));
        etBody.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        styleInput(etBody);
        card.addView(etBody, fullWrap());

        TextView tzNote = label("当前时区：" + TimeZone.getDefault().getID()
            + "。服务器按绝对时间执行；若到点时手机断网，消息会留在服务器，手机恢复联网后自动补收提醒。");
        tzNote.setTextSize(12);
        tzNote.setTextColor(Ui.SUB);
        tzNote.setLineSpacing(0f, 1.35f);
        tzNote.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 6));
        card.addView(tzNote);

        btnSave = Ui.button(this, "保存到服务器并定时", true);
        btnSave.setTextSize(15);
        btnSave.setOnClickListener(v -> saveToServer());
        card.addView(btnSave, fullWrapTop(12));

        root.addView(card, Ui.cardLp(this));
    }

    private TextView label(String s) {
        return Ui.text(this, s, 14, Ui.TEXT, true);
    }

    private void styleInput(EditText e) {
        e.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 12));
        e.setBackground(Ui.round(this, 0xFFF7F8FC, 12, 0xFFDDE4EF));
    }

    private LinearLayout.LayoutParams fullWrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams fullWrapTop(int topDp) {
        LinearLayout.LayoutParams lp = fullWrap();
        lp.setMargins(0, Ui.dp(this, topDp), 0, 0);
        return lp;
    }

    private void addChip(LinearLayout row, String text, int minutes, int rightMargin) {
        Button b = Ui.button(this, text, false);
        b.setTextSize(13);
        b.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        b.setOnClickListener(v -> setQuickMinutes(minutes));
        row.addView(b, Ui.btnWeight(this, rightMargin));
    }

    private void setQuickMinutes(int mins) {
        Calendar c = Calendar.getInstance();
        c.add(Calendar.MINUTE, mins);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        selectedRunAt = c.getTimeInMillis();
        updateTimeText();
    }

    private void updateTimeText() {
        tvRunAt.setText(Ui.fullTime(selectedRunAt));
    }

    private void pickDateTime() {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(selectedRunAt);
        DatePickerDialog dp = new DatePickerDialog(this, (view, year, month, dayOfMonth) -> {
            c.set(Calendar.YEAR, year);
            c.set(Calendar.MONTH, month);
            c.set(Calendar.DAY_OF_MONTH, dayOfMonth);
            new TimePickerDialog(this, (tv, hourOfDay, minute) -> {
                c.set(Calendar.HOUR_OF_DAY, hourOfDay);
                c.set(Calendar.MINUTE, minute);
                c.set(Calendar.SECOND, 0);
                c.set(Calendar.MILLISECOND, 0);
                selectedRunAt = c.getTimeInMillis();
                updateTimeText();
            }, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), true).show();
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH));
        dp.getDatePicker().setMinDate(System.currentTimeMillis() - 24L * 3600_000L);
        dp.show();
    }

    private void saveToServer() {
        if (saving) return;
        String title = etTitle.getText().toString().trim();
        String body = etBody.getText().toString().trim();
        if (title.isEmpty()) { Ui.toast(this, "请填写推送标题"); etTitle.requestFocus(); return; }
        if (body.isEmpty()) { Ui.toast(this, "请填写推送内容"); etBody.requestFocus(); return; }
        if (selectedRunAt < System.currentTimeMillis() - 30_000L) {
            Ui.toast(this, "推送时间不能早于当前时间，请重新选择或点快捷时间");
            return;
        }

        saving = true;
        btnSave.setEnabled(false);
        btnSave.setText("正在保存到服务器…");
        long runAt = selectedRunAt;
        ioExecutor.execute(() -> {
            try {
                ScheduledTask t = TaskApi.create(this, title, body, runAt);
                mainHandler.post(() -> {
                    Ui.toast(this, "已保存到服务器 · 在左上角菜单「已安排」可查看");
                    setResult(RESULT_OK);
                    finish();
                });
            } catch (Throwable e) {
                mainHandler.post(() -> {
                    saving = false;
                    btnSave.setEnabled(true);
                    btnSave.setText("保存到服务器并定时");
                    new AlertDialog.Builder(this)
                        .setTitle("保存到服务器失败")
                        .setMessage(e.getMessage() + "\n\n提示：任务不会在本机本地定时，请确认网络、服务器地址和 Token 正确后重试。")
                        .setPositiveButton("知道了", null).show();
                });
            }
        });
    }
}

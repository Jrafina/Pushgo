package com.jrafina.pushassistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.lang.reflect.Method;

public final class NotificationHelper {
    public static final String CHANNEL_STATUS = "push_status_v1";
    public static final String CHANNEL_ALERT = "push_alert_v1";
    public static final String CHANNEL_SILENT = "push_silent_v1";
    public static final int FOREGROUND_ID = 1001;

    private static volatile Bitmap sLargeIcon;

    private NotificationHelper() {}

    public static void createChannels(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel status = new NotificationChannel(CHANNEL_STATUS,
            c.getString(R.string.channel_status_name), NotificationManager.IMPORTANCE_LOW);
        status.setDescription("常驻连接状态（无声音）");
        status.setShowBadge(false);
        status.enableVibration(false);
        status.setSound(null, null);
        status.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(status);

        Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();
        NotificationChannel alert = new NotificationChannel(CHANNEL_ALERT,
            c.getString(R.string.channel_alert_name), NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("收到推送时响铃并振动");
        alert.setSound(sound, attrs);
        alert.enableVibration(true);
        alert.setVibrationPattern(new long[]{0, 220, 120, 360});
        alert.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(alert);

        NotificationChannel silent = new NotificationChannel(CHANNEL_SILENT,
            c.getString(R.string.channel_silent_name), NotificationManager.IMPORTANCE_HIGH);
        silent.setDescription("弹出提醒但静音");
        silent.setSound(null, null);
        silent.enableVibration(false);
        silent.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(silent);
    }

    public static Notification buildForeground(Context c, String statusText) {
        Intent open = new Intent(c, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(c, 1, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(c, PushService.class).setAction(PushService.ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(c, 2, stop,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(c, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_push)
            .setContentTitle("Pushgo")
            .setContentText(statusText)
            .setStyle(new Notification.BigTextStyle().bigText(statusText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setColor(Color.parseColor("#1F65F5"))
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(0, "停止服务", stopPi).build())
            .build();
    }

    public static boolean notifyMessage(Context c, long seq, String title, String body, long ts, String priority) {
        boolean sound = Prefs.isSound(c);
        boolean normal = "normal".equalsIgnoreCase(priority);
        String channel = sound ? CHANNEL_ALERT : CHANNEL_SILENT;
        int visibility = Prefs.isLockscreenContent(c) ? Notification.VISIBILITY_PUBLIC : Notification.VISIBILITY_PRIVATE;

        Intent open = new Intent(c, MainActivity.class)
            .setAction("com.jrafina.pushassistant.OPEN_MESSAGE")
            .putExtra("seq", seq)
            .putExtra("title", title)
            .putExtra("body", body)
            .putExtra("ts", ts)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int notificationId = Prefs.nextNotificationId(c);
        PendingIntent openPi = PendingIntent.getActivity(c, notificationId, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(c, channel)
            .setSmallIcon(R.drawable.ic_stat_push)
            .setContentTitle(title == null || title.isEmpty() ? "消息提醒" : title)
            .setContentText(body)
            .setStyle(new Notification.BigTextStyle().bigText(body).setBigContentTitle(title))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(normal && sound ? Notification.PRIORITY_DEFAULT : Notification.PRIORITY_HIGH)
            .setVisibility(visibility)
            .setColor(Color.parseColor("#1F65F5"))
            .setContentIntent(openPi)
            .setShowWhen(true);
        Bitmap large = sLargeIcon;
        if (large == null) {
            try {
                Bitmap raw = BitmapFactory.decodeResource(c.getResources(), R.drawable.ic_launcher_art);
                if (raw != null) {
                    large = Bitmap.createScaledBitmap(raw, 128, 128, true);
                    sLargeIcon = large;
                }
            } catch (Throwable ignored) {}
        }
        if (large != null) b.setLargeIcon(large);
        if (ts > 0) b.setWhen(ts);

        if (Prefs.isFullScreenWake(c) && canUseFullScreenIntent(c)) {
            Intent wake = new Intent(c, WakeAlertActivity.class)
                .putExtra("title", title)
                .putExtra("body", body)
                .putExtra("seq", seq)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent wakePi = PendingIntent.getActivity(c, notificationId + 50000000, wake,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setFullScreenIntent(wakePi, true);
        }

        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            nm.notify(notificationId, b.build());
            return true;
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS denied: message is still saved in local history.
            return false;
        }
    }

    public static boolean canUseFullScreenIntent(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            Method m = NotificationManager.class.getMethod("canUseFullScreenIntent");
            return Boolean.TRUE.equals(m.invoke(nm));
        } catch (Throwable t) {
            return true; // Method absent on older Android versions -> granted.
        }
    }

    public static void notifyLocalTest(Context c) {
        long now = System.currentTimeMillis();
        HistoryStore.Entry e = new HistoryStore.Entry();
        e.seq = 0L;
        e.id = "local-" + now;
        e.title = "本地测试通知";
        e.body = "如果你看到了这条通知，说明通知权限、声音/振动与锁屏显示链路正常。";
        e.channel = "local";
        e.ts = now;
        HistoryStore.addIfAbsent(c, e);
        notifyMessage(c, e.seq, e.title, e.body, e.ts, "high");
        StateBus.messageArrived(c);
    }
}

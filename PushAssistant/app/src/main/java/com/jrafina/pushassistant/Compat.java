package com.jrafina.pushassistant;

import android.app.Notification;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.Build;

public final class Compat {
    private Compat() {}

    public static void startForegroundService(Context c, Intent intent) {
        c.startForegroundService(intent); // minSdk 26 guarantees startForegroundService
    }

    /** Mirrors CMFA's startForegroundCompat: specialUse type on Android 14+. */
    public static void startForeground(Service service, int id, Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                return;
            } catch (RuntimeException ignored) {
                // Some OEM builds reject explicit type when manifest permission state differs; retry default.
            }
        }
        service.startForeground(id, notification);
    }

    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag") // API <33 has no flag overload.
    public static void registerInternalReceiver(Context c, BroadcastReceiver receiver, IntentFilter filter) {
        if (Build.VERSION.SDK_INT >= 33) {
            c.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            c.registerReceiver(receiver, filter);
        }
    }

    public static void sendInternal(Context c, String action) {
        Intent i = new Intent(action);
        i.setPackage(c.getPackageName());
        c.sendBroadcast(i);
    }
}

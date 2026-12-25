package com.jrafina.pushassistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "htc.intent.action.QUICKBOOT_POWERON".equals(action)) {
            if (Prefs.isEnabled(context) && Prefs.isAutoBoot(context)) {
                ServiceController.start(context);
            }
        }
    }
}

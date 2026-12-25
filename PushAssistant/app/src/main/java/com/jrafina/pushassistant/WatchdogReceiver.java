package com.jrafina.pushassistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class WatchdogReceiver extends BroadcastReceiver {
    public static final String ACTION_WATCHDOG = "com.jrafina.pushassistant.action.WATCHDOG";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent != null && ACTION_WATCHDOG.equals(intent.getAction()) && Prefs.isEnabled(context)) {
            ServiceController.start(context);
        }
    }
}

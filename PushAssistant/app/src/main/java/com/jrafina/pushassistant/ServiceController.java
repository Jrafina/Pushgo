package com.jrafina.pushassistant;

import android.content.Context;
import android.content.Intent;

public final class ServiceController {
    private ServiceController() {}

    public static boolean start(Context c) {
        Prefs.setEnabled(c, true);
        Intent i = new Intent(c, PushService.class).setAction(PushService.ACTION_START);
        try {
            Compat.startForegroundService(c, i);
            StateBus.stateChanged(c);
            return true;
        } catch (RuntimeException e) {
            Prefs.setEnabled(c, false);
            RuntimeState.lastError = "系统阻止启动后台服务: " + e.getMessage();
            StateBus.stateChanged(c);
            return false;
        }
    }

    public static void stop(Context c) {
        Prefs.setEnabled(c, false);
        Intent i = new Intent(c, PushService.class).setAction(PushService.ACTION_STOP);
        try {
            if (RuntimeState.serviceRunning) c.startService(i);
            // Service was not running: still notify tile/listeners to clear active state.
        } catch (RuntimeException ignored) {
        }
        StateBus.stateChanged(c);
    }

    public static void applyPreferences(Context c) {
        if (!Prefs.isEnabled(c) || !RuntimeState.serviceRunning) return;
        try {
            c.startService(new Intent(c, PushService.class).setAction(PushService.ACTION_APPLY_PREFS));
        } catch (RuntimeException ignored) {}
    }

    public static void reload(Context c) {
        if (!Prefs.isEnabled(c)) return;
        Intent i = new Intent(c, PushService.class).setAction(PushService.ACTION_RELOAD);
        try { Compat.startForegroundService(c, i); } catch (RuntimeException ignored) {}
    }
}

package com.jrafina.pushassistant;

import android.app.Application;

public class MainApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        NotificationHelper.createChannels(this);
        // Preload stored cursor/device id once; no network or service startup here.
        Prefs.getDeviceId(this);
    }
}

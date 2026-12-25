package com.jrafina.pushassistant;

import android.content.Context;

public final class StateBus {
    public static final String ACTION_STATE = "com.jrafina.pushassistant.STATE_CHANGED";
    public static final String ACTION_MESSAGE = "com.jrafina.pushassistant.NEW_MESSAGE";

    private StateBus() {}

    public static void stateChanged(Context c) {
        Compat.sendInternal(c, ACTION_STATE);
    }

    public static void messageArrived(Context c) {
        Compat.sendInternal(c, ACTION_STATE);
        Compat.sendInternal(c, ACTION_MESSAGE);
    }
}

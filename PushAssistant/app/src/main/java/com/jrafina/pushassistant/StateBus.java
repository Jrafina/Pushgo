package com.jrafina.pushassistant;

import android.content.Context;

public final class StateBus {
    public static final String ACTION_STATE = "com.jrafina.pushassistant.STATE_CHANGED";
    public static final String ACTION_MESSAGE = "com.jrafina.pushassistant.NEW_MESSAGE";
    public static final String ACTION_TASKS = "com.jrafina.pushassistant.TASKS_CHANGED";

    private StateBus() {}

    public static void stateChanged(Context c) {
        Compat.sendInternal(c, ACTION_STATE);
    }

    public static void tasksChanged(Context c) {
        Compat.sendInternal(c, ACTION_TASKS);
    }

    public static void messageArrived(Context c) {
        Compat.sendInternal(c, ACTION_STATE);
        Compat.sendInternal(c, ACTION_MESSAGE);
    }
}

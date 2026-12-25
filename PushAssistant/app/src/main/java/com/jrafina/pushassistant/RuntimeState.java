package com.jrafina.pushassistant;

public final class RuntimeState {
    private RuntimeState() {}

    public static volatile boolean serviceRunning = false;
    public static volatile String state = "STOPPED"; // STOPPED, CONNECTING, CONNECTED, WAITING, NO_NETWORK
    public static volatile String detail = "服务未开启";
    public static volatile String lastError = "";
    public static volatile long lastConnectedAt = 0L;
    public static volatile long lastMessageAt = 0L;
    public static volatile long lastPongAt = 0L;
    public static volatile long sessionMessages = 0L;
}

package com.jrafina.pushassistant;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile like CMFA's TileService:
 * tapping toggles the background service directly (no Activity launch), so nothing is added to recents.
 */
public class PushTileService extends TileService {
    private boolean receiverRegistered = false;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            updateTileState();
        }
    };

    @Override public void onStartListening() {
        super.onStartListening();
        if (!receiverRegistered) {
            IntentFilter f = new IntentFilter();
            f.addAction(StateBus.ACTION_STATE);
            Compat.registerInternalReceiver(this, receiver, f);
            receiverRegistered = true;
        }
        updateTileState();
    }

    @Override public void onStopListening() {
        if (receiverRegistered) {
            try { unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) {}
            receiverRegistered = false;
        }
        super.onStopListening();
    }

    @Override public void onClick() {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (tile.getState() == Tile.STATE_ACTIVE) {
            ServiceController.stop(this);
        } else {
            ServiceController.start(this);
        }
        updateTileState();
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean running = Prefs.isEnabled(this) && PushService.isRunning();
        tile.setState(running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(getString(R.string.tile_label));
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_bell));
        if (Build.VERSION.SDK_INT >= 29) {
            tile.setSubtitle(running ? RuntimeState.state.equals("CONNECTED") ? "已连接" : "运行中" : "已关闭");
        }
        tile.setContentDescription(running ? "Pushgo运行中，点击停止" : "Pushgo已关闭，点击开启");
        try { tile.updateTile(); } catch (Throwable ignored) {}
    }
}

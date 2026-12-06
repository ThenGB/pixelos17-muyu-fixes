package com.muyu.wfdsink;

import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Quick Settings Tile ("Wireless Display") for 1-tap Miracast Receiver toggle & launch.
 */
public final class WfdSinkTileService extends TileService {
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();

    @Override
    public void onStartListening() {
        super.onStartListening();
        refreshTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                this, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            TileService.class.getMethod("startActivityAndCollapse", android.app.PendingIntent.class).invoke(this, pi);
        } catch (Throwable t) {
            try { startActivityAndCollapse(i); } catch (Throwable t2) { startActivity(i); }
        }
    }

    private void setTileSubtitle(Tile tile, String sub) {
        try {
            Tile.class.getMethod("setSubtitle", CharSequence.class).invoke(tile, sub);
        } catch (Throwable ignored) {}
    }

    private void refreshTile() {
        mExec.submit(() -> {
            DaemonClient.Status st = DaemonClient.getStatus();
            Tile tile = getQsTile();
            if (tile == null) return;
            if (st.groupFormed && !st.peerIp.isEmpty()) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setLabel("Wireless Display");
                setTileSubtitle(tile, "Casting: " + (st.peerName.isEmpty() ? "Connected" : st.peerName));
            } else if (st.enabled) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setLabel("Wireless Display");
                setTileSubtitle(tile, st.discoverable ? "Discoverable" : "Starting...");
            } else {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setLabel("Wireless Display");
                setTileSubtitle(tile, "Off");
            }
            tile.updateTile();
        });
    }
}

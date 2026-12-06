package com.muyu.sunshine;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Quick Settings Tile for instant 1-tap Sunshine GameStream Host ON/OFF toggle.
 */
public final class SunshineTileService extends TileService {
    private final ExecutorService mExec = Executors.newSingleThreadExecutor();

    @Override
    public void onStartListening() {
        super.onStartListening();
        mExec.submit(() -> refreshTile(HostClient.getStatus()));
    }

    @Override
    public void onClick() {
        super.onClick();
        mExec.submit(() -> {
            HostClient.Status cur = HostClient.getStatus();
            HostClient.Status next = cur.enabled ? HostClient.stopHost() : HostClient.startHost();
            refreshTile(next);
        });
    }

    private void refreshTile(HostClient.Status st) {
        Tile t = getQsTile();
        if (t == null) return;
        if (!st.daemonReachable) {
            t.setState(Tile.STATE_UNAVAILABLE);
            t.setLabel("Sunshine Host");
        } else if (st.streaming) {
            t.setState(Tile.STATE_ACTIVE);
            t.setLabel("Streaming");
        } else if (st.enabled) {
            t.setState(Tile.STATE_ACTIVE);
            t.setLabel("Sunshine ON");
        } else {
            t.setState(Tile.STATE_INACTIVE);
            t.setLabel("Sunshine Host");
        }
        t.updateTile();
    }
}

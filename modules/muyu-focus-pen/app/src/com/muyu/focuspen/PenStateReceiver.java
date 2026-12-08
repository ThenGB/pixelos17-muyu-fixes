package com.muyu.focuspen;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.TileService;

public final class PenStateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null) return;
        try {
            TileService.requestListeningState(context, new ComponentName(context, FocusPenTileService.class));
        } catch (Throwable ignored) {}
    }
}

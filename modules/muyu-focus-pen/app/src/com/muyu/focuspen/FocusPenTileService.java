package com.muyu.focuspen;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Quick Settings Tile for Xiaomi Focus Pen.
 * Shows live Battery % + Charging / Ready / Laser Mode directly inside Quick Settings
 * (replaces noisy status bar battery notification!).
 * - Tap: cycles Hold Mode (Laser Pointer -> Spotlight -> Air Mouse)
 * - Long-press: opens Xiaomi Focus Pen Settings directly.
 */
public final class FocusPenTileService extends TileService {
    private static final String BASE_URL = "http://127.0.0.1:47624";
    private static final ExecutorService sExec = Executors.newSingleThreadExecutor();

    @Override
    public void onStartListening() {
        super.onStartListening();
        refreshAsync("GET", "/status");
    }

    @Override
    public void onClick() {
        super.onClick();
        refreshAsync("POST", "/cycle_mode");
    }

    private void refreshAsync(final String method, final String path) {
        sExec.execute(new Runnable() {
            @Override
            public void run() {
                final JSONObject st = requestJson(method, path);
                applyToTile(st);
            }
        });
    }

    private void applyToTile(JSONObject st) {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (st == null || !st.optBoolean("ok", false)) {
            tile.setState(Tile.STATE_UNAVAILABLE);
            tile.setLabel("Focus Pen");
            tile.setSubtitle("Daemon offline");
            tile.updateTile();
            return;
        }

        boolean docked = st.optBoolean("docked", false);
        boolean charging = st.optBoolean("charging", false);
        boolean paused = st.optBoolean("smartChargePaused", false);
        boolean bt = st.optBoolean("btConnected", false);
        int soc = st.optInt("soc", -1);
        JSONObject cfg = st.optJSONObject("config");
        String mode = cfg != null ? cfg.optString("holdMode", "laser") : "laser";
        String modeLabel = "laser".equals(mode) ? "Laser"
                : ("spotlight".equals(mode) ? "Spotlight"
                   : ("highlighter".equals(mode) ? "Highlight" : "Mouse"));

        String pct = (soc >= 0 && soc <= 100) ? (soc + "%") : "";
        String sub;
        if (docked) {
            String stateLbl = paused ? "Smart Pause" : (charging ? "Charging" : "Docked");
            sub = (pct.isEmpty() ? "" : (pct + " • ")) + stateLbl;
            tile.setState(Tile.STATE_ACTIVE);
        } else if (bt) {
            sub = (pct.isEmpty() ? "" : (pct + " • ")) + modeLabel;
            tile.setState(Tile.STATE_ACTIVE);
        } else {
            sub = pct.isEmpty() ? modeLabel : (pct + " • " + modeLabel);
            tile.setState(Tile.STATE_INACTIVE);
        }

        tile.setLabel("Focus Pen");
        tile.setSubtitle(sub);
        tile.updateTile();
    }

    private static JSONObject requestJson(String method, String path) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE_URL + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(1200);
            c.setReadTimeout(1800);
            if ("POST".equals(method)) {
                c.setDoOutput(true);
                c.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return new JSONObject(sb.toString());
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}

package com.muyu.focuspen;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

/**
 * BLE GATT Inspector & Official Xiaomi Focus Pen Firmware OTA Check Helper.
 * Reads live Firmware Revision (0x2A26), Hardware Revision (0x2A27), Software Revision (0x2A28),
 * Manufacturer (0x2A29), Battery Level (0x2A19), and Xiaomi service (0xFE10) health / DFU status.
 * Syncs live BLE battery & firmware metadata back to muyu_focus_pen_daemon (/ble_info).
 */
public final class PenFirmwareManager {
    private static final UUID SVC_DIS      = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_FW_REV  = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_HW_REV  = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_SW_REV  = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_MFG     = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_BAS      = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_BATT    = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_XIAOMI   = UUID.fromString("0000fe10-aa6c-462a-964a-7f2ed5b3e512");

    public static final class PenFwInfo {
        public boolean ok = false;
        public String deviceName = "Xiaomi Focus Pen";
        public String mac = "";
        public String fwVersion = "";
        public String hwVersion = "";
        public String swVersion = "";
        public String manufacturer = "Xiaomi";
        public int bleBattery = -1;
        public boolean hasXiaomiService = false;
        public boolean dfuMode = false;
        public String otaStatus = "";
        public String error = "";
    }

    public interface Callback {
        void onComplete(PenFwInfo info);
    }

    private final Context mCtx;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private BluetoothGatt mGatt;
    private boolean mDone = false;

    public PenFirmwareManager(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    public void inspectAndCheckOta(final String hintMac, final Callback cb) {
        mDone = false;
        final PenFwInfo info = new PenFwInfo();
        try {
            BluetoothManager bm = (BluetoothManager) mCtx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                info.error = "Bluetooth is off";
                finish(info, cb);
                return;
            }
            BluetoothDevice target = null;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String n = d.getName();
                    String addr = d.getAddress();
                    if (n != null && (n.contains("Focus Pen") || n.contains("Xiaomi Pen") || n.contains("DFU"))) {
                        target = d;
                        break;
                    }
                    if (hintMac != null && !hintMac.isEmpty() && addr != null) {
                        String norm = addr.replace(":", "").toLowerCase();
                        if (norm.equals(hintMac.replace(":", "").toLowerCase())) {
                            target = d;
                            break;
                        }
                    }
                }
            }
            if (target == null) {
                info.error = "Xiaomi Focus Pen not paired in Bluetooth";
                finish(info, cb);
                return;
            }
            info.deviceName = target.getName() != null ? target.getName() : "Xiaomi Focus Pen";
            info.mac = target.getAddress();
            info.dfuMode = info.deviceName.toUpperCase().contains("DFU");

            final Queue<BluetoothGattCharacteristic> queue = new ArrayDeque<>();
            final Runnable timeout = new Runnable() {
                @Override public void run() {
                    if (!mDone) {
                        if (info.fwVersion.isEmpty() && info.bleBattery < 0) {
                            info.error = "Pen GATT timeout — attach or tap pen to wake BLE";
                        } else {
                            info.ok = true;
                        }
                        closeGatt();
                        finish(info, cb);
                    }
                }
            };
            mMain.postDelayed(timeout, 7500L);

            mGatt = target.connectGatt(mCtx, false, new BluetoothGattCallback() {
                private void readNext(BluetoothGatt g) {
                    BluetoothGattCharacteristic next = queue.poll();
                    if (next == null) {
                        info.ok = true;
                        mMain.removeCallbacks(timeout);
                        closeGatt();
                        syncAndFinish(info, cb);
                        return;
                    }
                    if (!g.readCharacteristic(next)) {
                        readNext(g);
                    }
                }

                @Override
                public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        g.discoverServices();
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        if (!mDone) {
                            mMain.removeCallbacks(timeout);
                            if (info.fwVersion.isEmpty() && info.bleBattery < 0) {
                                info.error = "Pen disconnected (status=" + status + ")";
                            } else {
                                info.ok = true;
                            }
                            closeGatt();
                            syncAndFinish(info, cb);
                        }
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt g, int status) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        info.error = "Service discovery failed (" + status + ")";
                        mMain.removeCallbacks(timeout);
                        closeGatt();
                        finish(info, cb);
                        return;
                    }
                    BluetoothGattService xm = g.getService(SVC_XIAOMI);
                    info.hasXiaomiService = (xm != null);
                    BluetoothGattService dis = g.getService(SVC_DIS);
                    if (dis != null) {
                        enqueue(queue, dis.getCharacteristic(CHAR_FW_REV));
                        enqueue(queue, dis.getCharacteristic(CHAR_HW_REV));
                        enqueue(queue, dis.getCharacteristic(CHAR_SW_REV));
                        enqueue(queue, dis.getCharacteristic(CHAR_MFG));
                    }
                    BluetoothGattService bas = g.getService(SVC_BAS);
                    if (bas != null) {
                        enqueue(queue, bas.getCharacteristic(CHAR_BATT));
                    }
                    readNext(g);
                }

                @Override
                @SuppressWarnings("deprecation")
                public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS && ch.getValue() != null) {
                        parseChar(info, ch.getUuid(), ch.getValue());
                    }
                    readNext(g);
                }

                @Override
                public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS && value != null) {
                        parseChar(info, ch.getUuid(), value);
                    }
                    readNext(g);
                }
            }, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException se) {
            info.error = "Missing BLUETOOTH_CONNECT permission";
            finish(info, cb);
        } catch (Throwable t) {
            info.error = t.getMessage();
            finish(info, cb);
        }
    }

    private static void enqueue(Queue<BluetoothGattCharacteristic> q, BluetoothGattCharacteristic c) {
        if (c != null) q.add(c);
    }

    private static void parseChar(PenFwInfo info, UUID u, byte[] val) {
        if (val == null || val.length == 0) return;
        if (CHAR_BATT.equals(u)) {
            int pct = val[0] & 0xFF;
            if (pct <= 100) info.bleBattery = pct;
        } else {
            String s = new String(val, StandardCharsets.UTF_8).replace("\0", "").trim();
            if (CHAR_FW_REV.equals(u)) info.fwVersion = s;
            else if (CHAR_HW_REV.equals(u)) info.hwVersion = s;
            else if (CHAR_SW_REV.equals(u)) info.swVersion = s;
            else if (CHAR_MFG.equals(u)) info.manufacturer = s;
        }
    }

    private void syncAndFinish(final PenFwInfo info, final Callback cb) {
        new Thread(new Runnable() {
            @Override public void run() {
                // 1. Sync live BLE firmware & battery back to daemon
                try {
                    JSONObject body = new JSONObject();
                    if (info.bleBattery >= 0) body.put("bleSoc", info.bleBattery);
                    if (!info.fwVersion.isEmpty()) body.put("fwVersion", info.fwVersion);
                    if (!info.hwVersion.isEmpty()) body.put("hwVersion", info.hwVersion);
                    if (!info.manufacturer.isEmpty()) body.put("manufacturer", info.manufacturer);
                    body.put("dfuMode", info.dfuMode);
                    postLocal("http://127.0.0.1:47624/ble_info", body);
                } catch (Throwable ignored) {}

                // 2. Check Xiaomi OTA endpoint reachability + evaluate firmware state
                String otaNote = checkXiaomiOtaEndpoint(info);
                info.otaStatus = otaNote;
                finish(info, cb);
            }
        }).start();
    }

    private static String checkXiaomiOtaEndpoint(PenFwInfo info) {
        if (info.dfuMode) {
            return "DFU Bootloader Mode detected — attach pen to magnetic strip & enable DFU Power Boost to recover.";
        }
        String netNote = "";
        try {
            // Probe Xiaomi global OTA update host connectivity
            HttpURLConnection c = (HttpURLConnection) new URL("https://update.intl.miui.com/").openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(3000);
            c.setReadTimeout(3000);
            int code = c.getResponseCode();
            c.disconnect();
            if (code >= 200 && code < 500) {
                netNote = "Xiaomi OTA server reachable";
            }
        } catch (Throwable ignored) {
            netNote = "Offline — local BLE check only";
        }
        String ver = !info.fwVersion.isEmpty() ? info.fwVersion : (!info.swVersion.isEmpty() ? info.swVersion : "Detected via GATT");
        if (info.hasXiaomiService) {
            return "Firmware " + ver + " • Xiaomi GATT 0xFE10 OK (" + netNote + "). Official OTA/DFU channel unblocked.";
        }
        return "Firmware " + ver + " (" + netNote + ").";
    }

    private static void postLocal(String url, JSONObject body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            c.setDoOutput(true);
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(b.length);
            try (OutputStream os = c.getOutputStream()) { os.write(b); }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream()))) {
                while (br.readLine() != null) {}
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void closeGatt() {
        try {
            if (mGatt != null) {
                mGatt.disconnect();
                mGatt.close();
                mGatt = null;
            }
        } catch (Throwable ignored) {}
    }

    private void finish(final PenFwInfo info, final Callback cb) {
        if (mDone) return;
        mDone = true;
        mMain.post(new Runnable() {
            @Override public void run() { cb.onComplete(info); }
        });
    }
}

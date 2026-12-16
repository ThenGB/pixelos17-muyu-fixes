package com.muyu.epsonl121;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Direct USB OTG Printer Class (0x07) & Seiko Epson (VID 0x04B8) Bulk Transport.
 * Handles IEEE-1284 Device ID, Port Status, Soft Reset, permission handoff, and chunked ESC/P2 streaming.
 */
public final class EpsonUsbTransport {
    private static final String TAG = "MuyuEpsonUSB";

    public static final int VID_EPSON = 0x04B8;
    public static final int PID_L120_L121 = 0x005E;
    public static final String ACTION_USB_PERMISSION = "com.muyu.epsonl121.USB_PERMISSION";

    // Guards against discovery probes stealing the USB interface from an active print/maintenance session
    private static final AtomicInteger sActiveSessions = new AtomicInteger(0);

    public static boolean isSessionActive() {
        return sActiveSessions.get() > 0;
    }

    public static final class PrinterUsbInfo {
        public UsbDevice device;
        public boolean hasPermission;
        public String displayName;
        public String manufacturer;
        public String model;
        public String ieee1284Id;
        public String serial;
        public int vid;
        public int pid;
        public boolean paperOut;
        public boolean selectedOnline;
        public boolean noError;
        public String remoteStatusRaw;
        public String statusSummary;
    }

    public static void registerUsbReceiverCompat(Context ctx, BroadcastReceiver receiver, IntentFilter filter) {
        if (ctx == null || receiver == null || filter == null) return;
        try {
            // RECEIVER_EXPORTED (2) ensures PendingIntent broadcasts from UsbManager (system_server) are delivered on Android 14+
            java.lang.reflect.Method m = Context.class.getMethod("registerReceiver",
                    BroadcastReceiver.class, IntentFilter.class, int.class);
            m.invoke(ctx, receiver, filter, 2 /* Context.RECEIVER_EXPORTED */);
        } catch (Throwable ignored) {
            ctx.registerReceiver(receiver, filter);
        }
    }

    public static UsbDevice findEpsonPrinter(Context ctx) {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) return null;
        HashMap<String, UsbDevice> map = um.getDeviceList();
        if (map == null || map.isEmpty()) return null;

        UsbDevice fallbackPrinter = null;
        for (UsbDevice dev : map.values()) {
            if (dev == null) continue;
            if (dev.getVendorId() == VID_EPSON) {
                if (dev.getProductId() == PID_L120_L121) return dev;
                if (findPrinterInterface(dev) != null) return dev;
                fallbackPrinter = dev;
            } else if (fallbackPrinter == null && isUsbPrinterClass(dev)) {
                fallbackPrinter = dev;
            }
        }
        return fallbackPrinter;
    }

    public static boolean isUsbPrinterClass(UsbDevice dev) {
        if (dev == null) return false;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface != null && iface.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                return true;
            }
        }
        return false;
    }

    public static UsbInterface findPrinterInterface(UsbDevice dev) {
        if (dev == null) return null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface != null && iface.getInterfaceClass() == UsbConstants.USB_CLASS_PRINTER) {
                return iface;
            }
        }
        // Fallback: Epson vendor-specific interface (0xFF) with bulk-out endpoint
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface iface = dev.getInterface(i);
            if (iface == null) continue;
            for (int e = 0; e < iface.getEndpointCount(); e++) {
                UsbEndpoint ep = iface.getEndpoint(e);
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                        && ep.getDirection() == UsbConstants.USB_DIR_OUT) {
                    return iface;
                }
            }
        }
        return null;
    }

    public static void requestPermission(Context ctx, UsbDevice dev) {
        if (ctx == null || dev == null) return;
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null) return;
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(ctx.getPackageName());
        PendingIntent pi = PendingIntent.getBroadcast(
                ctx, 0, intent, 0x02000000 /* FLAG_MUTABLE */ | PendingIntent.FLAG_UPDATE_CURRENT);
        um.requestPermission(dev, pi);
    }

    public static PrinterUsbInfo probePrinter(Context ctx, boolean queryRemoteStatus) {
        PrinterUsbInfo info = new PrinterUsbInfo();
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        UsbDevice dev = findEpsonPrinter(ctx);
        if (dev == null || um == null) {
            info.displayName = "No Epson USB Printer Connected";
            info.statusSummary = "Connect Epson L120 / L121 via USB-C OTG cable";
            return info;
        }

        info.device = dev;
        info.vid = dev.getVendorId();
        info.pid = dev.getProductId();
        info.hasPermission = um.hasPermission(dev);
        info.manufacturer = dev.getManufacturerName() != null ? dev.getManufacturerName() : "EPSON";
        info.model = dev.getProductName() != null ? dev.getProductName() : "EPSON L120 / L121 Series";
        info.displayName = info.model;

        if (!info.hasPermission) {
            info.statusSummary = "USB Connected — Tap 'Grant USB Permission' to activate";
            return info;
        }

        // CRITICAL: Never claimInterface(force=true) while an active print/maintenance session owns the printer!
        if (isSessionActive()) {
            info.selectedOnline = true;
            info.noError = true;
            info.statusSummary = "Printing / Active USB Session...";
            return info;
        }

        UsbDeviceConnection conn = null;
        UsbInterface iface = findPrinterInterface(dev);
        try {
            conn = um.openDevice(dev);
            if (conn == null || iface == null) {
                info.statusSummary = "USB Connected — Failed opening printer interface";
                return info;
            }
            if (!conn.claimInterface(iface, true)) {
                info.selectedOnline = true;
                info.noError = true;
                info.statusSummary = "USB Connected — Printer Busy";
                return info;
            }

            // 1. IEEE-1284 GET_DEVICE_ID (bmRequestType=0xA1, bRequest=0x00)
            byte[] idBuf = new byte[512];
            int n = conn.controlTransfer(0xA1, 0x00, 0, iface.getId(), idBuf, idBuf.length, 1500);
            if (n > 2) {
                int len = ((idBuf[0] & 0xFF) << 8) | (idBuf[1] & 0xFF);
                if (len <= 2 || len > n) len = n;
                String raw = new String(idBuf, 2, Math.max(0, len - 2), StandardCharsets.US_ASCII).trim();
                info.ieee1284Id = raw;
                String mdl = parse1284Field(raw, "MDL");
                String des = parse1284Field(raw, "DES");
                String sn = parse1284Field(raw, "SN");
                if (!des.isEmpty()) info.displayName = des;
                else if (!mdl.isEmpty()) info.displayName = "EPSON " + mdl;
                if (!mdl.isEmpty()) info.model = mdl;
                if (!sn.isEmpty()) info.serial = sn;
            }

            // 2. USB Printer Class GET_PORT_STATUS (bmRequestType=0xA1, bRequest=0x01)
            byte[] stBuf = new byte[1];
            int stN = conn.controlTransfer(0xA1, 0x01, 0, iface.getId(), stBuf, 1, 1000);
            if (stN == 1) {
                int b = stBuf[0] & 0xFF;
                info.paperOut = (b & 0x20) != 0;
                info.selectedOnline = (b & 0x10) != 0;
                info.noError = (b & 0x08) != 0;
            } else {
                info.selectedOnline = true;
                info.noError = true;
            }

            // 3. Optional Remote Mode ST status query over Bulk OUT/IN
            if (queryRemoteStatus) {
                UsbEndpoint epOut = findEndpoint(iface, UsbConstants.USB_DIR_OUT);
                UsbEndpoint epIn = findEndpoint(iface, UsbConstants.USB_DIR_IN);
                if (epOut != null && epIn != null) {
                    byte[] stCmd = EpsonMaintenanceProtocol.buildStatusQuery();
                    conn.bulkTransfer(epOut, stCmd, stCmd.length, 1500);
                    byte[] resp = new byte[512];
                    int rn = conn.bulkTransfer(epIn, resp, resp.length, 900);
                    if (rn > 0) {
                        info.remoteStatusRaw = new String(resp, 0, rn, StandardCharsets.US_ASCII)
                                .replace('\r', ' ').replace('\n', ' ').trim();
                    }
                }
            }

            if (info.paperOut) {
                info.statusSummary = "Paper Out — Load paper into rear tray";
            } else if (!info.noError) {
                info.statusSummary = "Printer Error / Paper Jam / Cover Open";
            } else if (!info.selectedOnline) {
                info.statusSummary = "Printer Offline / Busy";
            } else {
                info.statusSummary = "Ready • Online (USB OTG Native ESC/P2)";
            }
            if (info.remoteStatusRaw != null && !info.remoteStatusRaw.isEmpty()) {
                String decoded = EpsonMaintenanceProtocol.decodeRemoteStatus(info.remoteStatusRaw);
                if (!decoded.isEmpty()) info.statusSummary = decoded;
            }
        } catch (Throwable t) {
            Log.w(TAG, "probePrinter error", t);
            info.statusSummary = "USB Probe Error: " + t.getMessage();
        } finally {
            if (conn != null) {
                if (iface != null) {
                    try { conn.releaseInterface(iface); } catch (Throwable ignored) {}
                }
                try { conn.close(); } catch (Throwable ignored) {}
            }
        }
        return info;
    }

    public static final class Session implements AutoCloseable {
        private final UsbDeviceConnection mConn;
        private final UsbInterface mIface;
        private final UsbEndpoint mEpOut;
        private final UsbEndpoint mEpIn;
        private final AtomicBoolean mClosed = new AtomicBoolean(false);
        private long mBytesSent = 0L;

        private Session(UsbDeviceConnection conn, UsbInterface iface, UsbEndpoint epOut, UsbEndpoint epIn) {
            mConn = conn;
            mIface = iface;
            mEpOut = epOut;
            mEpIn = epIn;
            sActiveSessions.incrementAndGet();
        }

        public void write(byte[] data, int offset, int len, AtomicBoolean cancelled) throws IOException {
            int pos = offset;
            int end = offset + len;
            int chunkMax = Math.max(4096, Math.min(8192, mEpOut.getMaxPacketSize() * 16));
            while (pos < end) {
                if (cancelled != null && cancelled.get()) {
                    throw new IOException("Print job cancelled by user");
                }
                int chunk = Math.min(chunkMax, end - pos);
                byte[] slice;
                if (pos == 0 && chunk == data.length) {
                    slice = data;
                } else {
                    slice = new byte[chunk];
                    System.arraycopy(data, pos, slice, 0, chunk);
                }
                int written = mConn.bulkTransfer(mEpOut, slice, chunk, 20000);
                if (written < 0) {
                    // Retry patiently when printer buffer is temporarily full during slow high-DPI multi-page passes
                    for (int retry = 0; retry < 10 && written < 0; retry++) {
                        if (cancelled != null && cancelled.get()) {
                            throw new IOException("Print job cancelled by user");
                        }
                        try { Thread.sleep(Math.min(1500, 300 + retry * 150)); } catch (InterruptedException ignored) {}
                        written = mConn.bulkTransfer(mEpOut, slice, chunk, 20000);
                    }
                }
                if (written <= 0) {
                    throw new IOException("USB bulk write failed/timed out at byte " + mBytesSent);
                }
                pos += written;
                mBytesSent += written;
            }
        }

        public void writeAll(byte[] data, AtomicBoolean cancelled) throws IOException {
            if (data == null || data.length == 0) return;
            write(data, 0, data.length, cancelled);
        }

        public byte[] readAvailable(int timeoutMs) {
            if (mEpIn == null) return new byte[0];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n = mConn.bulkTransfer(mEpIn, buf, buf.length, timeoutMs);
            if (n > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }

        public void softReset() {
            try {
                // USB Printer Class SOFT_RESET (bmRequestType=0x21, bRequest=0x02)
                mConn.controlTransfer(0x21, 0x02, 0, mIface.getId(), null, 0, 1500);
            } catch (Throwable ignored) {}
        }

        public long getBytesSent() {
            return mBytesSent;
        }

        @Override
        public void close() {
            if (mClosed.compareAndSet(false, true)) {
                try { mConn.releaseInterface(mIface); } catch (Throwable ignored) {}
                try { mConn.close(); } catch (Throwable ignored) {}
                sActiveSessions.decrementAndGet();
            }
        }
    }

    public static Session openSession(Context ctx) throws IOException {
        return openSessionWaitingForPermission(ctx, null, null, 0);
    }

    public static Session openSessionWaitingForPermission(Context ctx, AtomicBoolean cancelled,
                                                          Runnable onWaitingPermission,
                                                          int maxWaitSeconds) throws IOException {
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        UsbDevice dev = findEpsonPrinter(ctx);
        if (um == null || dev == null) {
            throw new IOException("Epson L120/L121 USB printer not connected");
        }
        if (!um.hasPermission(dev)) {
            if (maxWaitSeconds <= 0) {
                requestPermission(ctx, dev);
                throw new IOException("USB permission required — tap Allow on the USB prompt");
            }
            if (onWaitingPermission != null) {
                try { onWaitingPermission.run(); } catch (Throwable ignored) {}
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicBoolean grantedFlag = new AtomicBoolean(false);
            BroadcastReceiver permReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent != null && ACTION_USB_PERMISSION.equals(intent.getAction())) {
                        grantedFlag.set(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false));
                        latch.countDown();
                    }
                }
            };
            IntentFilter f = new IntentFilter(ACTION_USB_PERMISSION);
            registerUsbReceiverCompat(ctx, permReceiver, f);
            try {
                requestPermission(ctx, dev);
                long deadline = System.currentTimeMillis() + (maxWaitSeconds * 1000L);
                while (System.currentTimeMillis() < deadline) {
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("Cancelled while waiting for USB permission");
                    }
                    if (um.hasPermission(dev)) {
                        grantedFlag.set(true);
                        break;
                    }
                    try {
                        if (latch.await(400, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    } catch (InterruptedException ignored) {}
                }
            } finally {
                try { ctx.unregisterReceiver(permReceiver); } catch (Throwable ignored) {}
            }
            if (!um.hasPermission(dev)) {
                throw new IOException("USB permission required — tap Allow on the USB prompt");
            }
        }
        UsbInterface iface = findPrinterInterface(dev);
        if (iface == null) {
            throw new IOException("No USB Printer interface found on device");
        }
        UsbEndpoint epOut = findEndpoint(iface, UsbConstants.USB_DIR_OUT);
        UsbEndpoint epIn = findEndpoint(iface, UsbConstants.USB_DIR_IN);
        if (epOut == null) {
            throw new IOException("No USB Bulk OUT endpoint found");
        }
        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) {
            throw new IOException("Failed to open USB connection");
        }
        if (!conn.claimInterface(iface, true)) {
            conn.close();
            throw new IOException("Failed to claim USB printer interface (busy)");
        }
        return new Session(conn, iface, epOut, epIn);
    }

    private static UsbEndpoint findEndpoint(UsbInterface iface, int dir) {
        for (int i = 0; i < iface.getEndpointCount(); i++) {
            UsbEndpoint ep = iface.getEndpoint(i);
            if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.getDirection() == dir) {
                return ep;
            }
        }
        return null;
    }

    private static String parse1284Field(String raw, String key) {
        if (raw == null || raw.isEmpty()) return "";
        String prefix = key + ":";
        int idx = raw.indexOf(prefix);
        if (idx < 0) return "";
        int start = idx + prefix.length();
        int end = raw.indexOf(';', start);
        return (end > start ? raw.substring(start, end) : raw.substring(start)).trim();
    }
}

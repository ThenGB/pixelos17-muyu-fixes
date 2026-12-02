package com.muyu.epsonl121;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintDocumentInfo;
import android.print.PrintJobId;
import android.print.PrinterCapabilitiesInfo;
import android.print.PrinterId;
import android.print.PrinterInfo;
import android.printservice.PrintDocument;
import android.printservice.PrintJob;
import android.printservice.PrintService;
import android.printservice.PrinterDiscoverySession;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native Android PrintService for Seiko Epson L120 / L121 over USB OTG.
 * Works directly from Android's built-in Print dialog in Chrome, Docs, PDF Viewer,
 * Gallery, Gmail, Office, etc. — zero third-party print apps required!
 */
public final class EpsonL121PrintService extends PrintService {
    private static final String TAG = "MuyuEpsonPrintSvc";
    private static final String LOCAL_PRINTER_ID = "epson_l120_l121_usb_native";

    private final ExecutorService mPrintExec = Executors.newSingleThreadExecutor();
    private final Map<PrintJobId, AtomicBoolean> mCancelFlags = new ConcurrentHashMap<PrintJobId, AtomicBoolean>();

    @Override
    protected PrinterDiscoverySession onCreatePrinterDiscoverySession() {
        return new EpsonDiscoverySession();
    }

    @Override
    protected void onRequestCancelPrintJob(PrintJob printJob) {
        if (printJob == null) return;
        AtomicBoolean flag = mCancelFlags.get(printJob.getId());
        if (flag != null) flag.set(true);
        printJob.cancel();
    }

    @Override
    protected void onPrintJobQueued(final PrintJob printJob) {
        if (printJob == null) return;
        if (printJob.isQueued()) {
            printJob.start();
        }

        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        mCancelFlags.put(printJob.getId(), cancelFlag);

        // Copy document data & attributes on main thread before jumping to worker
        final PrintAttributes attrs = printJob.getInfo().getAttributes();
        final PrintDocument doc = printJob.getDocument();
        final ParcelFileDescriptor pfd = doc != null ? doc.getData() : null;
        final String jobName = printJob.getInfo().getLabel() != null ? printJob.getInfo().getLabel() : "Document";
        final int copies = Math.max(1, printJob.getInfo().getCopies());

        if (pfd == null) {
            printJob.fail("Empty print document stream");
            mCancelFlags.remove(printJob.getId());
            return;
        }

        mPrintExec.execute(new Runnable() {
            @Override
            public void run() {
                DriverPrefs prefs = DriverPrefs.load(EpsonL121PrintService.this);
                applyPrintAttributesToPrefs(attrs, prefs);

                int pageW = DriverPrefs.PAPER_W_MILS[prefs.paperIndex];
                int pageH = DriverPrefs.PAPER_H_MILS[prefs.paperIndex];
                if (attrs != null && attrs.getMediaSize() != null) {
                    pageW = attrs.getMediaSize().getWidthMils();
                    pageH = attrs.getMediaSize().getHeightMils();
                }
                if (pageW > pageH && attrs != null && attrs.getMediaSize() != null && !attrs.getMediaSize().isPortrait()) {
                    // Landscape page: Epson L120/L121 feeds portrait paper; keep bitmap rotated or fit cleanly
                }

                long totalBytes = 0L;
                int printedPages = 0;
                PdfRenderer renderer = null;
                EpsonUsbTransport.Session usb = null;

                try {
                    usb = EpsonUsbTransport.openSession(EpsonL121PrintService.this);
                    final EpsonUsbTransport.Session finalUsb = usb;
                    Escp2L120Engine.OutputSink sink = new Escp2L120Engine.OutputSink() {
                        @Override
                        public void write(byte[] data, int offset, int len) throws IOException {
                            finalUsb.write(data, offset, len, cancelFlag);
                        }
                    };

                    renderer = new PdfRenderer(pfd);
                    final int pageCount = renderer.getPageCount();
                    if (pageCount <= 0) {
                        throw new IOException("Document contains 0 pages");
                    }

                    Escp2L120Engine.startJob(sink, prefs);

                    int totalPasses = pageCount * copies;
                    int donePasses = 0;

                    for (int copy = 0; copy < copies; copy++) {
                        for (int idx = 0; idx < pageCount; idx++) {
                            if (cancelFlag.get()) throw new IOException("Cancelled by user");
                            int pageIdx = prefs.reverseOrder ? (pageCount - 1 - idx) : idx;

                            PdfRenderer.Page page = renderer.openPage(pageIdx);
                            Bitmap bmp = null;
                            try {
                                int marginPts = prefs.borderless ? 0 : 9;
                                int targetW = Math.max(8, ((pageW * 72 / 1000) - 2 * marginPts) * prefs.getHdpi() / 72);
                                int targetH = Math.max(8, ((pageH * 72 / 1000) - 2 * marginPts) * prefs.getVdpi() / 72);
                                bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
                                Canvas cv = new Canvas(bmp);
                                cv.drawColor(Color.WHITE);
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                            } finally {
                                page.close();
                            }

                            final int baseDone = donePasses;
                            final int totalAll = Math.max(1, totalPasses);
                            Escp2L120Engine.printPage(bmp, pageW, pageH, prefs, sink, cancelFlag,
                                    new Escp2L120Engine.ProgressListener() {
                                        @Override
                                        public void onProgress(float f) {
                                            float overall = (baseDone + f) / (float) totalAll;
                                            try { printJob.setProgress(Math.max(0f, Math.min(1f, overall))); } catch (Throwable ignored) {}
                                        }
                                    });
                            if (bmp != null) bmp.recycle();
                            donePasses++;
                            printedPages++;
                        }
                    }

                    Escp2L120Engine.endJob(sink);
                    totalBytes = usb.getBytesSent();

                    // Update EcoTank usage estimate & job history
                    prefs.totalPages += printedPages;
                    prefs.save(EpsonL121PrintService.this);
                    String sum = DriverPrefs.QUALITY_LABELS[prefs.quality].split(" ")[0]
                            + " • " + (prefs.grayscale ? "Mono" : "CMYK")
                            + " • " + DriverPrefs.MEDIA_LABELS[prefs.mediaIndex];
                    DriverPrefs.recordJobHistory(EpsonL121PrintService.this, jobName, printedPages, sum, totalBytes, true, "Completed");

                    if (cancelFlag.get()) {
                        printJob.cancel();
                    } else {
                        printJob.complete();
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Print job failed", t);
                    if (usb != null && cancelFlag.get()) {
                        try { usb.writeAll(EpsonMaintenanceProtocol.buildJobAbort(), null); } catch (Throwable ignored) {}
                    }
                    DriverPrefs.recordJobHistory(EpsonL121PrintService.this, jobName, printedPages,
                            DriverPrefs.MEDIA_LABELS[prefs.mediaIndex], totalBytes, false, t.getMessage());
                    if (cancelFlag.get()) {
                        printJob.cancel();
                    } else {
                        printJob.fail(t.getMessage() != null ? t.getMessage() : "USB print failed");
                    }
                } finally {
                    if (renderer != null) try { renderer.close(); } catch (Throwable ignored) {}
                    try { pfd.close(); } catch (Throwable ignored) {}
                    if (usb != null) try { usb.close(); } catch (Throwable ignored) {}
                    mCancelFlags.remove(printJob.getId());
                }
            }
        });
    }

    private void applyPrintAttributesToPrefs(PrintAttributes attrs, DriverPrefs prefs) {
        if (attrs == null) return;
        int cm = attrs.getColorMode();
        if (cm == PrintAttributes.COLOR_MODE_MONOCHROME) prefs.grayscale = true;
        else if (cm == PrintAttributes.COLOR_MODE_COLOR) prefs.grayscale = false;

        PrintAttributes.Resolution res = attrs.getResolution();
        if (res != null) {
            int h = res.getHorizontalDpi();
            int v = res.getVerticalDpi();
            if (h <= 360 && v <= 180) prefs.quality = DriverPrefs.QUAL_DRAFT;
            else if (h <= 360 && v <= 360) prefs.quality = DriverPrefs.QUAL_STANDARD;
            else if (h <= 720 && v <= 360) prefs.quality = DriverPrefs.QUAL_HIGH;
            else if (h <= 720 && v <= 720) prefs.quality = DriverPrefs.QUAL_PHOTO;
            else prefs.quality = DriverPrefs.QUAL_BEST_PHOTO;
        }
    }

    private PrinterInfo buildPrinterInfo(EpsonUsbTransport.PrinterUsbInfo usbInfo) {
        PrinterId pid = generatePrinterId(LOCAL_PRINTER_ID);
        boolean connected = (usbInfo != null && usbInfo.device != null);
        String name = (connected && usbInfo.displayName != null && !usbInfo.displayName.isEmpty())
                ? usbInfo.displayName + " (USB Native)"
                : "Epson L120 / L121 (USB OTG)";
        int status = connected
                ? (usbInfo.hasPermission ? PrinterInfo.STATUS_IDLE : PrinterInfo.STATUS_IDLE)
                : PrinterInfo.STATUS_UNAVAILABLE;
        String desc = connected
                ? usbInfo.statusSummary
                : "Plug in Epson L120 / L121 via USB-C OTG to print natively";

        PrinterCapabilitiesInfo.Builder caps = new PrinterCapabilitiesInfo.Builder(pid);
        // Add ALL supported paper sizes (including Indonesian F4/Folio!)
        for (int i = 0; i < DriverPrefs.PAPER_IDS.length; i++) {
            PrintAttributes.MediaSize ms = new PrintAttributes.MediaSize(
                    DriverPrefs.PAPER_IDS[i],
                    DriverPrefs.PAPER_LABELS[i],
                    DriverPrefs.PAPER_W_MILS[i],
                    DriverPrefs.PAPER_H_MILS[i]);
            caps.addMediaSize(ms, i == 0 /* Default A4 */);
        }

        // Exact Gutenprint model_80.xml resolutions
        caps.addResolution(new PrintAttributes.Resolution("draft_360x180", "Draft (360×180 dpi)", 360, 180), false);
        caps.addResolution(new PrintAttributes.Resolution("std_360x360", "Standard (360×360 dpi)", 360, 360), true);
        caps.addResolution(new PrintAttributes.Resolution("high_720x360", "High (720×360 dpi)", 720, 360), false);
        caps.addResolution(new PrintAttributes.Resolution("photo_720x720", "Photo (720×720 dpi)", 720, 720), false);
        caps.addResolution(new PrintAttributes.Resolution("best_1440x720", "Best Photo (1440×720 dpi)", 1440, 720), false);

        caps.setColorModes(
                PrintAttributes.COLOR_MODE_COLOR | PrintAttributes.COLOR_MODE_MONOCHROME,
                PrintAttributes.COLOR_MODE_COLOR);
        caps.setMinMargins(new PrintAttributes.Margins(125, 125, 125, 125)); // 9pt = 0.125 inch

        return new PrinterInfo.Builder(pid, name, status)
                .setDescription(desc)
                .setCapabilities(caps.build())
                .build();
    }

    private final class EpsonDiscoverySession extends PrinterDiscoverySession {
        private BroadcastReceiver mUsbReceiver;

        @Override
        public void onStartPrinterDiscovery(List<PrinterId> priorityList) {
            refreshPrinters();
            registerUsbReceiver();
        }

        @Override
        public void onStopPrinterDiscovery() {
            unregisterUsbReceiver();
        }

        @Override
        public void onValidatePrinters(List<PrinterId> printerIds) {
            refreshPrinters();
        }

        @Override
        public void onStartPrinterStateTracking(PrinterId printerId) {
            refreshPrinters();
        }

        @Override
        public void onStopPrinterStateTracking(PrinterId printerId) {}

        @Override
        public void onDestroy() {
            unregisterUsbReceiver();
        }

        private void refreshPrinters() {
            EpsonUsbTransport.PrinterUsbInfo info = EpsonUsbTransport.probePrinter(EpsonL121PrintService.this, false);
            PrinterInfo pi = buildPrinterInfo(info);
            addPrinters(Collections.singletonList(pi));
        }

        private void registerUsbReceiver() {
            if (mUsbReceiver != null) return;
            mUsbReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    refreshPrinters();
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            f.addAction(EpsonUsbTransport.ACTION_USB_PERMISSION);
            try {
                java.lang.reflect.Method m = Context.class.getMethod("registerReceiver",
                        BroadcastReceiver.class, IntentFilter.class, int.class);
                m.invoke(EpsonL121PrintService.this, mUsbReceiver, f, 4 /* RECEIVER_NOT_EXPORTED */);
            } catch (Throwable ignored) {
                registerReceiver(mUsbReceiver, f);
            }
        }

        private void unregisterUsbReceiver() {
            if (mUsbReceiver != null) {
                try { unregisterReceiver(mUsbReceiver); } catch (Throwable ignored) {}
                mUsbReceiver = null;
            }
        }
    }
}

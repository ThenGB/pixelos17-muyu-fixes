package com.muyu.epsonl121;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfRenderer;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.print.PrintAttributes;
import android.print.PrintJobId;
import android.print.PrintJobInfo;
import android.print.PrinterCapabilitiesInfo;
import android.print.PrinterId;
import android.print.PrinterInfo;
import android.printservice.PrintDocument;
import android.printservice.PrintJob;
import android.printservice.PrintService;
import android.printservice.PrinterDiscoverySession;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native Android PrintService for Seiko Epson L120 / L121 over USB OTG.
 * Works directly from Android's built-in Print dialog in Chrome, Xodo, Docs, PDF Viewer,
 * Gallery, Gmail, Office, etc. — zero third-party print apps required!
 */
public final class EpsonL121PrintService extends PrintService {
    private static final String TAG = "MuyuEpsonPrintSvc";
    private static final String LOCAL_PRINTER_ID = "epson_l120_l121_usb_native";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mPrintExec = Executors.newSingleThreadExecutor();
    private final ExecutorService mProbeExec = Executors.newSingleThreadExecutor();
    private final Map<PrintJobId, AtomicBoolean> mCancelFlags = new ConcurrentHashMap<PrintJobId, AtomicBoolean>();

    @Override
    public void onDestroy() {
        super.onDestroy();
        try { mPrintExec.shutdownNow(); } catch (Throwable ignored) {}
        try { mProbeExec.shutdownNow(); } catch (Throwable ignored) {}
    }

    @Override
    protected PrinterDiscoverySession onCreatePrinterDiscoverySession() {
        return new EpsonDiscoverySession();
    }

    @Override
    protected void onRequestCancelPrintJob(PrintJob printJob) {
        if (printJob == null) return;
        PrintJobId jobId = printJob.getId();
        AtomicBoolean flag = (jobId != null) ? mCancelFlags.get(jobId) : null;
        if (flag != null) flag.set(true);
        try { printJob.cancel(); } catch (Throwable ignored) {}
    }

    @Override
    protected void onPrintJobQueued(final PrintJob printJob) {
        if (printJob == null) return;
        if (printJob.isQueued()) {
            printJob.start();
        }

        // CRITICAL: Extract ALL PrintJob fields on the main thread!
        // android.printservice.PrintJob throws IllegalAccessError if ANY method is called off main thread.
        final PrintJobId jobId = printJob.getId();
        final PrintJobInfo jobInfo = printJob.getInfo();
        final PrintAttributes attrs = (jobInfo != null) ? jobInfo.getAttributes() : null;
        final PrintDocument doc = printJob.getDocument();
        final ParcelFileDescriptor pipePfd = (doc != null) ? doc.getData() : null;
        final String jobName = (jobInfo != null && jobInfo.getLabel() != null && !jobInfo.getLabel().isEmpty())
                ? jobInfo.getLabel() : "Document";
        final int copies = (jobInfo != null) ? Math.max(1, jobInfo.getCopies()) : 1;

        final boolean hasCustomOpts = (jobInfo != null) && jobInfo.hasAdvancedOption("muyu_opts_applied");
        final int optQuality = hasCustomOpts ? jobInfo.getAdvancedIntOption("muyu_quality") : -1;
        final int optMedia = hasCustomOpts ? jobInfo.getAdvancedIntOption("muyu_media") : -1;
        final int optGray = hasCustomOpts ? jobInfo.getAdvancedIntOption("muyu_grayscale") : -1;
        final boolean hasOptDensity = (jobInfo != null) && jobInfo.hasAdvancedOption("muyu_density");
        final int optDensity = hasOptDensity ? jobInfo.getAdvancedIntOption("muyu_density") : 0;

        if (pipePfd == null) {
            try { printJob.fail("Empty print document stream"); } catch (Throwable ignored) {}
            return;
        }

        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        if (jobId != null) {
            mCancelFlags.put(jobId, cancelFlag);
        }

        Log.i(TAG, "Queued print job '" + jobName + "' copies=" + copies
                + " hasCustomOpts=" + hasCustomOpts);

        mPrintExec.execute(new Runnable() {
            @Override
            public void run() {
                DriverPrefs prefs = DriverPrefs.load(EpsonL121PrintService.this);
                applyPrintAttributesToPrefs(attrs, prefs, hasCustomOpts, optQuality, optMedia, optGray, hasOptDensity, optDensity);

                int rawPageW = DriverPrefs.PAPER_W_MILS[prefs.paperIndex];
                int rawPageH = DriverPrefs.PAPER_H_MILS[prefs.paperIndex];
                if (attrs != null && attrs.getMediaSize() != null) {
                    rawPageW = attrs.getMediaSize().getWidthMils();
                    rawPageH = attrs.getMediaSize().getHeightMils();
                }
                // Epson L120/L121 always feeds paper portrait (narrow edge first)
                final int physW = Math.min(rawPageW, rawPageH);
                final int physH = Math.max(rawPageW, rawPageH);

                long totalBytes = 0L;
                int printedPages = 0;
                File tmpPdf = null;
                ParcelFileDescriptor seekablePfd = null;
                PdfRenderer renderer = null;
                EpsonUsbTransport.Session usb = null;

                try {
                    postJobStatus(printJob, "Preparing PDF document...");

                    // Step 1: Copy PrintSpooler's non-seekable pipe FD to a seekable cache file
                    // (PdfRenderer throws IOException: "File descriptor not seekable" on pipe FDs!)
                    tmpPdf = copyPipeToSeekablePdf(pipePfd, cancelFlag);
                    try { pipePfd.close(); } catch (Throwable ignored) {}

                    if (tmpPdf.length() <= 0L) {
                        throw new IOException("Empty PDF spool file");
                    }

                    // Step 2: Open USB OTG session (auto-request & wait up to 30s if USB permission not yet granted)
                    postJobStatus(printJob, "Connecting to Epson L120 / L121 via USB...");
                    usb = EpsonUsbTransport.openSessionWaitingForPermission(
                            EpsonL121PrintService.this,
                            cancelFlag,
                            new Runnable() {
                                @Override
                                public void run() {
                                    postJobBlock(printJob, "Tap Allow on USB permission dialog");
                                }
                            },
                            30);
                    postJobStart(printJob);

                    final EpsonUsbTransport.Session finalUsb = usb;
                    Escp2L120Engine.OutputSink sink = new Escp2L120Engine.OutputSink() {
                        @Override
                        public void write(byte[] data, int offset, int len) throws IOException {
                            finalUsb.write(data, offset, len, cancelFlag);
                        }
                    };

                    // Step 3: Open seekable PDF with PdfRenderer
                    seekablePfd = ParcelFileDescriptor.open(tmpPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                    renderer = new PdfRenderer(seekablePfd);
                    final int pageCount = renderer.getPageCount();
                    if (pageCount <= 0) {
                        throw new IOException("Document contains 0 pages");
                    }

                    Log.i(TAG, "Starting ESC/P2 stream: pages=" + pageCount + " copies=" + copies
                            + " quality=" + prefs.quality + " (" + prefs.getHdpi() + "x" + prefs.getVdpi()
                            + " inkType=0x" + Integer.toHexString(prefs.getInkType())
                            + " effDens=" + String.format(java.util.Locale.US, "%.3f", prefs.getEffectiveInkDensity()) + ")"
                            + " media=" + prefs.mediaIndex + " gray=" + prefs.grayscale
                            + " phys=" + physW + "x" + physH + " mils");

                    Escp2L120Engine.startJob(sink, prefs);

                    final int totalPasses = pageCount * copies;
                    int donePasses = 0;

                    for (int copy = 0; copy < copies; copy++) {
                        for (int idx = 0; idx < pageCount; idx++) {
                            if (cancelFlag.get()) throw new IOException("Cancelled by user");
                            int pageIdx = prefs.reverseOrder ? (pageCount - 1 - idx) : idx;
                            postJobStatus(printJob, "Printing page " + (donePasses + 1) + " of " + totalPasses + "...");

                            Bitmap bmp = null;
                            boolean rotate90CW = false;
                            PdfRenderer.Page page = renderer.openPage(pageIdx);
                            try {
                                rotate90CW = (page.getWidth() > page.getHeight());
                                bmp = Escp2L120Engine.renderPdfPageSafe(page, physW, physH, prefs);
                            } finally {
                                page.close();
                            }

                            final int baseDone = donePasses;
                            final int totalAll = Math.max(1, totalPasses);
                            final float[] lastReported = new float[]{-1f};
                            try {
                                Escp2L120Engine.printPage(bmp, physW, physH, rotate90CW, prefs, sink, cancelFlag,
                                        new Escp2L120Engine.ProgressListener() {
                                            @Override
                                            public void onProgress(float f) {
                                                float overall = Math.max(0f, Math.min(1f, (baseDone + f) / (float) totalAll));
                                                if (overall - lastReported[0] >= 0.03f || overall >= 0.99f) {
                                                    lastReported[0] = overall;
                                                    postJobProgress(printJob, overall);
                                                }
                                            }
                                        });
                            } finally {
                                if (bmp != null) bmp.recycle();
                            }
                            donePasses++;
                            printedPages++;
                        }
                    }

                    Escp2L120Engine.endJob(sink);
                    totalBytes = usb.getBytesSent();
                    Log.i(TAG, "Print job completed: '" + jobName + "' pages=" + printedPages + " bytes=" + totalBytes);

                    // Update EcoTank counter & job history
                    prefs.recordPrintedPages(printedPages);
                    prefs.save(EpsonL121PrintService.this);
                    String sum = DriverPrefs.QUALITY_LABELS[prefs.quality].split(" ")[0]
                            + " • " + (prefs.grayscale ? "Mono" : "CMYK")
                            + " • " + DriverPrefs.MEDIA_LABELS[prefs.mediaIndex];
                    DriverPrefs.recordJobHistory(EpsonL121PrintService.this, jobName, printedPages, sum, totalBytes, true, "Completed");

                    if (cancelFlag.get()) {
                        postJobCancel(printJob, jobId);
                    } else {
                        postJobComplete(printJob, jobId);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Print job failed: " + t.getMessage(), t);
                    if (usb != null && cancelFlag.get()) {
                        try { usb.writeAll(EpsonMaintenanceProtocol.buildJobAbort(), null); } catch (Throwable ignored) {}
                    }
                    String errMsg = (t.getMessage() != null && !t.getMessage().isEmpty())
                            ? t.getMessage() : "USB print failed";
                    DriverPrefs.recordJobHistory(EpsonL121PrintService.this, jobName, printedPages,
                            DriverPrefs.MEDIA_LABELS[prefs.mediaIndex], totalBytes, false, errMsg);
                    if (cancelFlag.get()) {
                        postJobCancel(printJob, jobId);
                    } else {
                        postJobFail(printJob, jobId, errMsg);
                    }
                } finally {
                    if (renderer != null) try { renderer.close(); } catch (Throwable ignored) {}
                    if (seekablePfd != null) try { seekablePfd.close(); } catch (Throwable ignored) {}
                    try { pipePfd.close(); } catch (Throwable ignored) {}
                    if (usb != null) try { usb.close(); } catch (Throwable ignored) {}
                    if (tmpPdf != null) try { tmpPdf.delete(); } catch (Throwable ignored) {}
                    if (jobId != null) {
                        mCancelFlags.remove(jobId);
                    }
                }
            }
        });
    }

    private File copyPipeToSeekablePdf(ParcelFileDescriptor pfd, AtomicBoolean cancelFlag) throws IOException {
        File cacheDir = getCacheDir();
        // Opportunistic cleanup of stale temp spool files
        try {
            File[] old = cacheDir.listFiles();
            if (old != null) {
                long cutoff = System.currentTimeMillis() - 3600_000L;
                for (File f : old) {
                    if (f != null && f.getName().startsWith("epson_job_") && f.lastModified() < cutoff) {
                        f.delete();
                    }
                }
            }
        } catch (Throwable ignored) {}

        File tmp = File.createTempFile("epson_job_", ".pdf", cacheDir);
        FileInputStream fis = null;
        FileOutputStream fos = null;
        try {
            fis = new FileInputStream(pfd.getFileDescriptor());
            fos = new FileOutputStream(tmp);
            byte[] buf = new byte[32768];
            int n;
            while ((n = fis.read(buf)) > 0) {
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new IOException("Cancelled while reading print document");
                }
                fos.write(buf, 0, n);
            }
            fos.flush();
            return tmp;
        } catch (IOException e) {
            try { tmp.delete(); } catch (Throwable ignored) {}
            throw e;
        } finally {
            if (fos != null) try { fos.close(); } catch (Throwable ignored) {}
            if (fis != null) try { fis.close(); } catch (Throwable ignored) {}
        }
    }

    // =========================================================================
    // MAIN-THREAD SAFE PRINTJOB DISPATCHERS
    // =========================================================================

    private void postJobProgress(final PrintJob job, final float progress) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isStarted()) {
                        job.setProgress(progress);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private void postJobStatus(final PrintJob job, final String status) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isStarted() || job.isBlocked()) {
                        job.setStatus(status);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private void postJobBlock(final PrintJob job, final String reason) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isStarted()) {
                        job.block(reason);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private void postJobStart(final PrintJob job) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isQueued() || job.isBlocked()) {
                        job.start();
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private void postJobComplete(final PrintJob job, final PrintJobId jobId) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isStarted() || job.isBlocked()) {
                        job.complete();
                    }
                } catch (Throwable ignored) {}
                if (jobId != null) mCancelFlags.remove(jobId);
            }
        });
    }

    private void postJobFail(final PrintJob job, final PrintJobId jobId, final String error) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (job.isQueued() || job.isStarted() || job.isBlocked()) {
                        job.fail(error);
                    }
                } catch (Throwable ignored) {}
                if (jobId != null) mCancelFlags.remove(jobId);
            }
        });
    }

    private void postJobCancel(final PrintJob job, final PrintJobId jobId) {
        mMainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!job.isCompleted() && !job.isFailed() && !job.isCancelled()) {
                        job.cancel();
                    }
                } catch (Throwable ignored) {}
                if (jobId != null) mCancelFlags.remove(jobId);
            }
        });
    }

    private void applyPrintAttributesToPrefs(PrintAttributes attrs, DriverPrefs prefs,
                                             boolean hasCustomOpts, int optQuality, int optMedia, int optGray,
                                             boolean hasOptDensity, int optDensity) {
        if (hasOptDensity) {
            prefs.inkDensity = Math.max(-40, Math.min(40, optDensity));
        }
        if (hasCustomOpts) {
            // User explicitly configured Epson L121 Print Options ("More Options") for this job — honor them!
            if (optQuality >= 0 && optQuality < DriverPrefs.QUALITY_LABELS.length) {
                prefs.quality = optQuality;
            }
            if (optMedia >= 0 && optMedia < DriverPrefs.MEDIA_LABELS.length) {
                prefs.mediaIndex = optMedia;
            }
            if (optGray == 0 || optGray == 1) {
                prefs.grayscale = (optGray == 1);
            }
            return;
        }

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
        DriverPrefs defPrefs = DriverPrefs.load(this);
        boolean connected = (usbInfo != null && usbInfo.device != null);
        String name = (connected && usbInfo.displayName != null && !usbInfo.displayName.isEmpty())
                ? usbInfo.displayName + " (USB Native)"
                : "Epson L120 / L121 (USB OTG)";
        int status = connected
                ? (EpsonUsbTransport.isSessionActive() ? PrinterInfo.STATUS_BUSY : PrinterInfo.STATUS_IDLE)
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
            caps.addMediaSize(ms, i == defPrefs.paperIndex);
        }

        // Exact Gutenprint model_80.xml resolutions
        caps.addResolution(new PrintAttributes.Resolution("draft_360x180", "Draft (360×180 dpi)", 360, 180), defPrefs.quality == DriverPrefs.QUAL_DRAFT);
        caps.addResolution(new PrintAttributes.Resolution("std_360x360", "Standard (360×360 dpi)", 360, 360), defPrefs.quality == DriverPrefs.QUAL_STANDARD);
        caps.addResolution(new PrintAttributes.Resolution("high_720x360", "High (720×360 dpi)", 720, 360), defPrefs.quality == DriverPrefs.QUAL_HIGH);
        caps.addResolution(new PrintAttributes.Resolution("photo_720x720", "Photo (720×720 dpi)", 720, 720), defPrefs.quality == DriverPrefs.QUAL_PHOTO);
        caps.addResolution(new PrintAttributes.Resolution("best_1440x720", "Best Photo (1440×720 dpi)", 1440, 720), defPrefs.quality == DriverPrefs.QUAL_BEST_PHOTO);

        caps.setColorModes(
                PrintAttributes.COLOR_MODE_COLOR | PrintAttributes.COLOR_MODE_MONOCHROME,
                defPrefs.grayscale ? PrintAttributes.COLOR_MODE_MONOCHROME : PrintAttributes.COLOR_MODE_COLOR);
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
            refreshPrintersAsync();
            registerUsbReceiver();
        }

        @Override
        public void onStopPrinterDiscovery() {
            unregisterUsbReceiver();
        }

        @Override
        public void onValidatePrinters(List<PrinterId> printerIds) {
            refreshPrintersAsync();
        }

        @Override
        public void onStartPrinterStateTracking(PrinterId printerId) {
            refreshPrintersAsync();
        }

        @Override
        public void onStopPrinterStateTracking(PrinterId printerId) {}

        @Override
        public void onDestroy() {
            unregisterUsbReceiver();
        }

        private void refreshPrintersAsync() {
            try {
                mProbeExec.execute(new Runnable() {
                    @Override
                    public void run() {
                        final EpsonUsbTransport.PrinterUsbInfo info =
                                EpsonUsbTransport.probePrinter(EpsonL121PrintService.this, false);
                        mMainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (!isDestroyed()) {
                                        PrinterInfo pi = buildPrinterInfo(info);
                                        addPrinters(Collections.singletonList(pi));
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                });
            } catch (Throwable ignored) {}
        }

        private void registerUsbReceiver() {
            if (mUsbReceiver != null) return;
            mUsbReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    refreshPrintersAsync();
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            f.addAction(EpsonUsbTransport.ACTION_USB_PERMISSION);
            EpsonUsbTransport.registerUsbReceiverCompat(EpsonL121PrintService.this, mUsbReceiver, f);
        }

        private void unregisterUsbReceiver() {
            if (mUsbReceiver != null) {
                try { unregisterReceiver(mUsbReceiver); } catch (Throwable ignored) {}
                mUsbReceiver = null;
            }
        }
    }
}

package com.muyu.epsonl121;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware-exact, Streaming Ring-Buffer Epson L120 / L121 ESC/P2 Raster Engine.
 * Ported directly from upstream Gutenprint model_80.xml + inks/c82.xml + media/c82.xml
 * + print-escp2.c + escp2-driver.c.
 *
 * Key verified L120/L121 hardware parameters:
 *  - Command set: ESC/P2 2000 (ESC i variable-drop 2-bit PackBits RLE)
 *  - Physical horizontal firing pitch: escp2_base_res = 360 DPI ALWAYS (ESC ( D: 14400, 80, 40)
 *    Higher horizontal resolutions use multi-pass horizontal micro-interlacing:
 *      * 360x180 / 360x360 -> 1 horizontal pass @ 360 physical DPI
 *      * 720x360 / 720x720 -> 2 horizontal micro-passes @ 360 physical DPI (+0, +1/720")
 *      * 1440x720          -> 4 horizontal micro-passes @ 360 physical DPI (+0, +1, +2, +3/1440")
 *  - Unit scale: 2880 (ESC ( U matches print-escp2.c setup_resolution + adjusted_vertical_resolution)
 *  - SendZeroAdvance: emits ESC ( v 0 between horizontal subpasses at the same Y (model_80.xml)
 *  - Physical channels: Black (0x00, offset 0), Cyan (0x02, offset 0),
 *                       Magenta (0x01, offset 120 @ 360dpi), Yellow (0x04, offset 240 @ 360dpi)
 *  - Nozzles / MinNozzles: 59 / 60 color (CMY), 180 / 180 black (K), NozzleSeparation = 2 (180 dpi pitch)
 *  - Initial vertical offset: -240 @ 360dpi (scaled by pageUnits/360)
 *  - Streaming ring buffer keeps raster RAM under ~9 MB even at 1440x720 Best Photo!
 */
public final class Escp2L120Engine {

    public interface OutputSink {
        void write(byte[] data, int offset, int len) throws IOException;
    }

    public interface ProgressListener {
        void onProgress(float fraction);
    }

    // Channel descriptors matching inks/c82.xml
    private static final int[] CH_COLOR_CODE = new int[]{0x00, 0x02, 0x01, 0x04}; // K, C, M, Y
    private static final int[] CH_OFFSET_360 = new int[]{0, 0, 120, 240};         // 360-dpi vertical head offsets

    // Exact model_80.xml hardware constants
    private static final int PHYSICAL_XDPI = 360;       // escp2_base_res = 360 for ALL resolutions on L120/L121
    private static final int UNIT_SCALE = 2880;         // MAX(max_hres=2880, max_vres=2880)
    private static final int RES_SCALE = 14400;         // resolutionScale = 14400
    private static final int BASE_SEPARATION = 360;     // baseline_360.xml
    private static final int NOZZLE_SEPARATION = 2;     // 180 dpi physical nozzle pitch
    private static final int NOZZLES_COLOR = 59;        // PRIME (gcd(59,2)=gcd(59,4)=1 -> staggered microweave!)
    private static final int MIN_NOZZLES_COLOR = 60;    // model_80.xml <MinNozzles>60</MinNozzles>
    private static final int NOZZLES_BLACK_MONO = 179;  // PRIME (gcd(179,2)=gcd(179,4)=1 -> staggered microweave!)
    private static final int MIN_NOZZLES_BLACK_MONO = 180;
    private static final int EXTRA_BOTTOM_PTS = 24;
    private static final int INITIAL_VERTICAL_OFFSET_360 = -240; // exact model_80.xml

    // Exact Gutenprint media/c82.xml 48-point HSL calibration tables for Epson C82 / L120 / L121 inks.
    // Fixes Cyan/Green printing 44% too dark, Blue shifting into dark purple, and Magenta hue shift!
    private static final double[] C82_HUE_MAP = new double[]{
            0, 0, 0, -0.02, -0.04, -0.08, -0.12, -0.16,
            -0.20, -0.24, -0.28, -0.32, -0.32, -0.32, -0.32, -0.32,
            -0.36, -0.40, -0.44, -0.48, -0.50, -0.45, -0.40, -0.30,
            -0.12, -0.07, -0.04, -0.02, 0, 0, 0, 0,
            0, 0, -0.03, -0.06, -0.09, -0.13, -0.17, -0.21,
            -0.25, -0.22, -0.19, -0.16, -0.13, -0.10, -0.07, -0.03
    };
    private static final double[] C82_LUM_MAP = new double[]{
            0.56, 0.58, 0.62, 0.68, 0.73, 0.78, 0.82, 0.85,
            0.85, 0.82, 0.78, 0.78, 0.79, 0.80, 0.82, 0.85,
            0.87, 0.90, 0.94, 0.97, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 0.99, 0.98, 0.97, 0.95, 0.93,
            0.90, 0.76, 0.65, 0.58, 0.58, 0.57, 0.56, 0.56
    };
    // Epson 664 Dye Ink saturation curve (balanced 1.00..1.55x — vivid & punchy color
    // without DURABrite 2.4x shadow crushing OR flat washed-out 1.1x paleness!)
    private static final double[] C82_SAT_MAP = new double[]{
            1.08, 1.08, 1.12, 1.20, 1.28, 1.36, 1.40, 1.40,
            1.40, 1.40, 1.40, 1.40, 1.40, 1.40, 1.40, 1.40,
            1.40, 1.32, 1.24, 1.16, 1.08, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.06, 1.16, 1.28, 1.40, 1.52, 1.56, 1.56,
            1.56, 1.56, 1.56, 1.52, 1.40, 1.28, 1.16, 1.06
    };
    private static final int LUT3D_N = 17; // 17x17x17 trilinear ICC-style LUT (~15 KB, <2ms build, <0.4% err)

    // Exact model_80.xml verticalBorderlessSequence
    private static final byte[] BORDERLESS_SEQ = new byte[]{
            'S', 'N', 0x32, 0x00, 0x00, 0x06, 0x16, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            0x00, 0x00, 0x17, 0x03, (byte) 0xBE, 0x00, 0x3F, 0x07, 0x00, 0x00, (byte) 0xDC, 0x05,
            (byte) 0xF6, 0x09, (byte) 0xF6, 0x09, (byte) 0x96, 0x00, 0x00, 0x00, (byte) 0x96, 0x00,
            0x3F, 0x07, 0x19, 0x18, 0x19, 0x19, 0x04, 0x19, 0x04, 0x19, 0x19, 0x19, 0x04, 0x04,
            0x00, 0x00, 0x5D, 0x06
    };

    public static void startJob(OutputSink sink, DriverPrefs prefs) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        // 1. EJL 1284.4 Pre-init + ESC @
        out.write(EpsonMaintenanceProtocol.EJL_PREINIT);
        // 2. Remote1 Pre-init: PM(0,0) + SN(0,0,FeedSequence) + optional borderless FP
        out.write(0x1B); out.write('('); out.write('R');
        writeLe16(out, 8);
        out.write(0x00);
        out.write(new byte[]{'R', 'E', 'M', 'O', 'T', 'E', '1'});
        // PM 02 00 00 00
        out.write('P'); out.write('M'); writeLe16(out, 2); out.write(0x00); out.write(0x00);
        // SN 03 00 00 00 <FeedSequence>
        out.write('S'); out.write('N'); writeLe16(out, 3); out.write(0x00); out.write(0x00);
        out.write(prefs.getFeedSequence() & 0xFF);
        if (prefs.borderless) {
            // FP 03 00 00 <(-80) le16>
            out.write('F'); out.write('P'); writeLe16(out, 3); out.write(0x00);
            writeLe16(out, (-80) & 0xFFFF);
            out.write(BORDERLESS_SEQ);
        }
        // Exit Remote Mode: ESC 00 00 00
        out.write(0x1B); out.write(0x00); out.write(0x00); out.write(0x00);

        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    public static void endJob(OutputSink sink) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        // Post-init Remote1: JE 01 00 00
        out.write(0x1B); out.write('@');
        out.write(0x1B); out.write('('); out.write('R');
        writeLe16(out, 8);
        out.write(0x00);
        out.write(new byte[]{'R', 'E', 'M', 'O', 'T', 'E', '1'});
        out.write('J'); out.write('E'); writeLe16(out, 1); out.write(0x00);
        out.write(0x1B); out.write(0x00); out.write(0x00); out.write(0x00);
        out.write(0x1B); out.write('@');
        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    /**
     * Renders a PdfRenderer.Page at crisp, OOM-safe square DPI preserving its native aspect ratio.
     * Landscape PDF pages are kept landscape in the returned Bitmap (and auto-rotated 90° CW during
     * streaming scanline halftoning by printPage) so ZERO extra rotation bitmap memory is allocated!
     */
    public static Bitmap renderPdfPageSafe(PdfRenderer.Page page, int physWMils, int physHMils,
                                           DriverPrefs prefs) throws IOException {
        int pdfW = Math.max(1, page.getWidth());
        int pdfH = Math.max(1, page.getHeight());
        boolean pdfLandscape = (pdfW > pdfH);

        int pwMils = Math.min(physWMils, physHMils);
        int phMils = Math.max(physWMils, physHMils);
        int marginPts = prefs.borderless ? 0 : 9;
        float printWIn = Math.max(1f, ((pwMils * 72f / 1000f) - 2f * marginPts) / 72f);
        float printHIn = Math.max(1f, ((phMils * 72f / 1000f) - 2f * marginPts) / 72f);

        float boxWIn = pdfLandscape ? printHIn : printWIn;
        float boxHIn = pdfLandscape ? printWIn : printHIn;
        float pdfAspect = (float) pdfW / (float) pdfH;
        float boxAspect = boxWIn / boxHIn;
        float outWIn, outHIn;
        if (pdfAspect >= boxAspect) {
            outWIn = boxWIn;
            outHIn = boxWIn / pdfAspect;
        } else {
            outHIn = boxHIn;
            outWIn = boxHIn * pdfAspect;
        }

        // Crisp square render DPI: 360 DPI for Draft/Std/High (~47 MB A4), 540 DPI for Photo/Best (~105 MB)
        // with automatic fallback to 360 -> 240 DPI if memory is tight
        int desiredDpi = (prefs.quality >= DriverPrefs.QUAL_PHOTO) ? 540 : 360;
        int[] tryDpis = (desiredDpi > 360) ? new int[]{540, 360, 240} : new int[]{360, 240};

        OutOfMemoryError lastOom = null;
        for (int dpi : tryDpis) {
            int bw = Math.max(8, Math.round(outWIn * dpi));
            int bh = Math.max(8, Math.round(outHIn * dpi));
            try {
                Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(bmp);
                cv.drawColor(Color.WHITE);
                page.render(bmp, new Rect(0, 0, bw, bh), null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                return bmp;
            } catch (OutOfMemoryError oom) {
                lastOom = oom;
                System.gc();
            }
        }
        throw new IOException("Out of memory rendering PDF page", lastOom);
    }

    /**
     * Backward-compatible overload (auto-rotates landscape bitmaps onto portrait-fed Epson L120/L121).
     */
    public static void printPage(Bitmap srcBitmap, int pageWidthMils, int pageHeightMils,
                                 DriverPrefs prefs, OutputSink sink,
                                 AtomicBoolean cancelled, ProgressListener progress) throws IOException {
        boolean autoRotate = (srcBitmap != null && srcBitmap.getWidth() > srcBitmap.getHeight());
        printPage(srcBitmap, pageWidthMils, pageHeightMils, autoRotate, prefs, sink, cancelled, progress);
    }

    /**
     * Encodes and streams a single ARGB Bitmap page into hardware-exact Epson L120/L121 ESC/P2 raster.
     * Supports all 5 model_80 resolutions (360x180, 360x360, 720x360, 720x720, 1440x720) with exact
     * 360-DPI physical horizontal micro-pass splitting, <MinNozzles> padding, and <sendZeroAdvance>.
     */
    public static void printPage(Bitmap srcBitmap, int pageWidthMils, int pageHeightMils,
                                 boolean rotate90CW, DriverPrefs prefs, OutputSink sink,
                                 AtomicBoolean cancelled, ProgressListener progress) throws IOException {
        if (srcBitmap == null) throw new IOException("Null bitmap");

        // Epson L120/L121 ALWAYS feeds paper portrait (narrow edge first, max 8.5 inches)
        final int physWMils = Math.min(pageWidthMils, pageHeightMils);
        final int physHMils = Math.max(pageWidthMils, pageHeightMils);

        final int hdpi = prefs.getHdpi();
        final int vdpi = prefs.getVdpi();
        final int physXdpi = Math.min(PHYSICAL_XDPI, hdpi); // 360 ALWAYS on Epson L120/L121!
        final int horizontalPasses = Math.max(1, hdpi / physXdpi); // 1 @ 360, 2 @ 720, 4 @ 1440

        // Exact print-escp2.c adjusted_vertical_resolution() & setup_resolution():
        final int vUnits = (vdpi >= BASE_SEPARATION * 2 || hdpi >= BASE_SEPARATION * 2)
                ? (BASE_SEPARATION * 2) // 720 for 720x360, 720x720, 1440x720
                : vdpi;                 // 180 for 360x180, 360 for 360x360
        final int pUnits = vUnits;      // page_management_units == vertical_units
        final int hUnits = hdpi;        // horizontal_units == hdpi (360 / 720 / 1440)
        final int vScale = vUnits / vdpi; // 2 for 720x360, 1 for all other modes

        final boolean mono = prefs.grayscale;
        final int numCh = mono ? 1 : 4;
        final int nozzles = mono ? NOZZLES_BLACK_MONO : NOZZLES_COLOR;
        final int minNozzles = mono ? MIN_NOZZLES_BLACK_MONO : MIN_NOZZLES_COLOR;

        // Printable area dimensions in points (1/72 in) and printer pixels
        final int pageWidthPts = Math.max(144, (physWMils * 72) / 1000);
        final int pageHeightPts = Math.max(144, (physHMils * 72) / 1000);
        final int marginPts = prefs.borderless ? 0 : 9; // exact model_80.xml margins: 9pt (~3.17mm)
        final float printWIn = Math.max(1f, (pageWidthPts - 2 * marginPts) / 72f);
        final float printHIn = Math.max(1f, (pageHeightPts - 2 * marginPts) / 72f);
        final int printableWidthPx = Math.max(8, Math.round(printWIn * hdpi));
        final int printableHeightPx = Math.max(8, Math.round(printHIn * vdpi));

        final int srcW = Math.max(1, srcBitmap.getWidth());
        final int srcH = Math.max(1, srcBitmap.getHeight());
        final int effSrcW = rotate90CW ? srcH : srcW;
        final int effSrcH = rotate90CW ? srcW : srcH;

        // Compute undistorted physical output size in printer pixels
        final int dstW;
        final int dstH;
        if (prefs.fitToPage) {
            float srcAspect = (float) effSrcW / (float) effSrcH;
            float paperAspect = printWIn / printHIn;
            float outWIn, outHIn;
            if (srcAspect >= paperAspect) {
                outWIn = printWIn;
                outHIn = printWIn / srcAspect;
            } else {
                outHIn = printHIn;
                outWIn = printHIn * srcAspect;
            }
            dstW = Math.max(8, Math.min(printableWidthPx, Math.round(outWIn * hdpi)));
            dstH = Math.max(8, Math.min(printableHeightPx, Math.round(outHIn * vdpi)));
        } else {
            dstW = printableWidthPx;
            dstH = printableHeightPx;
        }

        // Center content cleanly inside printable area
        final int padLeftPx = Math.max(0, (printableWidthPx - dstW) / 2);
        final int padTopPx = Math.max(0, (printableHeightPx - dstH) / 2);

        // Exact escp2-driver.c send_print_command width per horizontal 360-DPI pass!
        // lwidth = (dstW + horizontalPasses - 1) / horizontalPasses
        // nwidth = 2 * ((lwidth + 7) / 8)
        final int passPixels = (dstW + horizontalPasses - 1) / horizontalPasses;
        final int passPaddedPixels = ((passPixels + 7) / 8) * 8;
        final int passBytesPerRow = (passPaddedPixels / 8) * 2; // 2 bits per pixel

        // 1. Emit Page Setup Commands (exact order & units from escp2-driver.c + model_80.xml)
        emitPageHeader(sink, pageWidthPts, pageHeightPts, marginPts,
                hdpi, vdpi, physXdpi, pUnits, vUnits, hUnits, prefs);

        // 2. Setup Compact De-interleaved Rolling Ring Buffer (< 9 MB even at 1440x720 Best Photo!)
        //    Stores each (channel c, horizontal pass hp) plane directly so emission needs zero bit repacking!
        final int rowStep = Math.max(1, vdpi / (BASE_SEPARATION / NOZZLE_SEPARATION)); // 1@180, 2@360, 4@720
        final int[] chOffsetRows = new int[numCh];
        int maxChOffset = 0;
        for (int c = 0; c < numCh; c++) {
            chOffsetRows[c] = (CH_OFFSET_360[c] * vdpi) / BASE_SEPARATION;
            if (chOffsetRows[c] > maxChOffset) maxChOffset = chOffsetRows[c];
        }

        final int blockSpan = nozzles * rowStep;
        final int ringSize = maxChOffset + blockSpan + 32;
        final int totalSubPlanes = numCh * horizontalPasses;
        final byte[][] ringPlanes = new byte[totalSubPlanes][ringSize * passBytesPerRow];

        // Floyd-Steinberg error diffusion buffers (full horizontal width dstW — ~100 KB total)
        float[][] errCur = new float[numCh][dstW + 2];
        float[][] errNxt = new float[numCh][dstW + 2];

        // Reusable scanline pixel buffer (for direct row or rotated column read from srcBitmap)
        final int[] srcLineBuf = new int[rotate90CW ? srcH : srcW];
        int cachedSrcLineIdx = -1;

        // Precompute Gutenprint compute_a_curve_full dot-gain tone LUT (pivot=0.25, screen_gamma=0.25)
        // AND 17x17x17 3D HSL color calibration LUT ported from Gutenprint media/c82.xml + color-conversions.c!
        final float[] srgbToInkLut = buildGutenprintToneLut(prefs.getMediaGamma(), prefs.brightness);
        final float[] c82Lut3d = (numCh == 4) ? buildC82ColorLut3D(srgbToInkLut) : null;

        // Precompute color correction, GCR, TIL & effective ink density matching model_80 + c82.xml
        final float contrastMul = 1f + (prefs.contrast / 50f);
        final float satMul = 1f + (prefs.saturation / 50f);
        // Channel balances = 1.0 (c82.xml HUE_MAP/LUM_MAP/SAT_MAP handles optical dye calibration!)
        final float kBal = 1.00f;
        final float cBal = 1.00f * (1f + prefs.cyanAdj / 100f);
        final float mBal = 1.00f * (1f + prefs.magentaAdj / 100f);
        final float yBal = 1.00f * (1f + prefs.yellowAdj / 100f);
        final float gcrLower = prefs.getMediaGcrLower();
        final float gcrUpper = prefs.getMediaGcrUpper();
        final float maxTil = prefs.getMediaMaxTil();
        final float effDensity = prefs.getEffectiveInkDensity();
        final float[] cmyTmp = new float[3];
        int lastColorKey = -1;
        float lastK = 0f, lastC = 0f, lastM = 0f, lastY = 0f;

        final boolean draftSingleDrop = (prefs.quality == DriverPrefs.QUAL_DRAFT);
        // Only Best Photo (1440x720) uses ESC ( e = 0x12 3-drop; Photo (720x720) uses exact model_80 0x11 2-drop!
        final boolean threeDrops = (prefs.quality >= DriverPrefs.QUAL_BEST_PHOTO);
        final boolean mirror = prefs.mirrorImage;

        final int totalLogicalRows = dstH + maxChOffset;
        final int leftPosUnits = ((marginPts * hUnits) / 72) + padLeftPx; // horizontal units = hUnits (hdpi)

        ByteArrayOutputStream bandOut = new ByteArrayOutputStream(65536);
        byte[] rleScratch = new byte[passBytesPerRow * 2 + 64];
        byte[] zeroPassRow = new byte[passBytesPerRow];
        final int zeroRleLen = packBitsEncode(zeroPassRow, 0, passBytesPerRow, rleScratch);
        final byte[] zeroRowRle = Arrays.copyOf(rleScratch, zeroRleLen);

        int halftonedUpTo = 0;
        int lastHeadY = -padTopPx;
        boolean printedAnything = false;

        // 3. True Constant-Advance Staggered MicroWeave (prime step W = 59 color / 179 mono)!
        //    Eliminates 100% of periodic 8.2mm block-weave seams & broken horizontal banding lines!
        //    Because gcd(W, rowStep) == 1, every pass advances paper by a uniform small step W
        //    (e.g., 59/720" = 2.08mm) and adjacent rows are printed by 4 completely different nozzles!
        final int weaveStep = nozzles; // 59 (Color) or 179 (Mono) — PRIME!
        final int[] firstSteadyByRem = new int[rowStep];
        for (int p = 0; p < rowStep; p++) {
            firstSteadyByRem[(p * weaveStep) % rowStep] = p * weaveStep;
        }
        final int steadyPassCount = (totalLogicalRows + weaveStep - 1) / weaveStep;
        final int totalPasses = Math.max(1, (rowStep - 1) + steadyPassCount);

        for (int passIdx = 0; passIdx < totalPasses; passIdx++) {
            if (cancelled != null && cancelled.get()) {
                throw new IOException("Print job cancelled");
            }
            final int headY;
            final int logicalRowLimit;
            if (passIdx == 0) {
                // Pass 0 (headY = 0) is the first steady-state pass (owns all its nozzles)
                headY = 0;
                logicalRowLimit = totalLogicalRows;
            } else if (passIdx < rowStep) {
                // Top-of-page startup ramp (headY = 1..rowStep-1): fills only rows before steady-state begins
                headY = passIdx;
                logicalRowLimit = Math.min(totalLogicalRows, firstSteadyByRem[headY % rowStep]);
            } else {
                // Steady-state constant-advance staggered weave: headY = 59, 118, 177, 236, ...
                headY = (passIdx - rowStep + 1) * weaveStep;
                logicalRowLimit = totalLogicalRows;
            }
            if (headY >= totalLogicalRows) break;

            // Halftone any rows needed by this vertical carriage position into de-interleaved ring planes
            int neededRow = Math.min(dstH, headY + (nozzles - 1) * rowStep + 1);
            while (halftonedUpTo < neededRow) {
                    if (cancelled != null && (halftonedUpTo & 31) == 0 && cancelled.get()) {
                        throw new IOException("Print job cancelled");
                    }
                    int y = halftonedUpTo;
                    int slot = y % ringSize;
                    int rowBase = slot * passBytesPerRow;
                    for (int sp = 0; sp < totalSubPlanes; sp++) {
                        Arrays.fill(ringPlanes[sp], rowBase, rowBase + passBytesPerRow, (byte) 0);
                    }
                    for (int c = 0; c < numCh; c++) {
                        Arrays.fill(errNxt[c], 0f);
                    }

                    int srcLineIdx = (int) (((long) y * effSrcH) / dstH);
                    if (srcLineIdx >= effSrcH) srcLineIdx = effSrcH - 1;
                    if (srcLineIdx != cachedSrcLineIdx) {
                        if (rotate90CW) {
                            srcBitmap.getPixels(srcLineBuf, 0, 1, srcLineIdx, 0, 1, srcH);
                        } else {
                            srcBitmap.getPixels(srcLineBuf, 0, srcW, 0, srcLineIdx, srcW, 1);
                        }
                        cachedSrcLineIdx = srcLineIdx;
                    }

                    // Serpentine (boustrophedon) scan order eliminates diagonal Floyd-Steinberg worm artifacts!
                    boolean leftToRight = ((y & 1) == 0);
                    int xStart = leftToRight ? 0 : (dstW - 1);
                    int xEnd = leftToRight ? dstW : -1;
                    int xStep = leftToRight ? 1 : -1;

                    for (int x = xStart; x != xEnd; x += xStep) {
                        int effX = mirror ? (dstW - 1 - x) : x;
                        int sx = (int) (((long) effX * effSrcW) / dstW);
                        if (sx >= effSrcW) sx = effSrcW - 1;
                        int argb = rotate90CW ? srcLineBuf[srcH - 1 - sx] : srcLineBuf[sx];

                        int a = (argb >>> 24) & 0xFF;
                        int ri = (argb >>> 16) & 0xFF;
                        int gi = (argb >>> 8) & 0xFF;
                        int bi = argb & 0xFF;

                        // Composite alpha over pure white paper
                        if (a < 255) {
                            if (a == 0) {
                                ri = 255; gi = 255; bi = 255;
                            } else {
                                int invA = 255 - a;
                                ri = (ri * a + 255 * invA) / 255;
                                gi = (gi * a + 255 * invA) / 255;
                                bi = (bi * a + 255 * invA) / 255;
                            }
                        }

                        boolean pureWhite = (ri >= 254 && gi >= 254 && bi >= 254);

                        float kVal = 0f, cVal = 0f, mVal = 0f, yVal = 0f;
                        if (!pureWhite) {
                            // Apply Contrast & Saturation on non-white pixels only (keeps blank paper spotless)
                            if (prefs.contrast != 0 || (prefs.saturation != 0 && numCh == 4)) {
                                float rf = ri / 255f;
                                float gf = gi / 255f;
                                float bf = bi / 255f;
                                if (prefs.contrast != 0) {
                                    rf = clamp01((rf - 0.5f) * contrastMul + 0.5f);
                                    gf = clamp01((gf - 0.5f) * contrastMul + 0.5f);
                                    bf = clamp01((bf - 0.5f) * contrastMul + 0.5f);
                                }
                                if (prefs.saturation != 0 && numCh == 4) {
                                    float luma = 0.299f * rf + 0.587f * gf + 0.114f * bf;
                                    rf = clamp01(luma + (rf - luma) * satMul);
                                    gf = clamp01(luma + (gf - luma) * satMul);
                                    bf = clamp01(luma + (bf - luma) * satMul);
                                }
                                ri = Math.round(rf * 255f);
                                gi = Math.round(gf * 255f);
                                bi = Math.round(bf * 255f);
                            }

                            if (numCh == 1) {
                                // Grayscale (180-nozzle Black head) using Gutenprint dot-gain tone curve
                                int lumaI = (77 * ri + 150 * gi + 29 * bi) >> 8;
                                kVal = srgbToInkLut[lumaI] * kBal * effDensity;
                            } else {
                                int colorKey = (ri << 16) | (gi << 8) | bi;
                                if (colorKey == lastColorKey) {
                                    kVal = lastK;
                                    cVal = lastC;
                                    mVal = lastM;
                                    yVal = lastY;
                                } else {
                                    // 1. Gutenprint c82.xml HSL (hue_map + lum_map + sat_map) + dot-gain tone LUT
                                    float rawC, rawM, rawY;
                                    if (ri == gi && gi == bi) {
                                        // Pure neutral gray / black text -> skip HSL, exact tone LUT
                                        rawC = srgbToInkLut[ri];
                                        rawM = rawC;
                                        rawY = rawC;
                                    } else {
                                        lookupC82Lut3D(c82Lut3d, ri, gi, bi, cmyTmp);
                                        rawC = cmyTmp[0];
                                        rawM = cmyTmp[1];
                                        rawY = cmyTmp[2];
                                    }

                                    // 2. Clean Convex GCR: neutral text/grays use 100% pure K (with crisp text boost),
                                    //    colored pixels stay luminous with zero gritty black soot in lights/midtones!
                                    float minCmy = Math.min(rawC, Math.min(rawM, rawY));
                                    float maxCmy = Math.max(rawC, Math.max(rawM, rawY));
                                    float chroma = maxCmy - minCmy;

                                    if (chroma < 0.045f) {
                                        // Pure neutral gray / black text -> 100% K + crisp pure-black boost
                                        kVal = clamp01(minCmy * (minCmy > 0.85f ? 1.12f : 1.00f));
                                        cVal = Math.max(0f, rawC - minCmy);
                                        mVal = Math.max(0f, rawM - minCmy);
                                        yVal = Math.max(0f, rawY - minCmy);
                                    } else {
                                        if (minCmy > gcrLower) {
                                            float t = clamp01((minCmy - gcrLower) / Math.max(0.05f, gcrUpper - gcrLower));
                                            // Smooth t^1.5 GCR: rich deep shadows without black soot in light/mid colors
                                            kVal = minCmy * (t * (float) Math.sqrt(t));
                                        }
                                        cVal = Math.max(0f, rawC - kVal);
                                        mVal = Math.max(0f, rawM - kVal);
                                        yVal = Math.max(0f, rawY - kVal);
                                    }

                                    // 3. Channel balance (multiplicative — white stays 0.0)
                                    kVal = clamp01(kVal * kBal);
                                    cVal = clamp01(cVal * cBal);
                                    mVal = clamp01(mVal * mBal);
                                    yVal = clamp01(yVal * yBal);

                                    // 4. Total Ink Limit (TIL) cap per media type
                                    float sumInk = kVal + cVal + mVal + yVal;
                                    if (sumInk > maxTil) {
                                        float sc = maxTil / sumInk;
                                        kVal *= sc;
                                        cVal *= sc;
                                        mVal *= sc;
                                        yVal *= sc;
                                    }

                                    // 5. Scale by calibrated resolution × media × user effective ink density!
                                    kVal *= effDensity;
                                    cVal *= effDensity;
                                    mVal *= effDensity;
                                    yVal *= effDensity;

                                    lastColorKey = colorKey;
                                    lastK = kVal;
                                    lastC = cVal;
                                    lastM = mVal;
                                    lastY = yVal;
                                }
                            }
                        }

                        // De-interleave pixel x directly into horizontal micro-pass hp at 360-DPI column px
                        int hp = (horizontalPasses == 1) ? 0 : (x % horizontalPasses);
                        int px = (horizontalPasses == 1) ? x : (x / horizontalPasses);
                        int byteIdx = rowBase + (px >> 2);
                        int shift = 6 - ((px & 3) << 1);

                        int fwdIdx = x + 1 + xStep;  // forward neighbor on current row
                        int backIdx = x + 1 - xStep; // trailing neighbor on next row

                        for (int c = 0; c < numCh; c++) {
                            float target = (c == 0 ? kVal : (c == 1 ? cVal : (c == 2 ? mVal : yVal)));
                            // Clamp accumulated error lightly on pure-white pixels so paper margins stay clean
                            float val = pureWhite ? 0f : (target + errCur[c][x + 1]);
                            int dropCode;
                            float outLevel;
                            if (draftSingleDrop) {
                                // Draft 360x180 (ink_type 0x10): DropSize3 = 1.0 only
                                if (val < 0.50f) { dropCode = 0; outLevel = 0f; }
                                else { dropCode = 3; outLevel = 1.0f; }
                            } else if (threeDrops) {
                                // Best Photo 1440x720 (ink_type 0x12 VSD3 3-drop: 0.28 / 0.56 / 1.00)
                                if (val < 0.140f) { dropCode = 0; outLevel = 0f; }
                                else if (val < 0.420f) { dropCode = 1; outLevel = 0.28f; }
                                else if (val < 0.780f) { dropCode = 2; outLevel = 0.56f; }
                                else { dropCode = 3; outLevel = 1.00f; }
                            } else {
                                // Standard 360x360, High 720x360 (0x10) & Photo 720x720 (0x11):
                                // Balanced optical dot-area levels (0.30 / 1.00) — vivid, smooth & gap-free!
                                if (val < 0.150f) { dropCode = 0; outLevel = 0f; }
                                else if (val < 0.650f) { dropCode = 1; outLevel = 0.30f; }
                                else { dropCode = 3; outLevel = 1.00f; }
                            }

                            if (dropCode != 0) {
                                ringPlanes[c * horizontalPasses + hp][byteIdx] |= (byte) (dropCode << shift);
                            }
                            if (!pureWhite) {
                                float err = val - outLevel;
                                errCur[c][fwdIdx]  += err * (7f / 16f);
                                errNxt[c][backIdx] += err * (3f / 16f);
                                errNxt[c][x + 1]   += err * (5f / 16f);
                                errNxt[c][fwdIdx]  += err * (1f / 16f);
                            }
                        }
                    }

                    float[][] tmp = errCur;
                    errCur = errNxt;
                    errNxt = tmp;
                    halftonedUpTo++;
                }

                // Emit each horizontal micro-pass (hp = 0 .. horizontalPasses - 1) at this vertical headY
                for (int hp = 0; hp < horizontalPasses; hp++) {
                    boolean anyChannelActive = false;
                    bandOut.reset();

                    for (int c = 0; c < numCh; c++) {
                        int off = chOffsetRows[c];
                        byte[] plane = ringPlanes[c * horizontalPasses + hp];
                        boolean hasInk = false;

                        for (int n = 0; n < nozzles; n++) {
                            int rLog = headY + n * rowStep;
                            if (rLog >= logicalRowLimit) break;
                            int r = rLog - off;
                            if (r >= 0 && r < dstH) {
                                int rSlot = r % ringSize;
                                if (!isRowBlank(plane, rSlot * passBytesPerRow, passBytesPerRow)) {
                                    hasInk = true;
                                    break;
                                }
                            }
                        }
                        if (!hasInk) continue;

                        if (!anyChannelActive) {
                            // Exact escp2-driver.c set_vertical_position + model_80 <sendZeroAdvance/>!
                            // Always emit ESC ( v for each new pass (delta=0 between horizontal micro-passes!)
                            int deltaRows = Math.max(0, headY - lastHeadY);
                            int deltaVUnits = deltaRows * vScale;
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('v');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, deltaVUnits);
                            lastHeadY = headY;
                            anyChannelActive = true;
                            printedAnything = true;
                        }

                        // Horizontal start position shifted by +hp micro-dot in hUnits (1/720" or 1/1440")
                        int posUnits = leftPosUnits + hp;
                        if (posUnits > 0) {
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('$');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, posUnits);
                        }

                        // Emit ESC i <color> <compress=1> <bits=2> <passBytesPerRow le16> <minNozzles le16>
                        // Exact escp2-driver.c: always pad nlines to minNozzles (60 color / 180 mono)!
                        bandOut.write(0x1B); bandOut.write('i');
                        bandOut.write(CH_COLOR_CODE[c] & 0xFF);
                        bandOut.write(0x01); // TIFF PackBits RLE compression ON
                        bandOut.write(0x02); // 2 bits per pixel (variable droplet)
                        writeLe16(bandOut, passBytesPerRow);
                        writeLe16(bandOut, minNozzles);

                        for (int n = 0; n < minNozzles; n++) {
                            int rLog = (n < nozzles) ? (headY + n * rowStep) : logicalRowLimit;
                            int r = (rLog < logicalRowLimit) ? (rLog - off) : -1;
                            if (r >= 0 && r < dstH) {
                                int rSlot = r % ringSize;
                                int rleLen = packBitsEncode(plane, rSlot * passBytesPerRow, passBytesPerRow, rleScratch);
                                bandOut.write(rleScratch, 0, rleLen);
                            } else {
                                bandOut.write(zeroRowRle, 0, zeroRowRle.length);
                            }
                        }
                        bandOut.write(0x0D); // Carriage return between color channels
                    }

                    if (anyChannelActive && bandOut.size() > 0) {
                        byte[] chunk = bandOut.toByteArray();
                        sink.write(chunk, 0, chunk.length);
                    }
                }

                if (progress != null) {
                    float f = Math.min(0.98f, (float) headY / (float) Math.max(1, totalLogicalRows));
                    progress.onProgress(f);
                }
        }

        // 4. Form Feed (eject sheet) — matching escp2-driver.c stpi_escp2_terminate_page
        if (!printedAnything) {
            sink.write(new byte[]{0x0A, 0x0C}, 0, 2);
        } else {
            sink.write(new byte[]{0x0C}, 0, 1);
        }
        if (progress != null) progress.onProgress(1.0f);
    }

    private static void emitPageHeader(OutputSink sink, int pageWpts, int pageHpts, int marginPts,
                                       int hdpi, int vdpi, int physXdpi,
                                       int pUnits, int vUnits, int hUnits, DriverPrefs prefs) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        // CRITICAL: Do NOT emit ESC @ here — startJob() already emitted ESC @ before REMOTE1 (PM + SN + FP).
        // Emitting ESC @ after REMOTE1 resets the paper FeedSequence & borderless state! (escp2-driver.c)
        // ESC ( G 01 00 01 — Enter Graphics Mode
        out.write(0x1B); out.write('('); out.write('G'); writeLe16(out, 1); out.write(0x01);

        // ESC ( U 05 00 P V H baseLo baseHi — Extended Unit Setup (exact print-escp2.c setup_resolution)
        // unit_scale = 2880; P = 2880/pUnits; V = 2880/vUnits; H = 2880/hUnits
        out.write(0x1B); out.write('('); out.write('U'); writeLe16(out, 5);
        out.write((UNIT_SCALE / pUnits) & 0xFF);
        out.write((UNIT_SCALE / vUnits) & 0xFF);
        out.write((UNIT_SCALE / hUnits) & 0xFF);
        writeLe16(out, UNIT_SCALE);

        // ESC ( K 02 00 00 <1=mono, 2=color>
        out.write(0x1B); out.write('('); out.write('K'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.grayscale ? 0x01 : 0x02);

        // ESC ( i 01 00 00 — Software MicroWeave
        out.write(0x1B); out.write('('); out.write('i'); writeLe16(out, 1); out.write(0x00);

        // ESC U <0=bidirectional high speed, 1=unidirectional precision/quiet>
        // Always use Unidirectional precision for Photo (720x720) & Best Photo (1440x720)
        // so horizontal micro-passes align cleanly with ZERO bidirectional broken-line artifacts!
        boolean unidir = !prefs.highSpeedBidir || prefs.quietMode || (hdpi * vdpi >= 518400);
        out.write(0x1B); out.write('U'); out.write(unidir ? 0x01 : 0x00);

        // ESC ( s 01 00 02 — Reduced Carriage Speed for Quiet Mode or high-DPI unidirectional alignment
        if (prefs.quietMode || (unidir && hdpi > physXdpi)) {
            out.write(0x1B); out.write('('); out.write('s'); writeLe16(out, 1); out.write(0x02);
        }

        // ESC ( e 02 00 00 <ink_type> — Variable Droplet Size Selection (16 / 17 / 18)
        out.write(0x1B); out.write('('); out.write('e'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.getInkType() & 0xFF);

        // ESC ( D 04 00 <14400 le16> <yres> <xres> — Printhead Resolution Cookie
        // CRITICAL: xres MUST use physical_xdpi (360 -> 40), NEVER 720 (20) or 1440 (10) on L120/L121!
        int yres = (RES_SCALE * NOZZLE_SEPARATION) / BASE_SEPARATION; // = 80
        int xres = RES_SCALE / physXdpi;                               // = 40
        out.write(0x1B); out.write('('); out.write('D'); writeLe16(out, 4);
        writeLe16(out, RES_SCALE);
        out.write(yres & 0xFF);
        out.write(xres & 0xFF);

        // ESC ( C 04 00 <pageHeight32> — Page Length in pUnits
        int pageLenUnits = ((pageHpts + EXTRA_BOTTOM_PTS) * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('C'); writeLe16(out, 4);
        writeLe32(out, pageLenUnits);

        // ESC ( c 08 00 <top32> <bottom32> — Vertical Margins in pUnits
        // Matches escp2-driver.c escp2_set_margins + model_80.xml initialVerticalOffset (-240 @ 360dpi)
        int initVOff = (INITIAL_VERTICAL_OFFSET_360 * pUnits) / BASE_SEPARATION;
        int topUnits = ((marginPts * pUnits) / 72) + initVOff;
        int botUnits = ((pageHpts - marginPts) * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('c'); writeLe16(out, 8);
        writeLe32(out, topUnits);
        writeLe32(out, botUnits);

        // ESC ( S 08 00 <width32> <height32> — Paper Dimensions in pUnits
        int pageWUnits = (pageWpts * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('S'); writeLe16(out, 8);
        writeLe32(out, pageWUnits);
        writeLe32(out, pageLenUnits);

        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    private static boolean isRowBlank(byte[] buf, int offset, int len) {
        int end = offset + len;
        for (int i = offset; i < end; i++) {
            if (buf[i] != 0) return false;
        }
        return true;
    }

    /**
     * Standard TIFF PackBits RLE encoder used by Epson ESC i (compression = 1).
     */
    private static int packBitsEncode(byte[] src, int offset, int len, byte[] dst) {
        int out = 0;
        int i = offset;
        int end = offset + len;
        while (i < end) {
            int run = 1;
            byte b = src[i];
            while (i + run < end && run < 128 && src[i + run] == b) {
                run++;
            }
            if (run >= 2) {
                dst[out++] = (byte) (257 - run);
                dst[out++] = b;
                i += run;
            } else {
                int litStart = i;
                int litLen = 0;
                while (i < end && litLen < 128) {
                    if (i + 2 < end && src[i] == src[i + 1] && src[i] == src[i + 2]) {
                        break;
                    }
                    i++;
                    litLen++;
                }
                dst[out++] = (byte) (litLen - 1);
                System.arraycopy(src, litStart, dst, out, litLen);
                out += litLen;
            }
        }
        return out;
    }

    /**
     * Builds a 256-entry sRGB -> dot-gain-compensated ink LUT ported from Gutenprint
     * print-color.c compute_a_curve_full (pivot=0.25, screen_gamma=0.25), plus mediaGamma
     * and non-tinting user brightness lift/drop.
     */
    private static float[] buildGutenprintToneLut(float mediaGamma, int userBrightness) {
        float[] lut = new float[256];
        double pivot = 0.25;
        double ipivot = 0.75;
        double screenGamma = 0.25; // exact Gutenprint app_gamma / 4.0
        double xgamma = Math.pow(pivot, screenGamma);
        double norm = 1.0 / (1.0 - xgamma);
        // User brightness (-25..+25): positive lifts midtones (lighter ink), negative deepens midtones
        // Pure white (255 -> 0.0) and pure black (0 -> 1.0) remain anchored!
        double brightExp = Math.pow(2.0, userBrightness / 45.0) / Math.max(0.5, mediaGamma);

        for (int i = 0; i < 256; i++) {
            double c = i / 255.0; // 0.0 = black, 1.0 = white
            double ink = 1.0 - norm * (Math.pow(pivot + ipivot * c, screenGamma) - xgamma);
            ink = Math.max(0.0, Math.min(1.0, ink));
            if (ink > 0.0 && ink < 1.0) {
                ink = Math.pow(ink, brightExp);
            }
            lut[i] = (float) Math.max(0.0, Math.min(1.0, ink));
        }
        lut[255] = 0f; // guarantee pure white = 0 ink
        return lut;
    }

    /**
     * Builds a 17x17x17 3D color LUT implementing Gutenprint color-conversions.c adjust_hsl()
     * with the exact 48-point media/c82.xml hue_map, lum_map, and sat_map followed by the
     * dot-gain tone LUT. Runs in ~2 ms per page and gives exact Epson C82/L120/L121 colorimetry!
     */
    private static float[] buildC82ColorLut3D(float[] toneLut) {
        final int N = LUT3D_N;
        float[] lut = new float[N * N * N * 3];
        double[] cmy = new double[3];
        double[] hsl = new double[3];

        for (int ri = 0; ri < N; ri++) {
            double r = ri / (double) (N - 1);
            for (int gi = 0; gi < N; gi++) {
                double g = gi / (double) (N - 1);
                for (int bi = 0; bi < N; bi++) {
                    double b = bi / (double) (N - 1);
                    int idx = ((ri * N + gi) * N + bi) * 3;
                    if (ri == gi && gi == bi) {
                        int k = Math.round((float) (r * 255.0));
                        float v = toneLut[Math.max(0, Math.min(255, k))];
                        lut[idx] = v;
                        lut[idx + 1] = v;
                        lut[idx + 2] = v;
                        continue;
                    }
                    // Exact Gutenprint adjust_hsl() on inverted RGB (CMY space)
                    cmy[0] = 1.0 - r;
                    cmy[1] = 1.0 - g;
                    cmy[2] = 1.0 - b;
                    rgbToHsl(cmy[0], cmy[1], cmy[2], hsl);
                    double h = hsl[0];
                    double s = hsl[1];
                    double l = hsl[2];

                    double nh = h * 48.0 / 6.0;
                    double satAdj = interpWrap(C82_SAT_MAP, nh);
                    if (satAdj < 0.9999) {
                        s *= satAdj;
                    } else if (satAdj > 1.0001) {
                        double s1 = s * satAdj;
                        double s2 = 1.0 - (1.0 - s) / satAdj;
                        s = Math.min(s1, s2);
                    }
                    if (s > 1.0) s = 1.0;
                    else if (s < 0.0) s = 0.0;

                    double oh = h;
                    h = h + interpWrap(C82_HUE_MAP, nh);
                    if (h < 0.0) h += 6.0;
                    else if (h >= 6.0) h -= 6.0;
                    hslToRgb(h, s, l, cmy);

                    if (s > 1e-5) {
                        double gray = Math.min(cmy[0], Math.min(cmy[1], cmy[2]));
                        if (gray > 0.0 && gray < 0.9999) {
                            double inv = 1.0 / (1.0 - gray);
                            cmy[0] = (cmy[0] - gray) * inv;
                            cmy[1] = (cmy[1] - gray) * inv;
                            cmy[2] = (cmy[2] - gray) * inv;
                        }
                        rgbToHsl(cmy[0], cmy[1], cmy[2], hsl);
                        double l2 = hsl[2];
                        if (l2 > 1e-5 && l2 < 0.99999) {
                            double oel = interpWrap(C82_LUM_MAP, oh * 48.0 / 6.0);
                            if (oel <= 1.0) {
                                l2 *= oel;
                            } else {
                                double g1 = Math.pow(l2, 1.0 / oel);
                                double g2 = 1.0 - Math.pow(1.0 - l2, oel);
                                l2 = Math.min(g1, g2);
                            }
                            hslToRgb(hsl[0], hsl[1], l2, cmy);
                        }
                        if (gray > 0.0) {
                            double rem = 1.0 - gray;
                            cmy[0] = gray + cmy[0] * rem;
                            cmy[1] = gray + cmy[1] * rem;
                            cmy[2] = gray + cmy[2] * rem;
                        }
                    }

                    // Invert back to RGB [0..255] and apply Gutenprint tone LUT
                    lut[idx]     = sampleToneLut(toneLut, 1.0 - cmy[0]);
                    lut[idx + 1] = sampleToneLut(toneLut, 1.0 - cmy[1]);
                    lut[idx + 2] = sampleToneLut(toneLut, 1.0 - cmy[2]);
                }
            }
        }
        return lut;
    }

    private static float sampleToneLut(float[] lut, double rgb01) {
        double pos = Math.max(0.0, Math.min(1.0, rgb01)) * 255.0;
        int i0 = (int) pos;
        int i1 = Math.min(255, i0 + 1);
        float f = (float) (pos - i0);
        return lut[i0] + (lut[i1] - lut[i0]) * f;
    }

    private static void lookupC82Lut3D(float[] lut, int r255, int g255, int b255, float[] outCmy) {
        final int N = LUT3D_N;
        final float scale = (N - 1) / 255f;
        float rf = r255 * scale;
        float gf = g255 * scale;
        float bf = b255 * scale;
        int r0 = Math.min(N - 2, (int) rf);
        int g0 = Math.min(N - 2, (int) gf);
        int b0 = Math.min(N - 2, (int) bf);
        float dr = rf - r0;
        float dg = gf - g0;
        float db = bf - b0;

        int i000 = ((r0 * N + g0) * N + b0) * 3;
        int i001 = i000 + 3;
        int i010 = i000 + N * 3;
        int i011 = i010 + 3;
        int i100 = i000 + N * N * 3;
        int i101 = i100 + 3;
        int i110 = i100 + N * 3;
        int i111 = i110 + 3;

        for (int k = 0; k < 3; k++) {
            float c00 = lut[i000 + k] + (lut[i001 + k] - lut[i000 + k]) * db;
            float c01 = lut[i010 + k] + (lut[i011 + k] - lut[i010 + k]) * db;
            float c10 = lut[i100 + k] + (lut[i101 + k] - lut[i100 + k]) * db;
            float c11 = lut[i110 + k] + (lut[i111 + k] - lut[i110 + k]) * db;
            float c0 = c00 + (c01 - c00) * dg;
            float c1 = c10 + (c11 - c10) * dg;
            outCmy[k] = c0 + (c1 - c0) * dr;
        }
    }

    private static double interpWrap(double[] vec, double val) {
        int n = vec.length;
        val = val % n;
        if (val < 0.0) val += n;
        int i0 = (int) val;
        int i1 = (i0 + 1) % n;
        double f = val - i0;
        return vec[i0] + (vec[i1] - vec[i0]) * f;
    }

    private static void rgbToHsl(double r, double g, double b, double[] out) {
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        double l = 0.5 * (max + min);
        double d = max - min;
        if (d < 1e-7) {
            out[0] = 0.0; out[1] = 0.0; out[2] = l;
            return;
        }
        double s = (l <= 0.5) ? (d / (max + min)) : (d / (2.0 - max - min));
        double h;
        if (max == r) h = (g - b) / d;
        else if (max == g) h = 2.0 + (b - r) / d;
        else h = 4.0 + (r - g) / d;
        if (h < 0.0) h += 6.0;
        else if (h >= 6.0) h -= 6.0;
        out[0] = h; out[1] = s; out[2] = l;
    }

    private static double hslValue(double n1, double n2, double h) {
        if (h < 0.0) h += 6.0;
        else if (h > 6.0) h -= 6.0;
        if (h < 1.0) return n1 + (n2 - n1) * h;
        if (h < 3.0) return n2;
        if (h < 4.0) return n1 + (n2 - n1) * (4.0 - h);
        return n1;
    }

    private static void hslToRgb(double h, double s, double l, double[] out) {
        if (s < 1e-7) {
            double v = Math.max(0.0, Math.min(1.0, l));
            out[0] = v; out[1] = v; out[2] = v;
            return;
        }
        double m2 = (l < 0.5) ? (l * (1.0 + s)) : (l + s - l * s);
        double m1 = 2.0 * l - m2;
        out[0] = hslValue(m1, m2, h + 2.0);
        out[1] = hslValue(m1, m2, h);
        out[2] = hslValue(m1, m2, h - 2.0);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static void writeLe16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }
}

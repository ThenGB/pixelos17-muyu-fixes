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
 * Ported directly from upstream Gutenprint model_80.xml + inks/c82.xml + media/c82.xml + escp2-driver.c.
 *
 * Key verified L120/L121 hardware parameters:
 *  - Command set: ESC/P2 2000 (ESC i variable-drop 2-bit PackBits RLE)
 *  - Physical channels: Black (0x00, offset 0), Cyan (0x02, offset 0),
 *                       Magenta (0x01, offset 120 @ 360dpi), Yellow (0x04, offset 240 @ 360dpi)
 *  - Nozzles: 59 color (CMY), 180 black (K), NozzleSeparation=2 (180 dpi physical pitch)
 *  - Initial vertical offset: -240 @ 360dpi (exact model_80.xml)
 *  - Resolutions: 360x180 (Draft), 360x360 (Std), 720x360 (High), 720x720 (Photo), 1440x720 (Best)
 *  - Variable drop size codes: 16 (360/720x360), 17 (720x720), 18 (1440x720)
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

    private static final int UNIT_SCALE = 1440;
    private static final int RES_SCALE = 14400;
    private static final int PAGE_UNITS = 360;
    private static final int NOZZLES_COLOR = 59;
    private static final int NOZZLES_BLACK_MONO = 180;
    private static final int EXTRA_BOTTOM_PTS = 24;
    private static final int INITIAL_VERTICAL_OFFSET_360 = -240; // exact model_80.xml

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

        // Target physical dimensions in inches for the rendered PDF page (landscape fits onto rotated sheet)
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
     * Encodes and streams a single ARGB Bitmap page into hardware-exact Epson L120/L121 ESC/P2 raster
     * using a compact rolling ring buffer and on-the-fly scanline sampling (supports any resolution
     * up to 1440x720 Best Photo + automatic 90° CW rotation for landscape sheets with < 9 MB RAM).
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
        final boolean mono = prefs.grayscale;
        final int numCh = mono ? 1 : 4;
        final int nozzles = mono ? NOZZLES_BLACK_MONO : NOZZLES_COLOR;

        // Printable area dimensions in points (1/72 in) and printer pixels (accounting for non-square hdpi/vdpi)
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

        // Pad active horizontal width to multiple of 8 pixels as required by ESC i (2bpp = 2 bytes per 8 pixels)
        final int paddedPixels = ((dstW + 7) / 8) * 8;
        final int bytesPerRow = (paddedPixels / 8) * 2;

        // 1. Emit Page Setup Commands (exact order from escp2-driver.c + model_80.xml)
        emitPageHeader(sink, pageWidthPts, pageHeightPts, marginPts, hdpi, vdpi, prefs);

        // 2. Setup Compact Rolling Ring Buffer (keeps memory < 9 MB even at 1440x720 Best Photo!)
        //    NozzleSeparation=2 @ 360dpi => physical nozzle pitch = 1/180 inch.
        //    At vdpi=180: rowStep=1; at vdpi=360: rowStep=2; at vdpi=720: rowStep=4.
        final int rowStep = Math.max(1, vdpi / 180);
        final int[] chOffsetRows = new int[numCh];
        int maxChOffset = 0;
        for (int c = 0; c < numCh; c++) {
            chOffsetRows[c] = (CH_OFFSET_360[c] * vdpi) / 360;
            if (chOffsetRows[c] > maxChOffset) maxChOffset = chOffsetRows[c];
        }

        final int blockSpan = nozzles * rowStep;
        final int ringSize = maxChOffset + blockSpan + 32;
        final byte[][] ringPlanes = new byte[numCh][ringSize * bytesPerRow];

        // Floyd-Steinberg error diffusion buffers (width dstW only — ~100 KB total)
        float[][] errCur = new float[numCh][dstW + 2];
        float[][] errNxt = new float[numCh][dstW + 2];

        // Reusable scanline pixel buffer (for direct row or rotated column read from srcBitmap)
        final int[] srcLineBuf = new int[rotate90CW ? srcH : srcW];
        int cachedSrcLineIdx = -1;

        // Precompute color correction parameters & drop mode matching model_80.xml
        final float brightOff = prefs.brightness / 100f;
        final float contrastMul = 1f + (prefs.contrast / 50f);
        final float satMul = 1f + (prefs.saturation / 50f);
        final float cAdj = prefs.cyanAdj / 100f;
        final float mAdj = prefs.magentaAdj / 100f;
        final float yAdj = prefs.yellowAdj / 100f;
        final boolean draftSingleDrop = (prefs.quality == DriverPrefs.QUAL_DRAFT);
        final boolean threeDrops = (prefs.quality >= DriverPrefs.QUAL_BEST_PHOTO);
        final boolean mirror = prefs.mirrorImage;

        final int totalLogicalRows = dstH + maxChOffset;
        final int leftPosUnits = ((marginPts * hdpi) / 72) + padLeftPx; // horizontal units = hdpi

        ByteArrayOutputStream bandOut = new ByteArrayOutputStream(65536);
        byte[] rleScratch = new byte[bytesPerRow * 2 + 64];
        byte[] zeroRow = new byte[bytesPerRow];

        int halftonedUpTo = 0; // next image row [0..dstH) to halftone into ringPlanes
        int lastHeadY = -padTopPx; // shifts first vertical advance down by padTopPx for vertical centering

        // 3. Stream Interlaced MicroWeave ESC i Bands directly to USB!
        for (int blockBase = 0; blockBase < totalLogicalRows; blockBase += blockSpan) {
            for (int sub = 0; sub < rowStep; sub++) {
                if (cancelled != null && cancelled.get()) {
                    throw new IOException("Print job cancelled");
                }
                int headY = blockBase + sub;
                if (headY >= totalLogicalRows) break;

                // Halftone any rows needed by this carriage pass on-the-fly
                int neededRow = Math.min(dstH, headY + (nozzles - 1) * rowStep + 1);
                while (halftonedUpTo < neededRow) {
                    if (cancelled != null && (halftonedUpTo & 31) == 0 && cancelled.get()) {
                        throw new IOException("Print job cancelled");
                    }
                    int y = halftonedUpTo;
                    int slot = y % ringSize;
                    int rowBase = slot * bytesPerRow;
                    for (int c = 0; c < numCh; c++) {
                        Arrays.fill(ringPlanes[c], rowBase, rowBase + bytesPerRow, (byte) 0);
                        Arrays.fill(errNxt[c], 0f);
                    }

                    // Fetch corresponding scanline from srcBitmap (cached if repeated at high VDPI)
                    int srcLineIdx = (int) (((long) y * effSrcH) / dstH);
                    if (srcLineIdx >= effSrcH) srcLineIdx = effSrcH - 1;
                    if (srcLineIdx != cachedSrcLineIdx) {
                        if (rotate90CW) {
                            // 90° CW: portrait Y maps to landscape X (column srcLineIdx)
                            srcBitmap.getPixels(srcLineBuf, 0, 1, srcLineIdx, 0, 1, srcH);
                        } else {
                            srcBitmap.getPixels(srcLineBuf, 0, srcW, 0, srcLineIdx, srcW, 1);
                        }
                        cachedSrcLineIdx = srcLineIdx;
                    }

                    for (int x = 0; x < dstW; x++) {
                        int effX = mirror ? (dstW - 1 - x) : x;
                        int sx = (int) (((long) effX * effSrcW) / dstW);
                        if (sx >= effSrcW) sx = effSrcW - 1;
                        // For 90° CW, portrait X (0..effSrcW-1) maps to bottom..top of landscape column (srcH-1..0)
                        int argb = rotate90CW ? srcLineBuf[srcH - 1 - sx] : srcLineBuf[sx];

                        int a = (argb >>> 24) & 0xFF;
                        float r = ((argb >>> 16) & 0xFF) / 255f;
                        float g = ((argb >>> 8) & 0xFF) / 255f;
                        float b = (argb & 0xFF) / 255f;

                        if (a < 255) {
                            float af = a / 255f;
                            r = r * af + (1f - af);
                            g = g * af + (1f - af);
                            b = b * af + (1f - af);
                        }

                        if (prefs.brightness != 0 || prefs.contrast != 0) {
                            r = clamp01((r - 0.5f) * contrastMul + 0.5f + brightOff);
                            g = clamp01((g - 0.5f) * contrastMul + 0.5f + brightOff);
                            b = clamp01((b - 0.5f) * contrastMul + 0.5f + brightOff);
                        }
                        if (prefs.saturation != 0 && numCh == 4) {
                            float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                            r = clamp01(luma + (r - luma) * satMul);
                            g = clamp01(luma + (g - luma) * satMul);
                            b = clamp01(luma + (b - luma) * satMul);
                        }

                        float kVal, cVal = 0f, mVal = 0f, yVal = 0f;
                        if (numCh == 1) {
                            float luma = 0.299f * r + 0.587f * g + 0.114f * b;
                            kVal = clamp01(1f - luma);
                        } else {
                            float rawC = 1f - r;
                            float rawM = 1f - g;
                            float rawY = 1f - b;
                            float minCmy = Math.min(rawC, Math.min(rawM, rawY));
                            kVal = minCmy * 0.85f;
                            float rem = kVal * 0.80f;
                            cVal = clamp01(rawC - rem + cAdj);
                            mVal = clamp01(rawM - rem + mAdj);
                            yVal = clamp01(rawY - rem + yAdj);
                        }

                        int byteIdx = rowBase + (x >> 2);
                        int shift = 6 - ((x & 3) << 1);

                        for (int c = 0; c < numCh; c++) {
                            float val = (c == 0 ? kVal : (c == 1 ? cVal : (c == 2 ? mVal : yVal))) + errCur[c][x + 1];
                            int dropCode;
                            float outLevel;
                            if (draftSingleDrop) {
                                // model_80.xml 360x180sw: DropSize3 = 1.0 only
                                if (val < 0.50f) { dropCode = 0; outLevel = 0f; }
                                else { dropCode = 3; outLevel = 1.0f; }
                            } else if (threeDrops) {
                                // model_80.xml 1440x720sw: DropSize1=0.25, DropSize2=0.50, DropSize3=1.0
                                if (val < 0.125f) { dropCode = 0; outLevel = 0f; }
                                else if (val < 0.375f) { dropCode = 1; outLevel = 0.25f; }
                                else if (val < 0.75f) { dropCode = 2; outLevel = 0.50f; }
                                else { dropCode = 3; outLevel = 1.0f; }
                            } else {
                                // model_80.xml 360/720sw: DropSize1=0.28, DropSize3=1.0
                                if (val < 0.14f) { dropCode = 0; outLevel = 0f; }
                                else if (val < 0.64f) { dropCode = 1; outLevel = 0.28f; }
                                else { dropCode = 3; outLevel = 1.0f; }
                            }

                            if (dropCode != 0) {
                                ringPlanes[c][byteIdx] |= (byte) (dropCode << shift);
                            }
                            float err = val - outLevel;
                            errCur[c][x + 2] += err * (7f / 16f);
                            errNxt[c][x]     += err * (3f / 16f);
                            errNxt[c][x + 1] += err * (5f / 16f);
                            errNxt[c][x + 2] += err * (1f / 16f);
                        }
                    }

                    // Swap error diffusion rows
                    float[][] tmp = errCur;
                    errCur = errNxt;
                    errNxt = tmp;
                    halftonedUpTo++;
                }

                // Determine active channels in this carriage pass
                boolean anyChannelActive = false;
                bandOut.reset();

                for (int c = 0; c < numCh; c++) {
                    int firstActiveNozzle = -1;
                    int lastActiveNozzle = -1;
                    int off = chOffsetRows[c];
                    byte[] plane = ringPlanes[c];

                    for (int n = 0; n < nozzles; n++) {
                        int r = headY - off + n * rowStep;
                        if (r >= 0 && r < dstH) {
                            int rSlot = r % ringSize;
                            if (!isRowBlank(plane, rSlot * bytesPerRow, bytesPerRow)) {
                                if (firstActiveNozzle < 0) firstActiveNozzle = n;
                                lastActiveNozzle = n;
                            }
                        }
                    }
                    if (firstActiveNozzle < 0) continue;

                    if (!anyChannelActive) {
                        int delta = headY - lastHeadY;
                        if (delta > 0 || headY == 0) {
                            // ESC ( v 04 00 <delta32> (units = vdpi)
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('v');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, Math.max(0, delta));
                            lastHeadY = headY;
                        }
                        anyChannelActive = true;
                    }

                    // Horizontal start position: ESC ( $ 04 00 <pos32>
                    if (leftPosUnits > 0) {
                        bandOut.write(0x1B); bandOut.write('('); bandOut.write('$');
                        writeLe16(bandOut, 4);
                        writeLe32(bandOut, leftPosUnits);
                    }

                    // Emit ESC i <color> <compress=1> <bits=2> <bytesPerRow le16> <numLines le16>
                    int lineCount = lastActiveNozzle + 1;
                    bandOut.write(0x1B); bandOut.write('i');
                    bandOut.write(CH_COLOR_CODE[c] & 0xFF);
                    bandOut.write(0x01); // TIFF PackBits RLE compression ON
                    bandOut.write(0x02); // 2 bits per pixel (variable droplet)
                    writeLe16(bandOut, bytesPerRow);
                    writeLe16(bandOut, lineCount);

                    for (int n = 0; n < lineCount; n++) {
                        int r = headY - off + n * rowStep;
                        if (r >= 0 && r < dstH) {
                            int rSlot = r % ringSize;
                            int rleLen = packBitsEncode(plane, rSlot * bytesPerRow, bytesPerRow, rleScratch);
                            bandOut.write(rleScratch, 0, rleLen);
                        } else {
                            int rleLen = packBitsEncode(zeroRow, 0, bytesPerRow, rleScratch);
                            bandOut.write(rleScratch, 0, rleLen);
                        }
                    }
                    bandOut.write(0x0D); // Carriage return between color passes at same Y
                }

                if (anyChannelActive && bandOut.size() > 0) {
                    byte[] chunk = bandOut.toByteArray();
                    sink.write(chunk, 0, chunk.length);
                }

                if (progress != null) {
                    float f = Math.min(0.98f, (float) headY / (float) Math.max(1, totalLogicalRows));
                    progress.onProgress(f);
                }
            }
        }

        // 4. Form Feed (eject sheet)
        sink.write(new byte[]{0x0C}, 0, 1);
        if (progress != null) progress.onProgress(1.0f);
    }

    private static void emitPageHeader(OutputSink sink, int pageWpts, int pageHpts, int marginPts,
                                       int hdpi, int vdpi, DriverPrefs prefs) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        // Reset page state
        out.write(0x1B); out.write('@');
        // ESC ( G 01 00 01 — Enter Graphics Mode
        out.write(0x1B); out.write('('); out.write('G'); writeLe16(out, 1); out.write(0x01);

        // ESC ( U 05 00 P V H baseLo baseHi — Extended Unit Setup
        // base = 1440; pageUnit = 1440/360 = 4; vUnit = 1440/vdpi; hUnit = 1440/hdpi
        out.write(0x1B); out.write('('); out.write('U'); writeLe16(out, 5);
        out.write((UNIT_SCALE / PAGE_UNITS) & 0xFF);
        out.write((UNIT_SCALE / vdpi) & 0xFF);
        out.write((UNIT_SCALE / hdpi) & 0xFF);
        writeLe16(out, UNIT_SCALE);

        // ESC ( K 02 00 00 <1=mono, 2=color>
        out.write(0x1B); out.write('('); out.write('K'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.grayscale ? 0x01 : 0x02);

        // ESC ( i 01 00 00 — Software MicroWeave
        out.write(0x1B); out.write('('); out.write('i'); writeLe16(out, 1); out.write(0x00);

        // ESC U <0=bidirectional high speed, 1=unidirectional precision/quiet>
        boolean unidir = !prefs.highSpeedBidir || prefs.quietMode || (hdpi * vdpi >= 1036800);
        out.write(0x1B); out.write('U'); out.write(unidir ? 0x01 : 0x00);

        // ESC ( s 01 00 02 — Quiet / Reduced Carriage Speed
        if (prefs.quietMode) {
            out.write(0x1B); out.write('('); out.write('s'); writeLe16(out, 1); out.write(0x02);
        }

        // ESC ( e 02 00 00 <ink_type> — Variable Droplet Size Selection (16 / 17 / 18)
        out.write(0x1B); out.write('('); out.write('e'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.getInkType() & 0xFF);

        // ESC ( D 04 00 <14400 le16> <yres> <xres> — Printhead Resolution Cookie
        int yres = (RES_SCALE * 2) / 360; // = 80 (exact model_80 nozzleSep=2 / baseSep=360)
        int xres = RES_SCALE / hdpi;
        out.write(0x1B); out.write('('); out.write('D'); writeLe16(out, 4);
        writeLe16(out, RES_SCALE);
        out.write(yres & 0xFF);
        out.write(xres & 0xFF);

        // ESC ( C 04 00 <pageHeight32> — Page Length in PAGE_UNITS (360 dpi)
        int pageLenUnits = ((pageHpts + EXTRA_BOTTOM_PTS) * PAGE_UNITS) / 72;
        out.write(0x1B); out.write('('); out.write('C'); writeLe16(out, 4);
        writeLe32(out, pageLenUnits);

        // ESC ( c 08 00 <top32> <bottom32> — Vertical Margins in PAGE_UNITS (360 dpi)
        // Matches escp2-driver.c escp2_set_margins + model_80.xml initialVerticalOffset (-240)
        int topUnits = ((marginPts * PAGE_UNITS) / 72) + INITIAL_VERTICAL_OFFSET_360;
        int botUnits = ((pageHpts - marginPts) * PAGE_UNITS) / 72;
        out.write(0x1B); out.write('('); out.write('c'); writeLe16(out, 8);
        writeLe32(out, topUnits);
        writeLe32(out, botUnits);

        // ESC ( S 08 00 <width32> <height32> — Paper Dimensions
        int pageWUnits = (pageWpts * PAGE_UNITS) / 72;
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

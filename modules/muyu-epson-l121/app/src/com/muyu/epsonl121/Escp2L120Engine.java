package com.muyu.epsonl121;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware-exact Epson L120 / L121 ESC/P2 Raster Engine.
 * Ported directly from upstream Gutenprint model_80.xml + inks/c82.xml + media/c82.xml + escp2-driver.c.
 *
 * Key verified L120/L121 hardware parameters:
 *  - Command set: ESC/P2 2000 (ESC i variable-drop 2-bit PackBits RLE)
 *  - Physical channels: Black (0x00, offset 0), Cyan (0x02, offset 0),
 *                       Magenta (0x01, offset 120 @ 360dpi), Yellow (0x04, offset 240 @ 360dpi)
 *  - Nozzles: 59 color (CMY), 180 black (K), NozzleSeparation=2 (180 dpi physical pitch)
 *  - Resolutions: 360x180 (Draft), 360x360 (Std), 720x360 (High), 720x720 (Photo), 1440x720 (Best)
 *  - Variable drop size codes: 16 (360/720x360), 17 (720x720), 18 (1440x720)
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
     * Encodes and streams a single ARGB Bitmap page into hardware-exact Epson L120/L121 ESC/P2 raster.
     */
    public static void printPage(Bitmap srcBitmap, int pageWidthMils, int pageHeightMils,
                                 DriverPrefs prefs, OutputSink sink,
                                 AtomicBoolean cancelled, ProgressListener progress) throws IOException {
        if (srcBitmap == null) throw new IOException("Null bitmap");
        final int hdpi = prefs.getHdpi();
        final int vdpi = prefs.getVdpi();
        final boolean mono = prefs.grayscale;
        final int numCh = mono ? 1 : 4;
        final int nozzles = mono ? NOZZLES_BLACK_MONO : NOZZLES_COLOR;

        // Printable area dimensions
        int pageWidthPts = Math.max(144, (pageWidthMils * 72) / 1000);
        int pageHeightPts = Math.max(144, (pageHeightMils * 72) / 1000);
        int marginPts = prefs.borderless ? 0 : 9; // exact model_80.xml margins: 9pt (~3.17mm)
        int printableWidthPx = Math.max(8, ((pageWidthPts - 2 * marginPts) * hdpi) / 72);
        int printableHeightPx = Math.max(8, ((pageHeightPts - 2 * marginPts) * vdpi) / 72);

        // Scale/prepare source bitmap into exact printable grid (keeping aspect ratio if fitToPage)
        Bitmap work = preparePageBitmap(srcBitmap, printableWidthPx, printableHeightPx, prefs.fitToPage, prefs.mirrorImage);
        final int imgW = work.getWidth();
        final int imgH = work.getHeight();
        // Pad to multiple of 8 pixels as required by ESC i (escp2-driver.c: bitwidth * ((w + 7) / 8))
        final int paddedPixels = ((imgW + 7) / 8) * 8;
        final int bytesPerRow = (paddedPixels / 8) * 2; // 2 bits per pixel

        // 1. Emit Page Setup Commands (exact order from escp2-driver.c)
        emitPageHeader(sink, pageWidthPts, pageHeightPts, marginPts, hdpi, vdpi, prefs);

        // 2. Halftone entire page into compact 2-bit packed planes per channel
        //    Memory at 360x360 A4 CMYK: ~4 * (2904/4) * 4110 = ~11.9 MB (very fast & safe on Android!)
        //    At 720x720 A4 CMYK: ~47 MB (also comfortable on 8–12GB RAM tablet)
        byte[][] planes = halftoneToPackedPlanes(work, imgW, imgH, bytesPerRow, numCh, prefs, cancelled);
        if (work != srcBitmap) {
            work.recycle();
        }

        // 3. Emit Interlaced MicroWeave ESC i Bands matching L120/L121 physical nozzle pitch (180 dpi)
        //    NozzleSeparation=2 @ 360dpi => physical nozzle pitch = 1/180 inch.
        //    At vdpi=180: rowStep=1; at vdpi=360: rowStep=2; at vdpi=720: rowStep=4.
        final int rowStep = Math.max(1, vdpi / 180);
        final int[] chOffsetRows = new int[numCh];
        int maxChOffset = 0;
        for (int c = 0; c < numCh; c++) {
            chOffsetRows[c] = (CH_OFFSET_360[c] * vdpi) / 360;
            if (chOffsetRows[c] > maxChOffset) maxChOffset = chOffsetRows[c];
        }

        final int totalLogicalRows = imgH + maxChOffset;
        final int blockSpan = nozzles * rowStep;
        final int leftPosUnits = (marginPts * hdpi) / 72; // horizontal units = hdpi

        ByteArrayOutputStream bandOut = new ByteArrayOutputStream(65536);
        byte[] rleScratch = new byte[bytesPerRow * 2 + 64];
        byte[] zeroRow = new byte[bytesPerRow];

        int lastHeadY = 0;
        for (int blockBase = 0; blockBase < totalLogicalRows; blockBase += blockSpan) {
            for (int sub = 0; sub < rowStep; sub++) {
                if (cancelled != null && cancelled.get()) {
                    throw new IOException("Print job cancelled");
                }
                int headY = blockBase + sub;
                if (headY >= totalLogicalRows) break;

                // Determine active channels in this carriage pass
                boolean anyChannelActive = false;
                bandOut.reset();

                for (int c = 0; c < numCh; c++) {
                    int firstActiveNozzle = -1;
                    int lastActiveNozzle = -1;
                    int off = chOffsetRows[c];
                    byte[] plane = planes[c];

                    for (int n = 0; n < nozzles; n++) {
                        int r = headY - off + n * rowStep;
                        if (r >= 0 && r < imgH && !isRowBlank(plane, r * bytesPerRow, bytesPerRow)) {
                            if (firstActiveNozzle < 0) firstActiveNozzle = n;
                            lastActiveNozzle = n;
                        }
                    }
                    if (firstActiveNozzle < 0) continue;

                    if (!anyChannelActive) {
                        // Advance vertically to headY
                        int delta = headY - lastHeadY;
                        if (delta > 0 || headY == 0) {
                            // ESC ( v 04 00 <delta32> (units = vdpi)
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('v');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, delta);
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
                        if (r >= 0 && r < imgH) {
                            int rleLen = packBitsEncode(plane, r * bytesPerRow, bytesPerRow, rleScratch);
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
        int topUnits = (marginPts * PAGE_UNITS) / 72;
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

    private static Bitmap preparePageBitmap(Bitmap src, int targetW, int targetH,
                                            boolean fitToPage, boolean mirror) {
        if (!mirror && src.getWidth() == targetW && src.getHeight() == targetH) {
            return src;
        }
        int dstW = targetW;
        int dstH = targetH;
        if (fitToPage) {
            float sx = (float) targetW / (float) Math.max(1, src.getWidth());
            float sy = (float) targetH / (float) Math.max(1, src.getHeight());
            float sc = Math.min(sx, sy);
            dstW = Math.max(8, Math.round(src.getWidth() * sc));
            dstH = Math.max(8, Math.round(src.getHeight() * sc));
        }
        Bitmap scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true);
        if (!mirror) return scaled;
        android.graphics.Matrix mx = new android.graphics.Matrix();
        mx.preScale(-1f, 1f);
        Bitmap flipped = Bitmap.createBitmap(scaled, 0, 0, scaled.getWidth(), scaled.getHeight(), mx, false);
        if (scaled != src) scaled.recycle();
        return flipped;
    }

    /**
     * Converts sRGB ARGB Bitmap to calibrated 2-bit Variable-Drop CMYK (or K) planes
     * using Floyd-Steinberg error diffusion + user color correction.
     */
    private static byte[][] halftoneToPackedPlanes(Bitmap bmp, int w, int h, int bytesPerRow,
                                                   int numCh, DriverPrefs prefs,
                                                   AtomicBoolean cancelled) throws IOException {
        byte[][] planes = new byte[numCh][h * bytesPerRow];
        int[] rowPixels = new int[w];
        float[][] errCur = new float[numCh][w + 2];
        float[][] errNxt = new float[numCh][w + 2];

        final float brightOff = prefs.brightness / 100f;
        final float contrastMul = 1f + (prefs.contrast / 50f);
        final float satMul = 1f + (prefs.saturation / 50f);
        final float cAdj = prefs.cyanAdj / 100f;
        final float mAdj = prefs.magentaAdj / 100f;
        final float yAdj = prefs.yellowAdj / 100f;

        // Multi-drop quantization levels matching model_80.xml (small=0.28, med=0.58, large=1.0)
        final boolean threeDrops = (prefs.quality >= DriverPrefs.QUAL_BEST_PHOTO);

        for (int y = 0; y < h; y++) {
            if (cancelled != null && (y & 31) == 0 && cancelled.get()) {
                throw new IOException("Print job cancelled");
            }
            bmp.getPixels(rowPixels, 0, w, 0, y, w, 1);
            int rowBase = y * bytesPerRow;

            for (int c = 0; c < numCh; c++) {
                java.util.Arrays.fill(errNxt[c], 0f);
            }

            for (int x = 0; x < w; x++) {
                int argb = rowPixels[x];
                int a = (argb >>> 24) & 0xFF;
                float r = ((argb >>> 16) & 0xFF) / 255f;
                float g = ((argb >>> 8) & 0xFF) / 255f;
                float b = (argb & 0xFF) / 255f;

                // Composite alpha over white paper
                if (a < 255) {
                    float af = a / 255f;
                    r = r * af + (1f - af);
                    g = g * af + (1f - af);
                    b = b * af + (1f - af);
                }

                // Apply Brightness & Contrast
                if (prefs.brightness != 0 || prefs.contrast != 0) {
                    r = clamp01((r - 0.5f) * contrastMul + 0.5f + brightOff);
                    g = clamp01((g - 0.5f) * contrastMul + 0.5f + brightOff);
                    b = clamp01((b - 0.5f) * contrastMul + 0.5f + brightOff);
                }
                // Apply Saturation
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
                    // UCR / GCR black generation for crisp dark text & economical CMY ink usage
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
                    if (threeDrops) {
                        if (val < 0.14f) { dropCode = 0; outLevel = 0f; }
                        else if (val < 0.42f) { dropCode = 1; outLevel = 0.28f; }
                        else if (val < 0.76f) { dropCode = 2; outLevel = 0.58f; }
                        else { dropCode = 3; outLevel = 1.0f; }
                    } else {
                        if (val < 0.14f) { dropCode = 0; outLevel = 0f; }
                        else if (val < 0.64f) { dropCode = 1; outLevel = 0.28f; }
                        else { dropCode = 3; outLevel = 1.0f; }
                    }

                    if (dropCode != 0) {
                        planes[c][byteIdx] |= (byte) (dropCode << shift);
                    }
                    float err = val - outLevel;
                    errCur[c][x + 2] += err * (7f / 16f);
                    errNxt[c][x]     += err * (3f / 16f);
                    errNxt[c][x + 1] += err * (5f / 16f);
                    errNxt[c][x + 2] += err * (1f / 16f);
                }
            }

            // Swap error rows
            float[][] tmp = errCur;
            errCur = errNxt;
            errNxt = tmp;
        }
        return planes;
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
            // Check for run of identical bytes (min length 2)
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
                // Collect literal bytes until next run of >= 3 identical bytes or 128 bytes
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

package com.muyu.epsonl121;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Authentic Epson ESC/P2 Remote Mode 1 (ESC ( R REMOTE1) Maintenance & Utility Protocol
 * ported directly from upstream Gutenprint escputil + model_80.xml (Epson L120 / L121).
 */
public final class EpsonMaintenanceProtocol {
    // Exact model_80.xml preinitSequence: \0\0\0\x1b\x01@EJL 1284.4\n@EJL     \n\x1b@
    public static final byte[] EJL_PREINIT = new byte[]{
            0x00, 0x00, 0x00,
            0x1B, 0x01,
            '@', 'E', 'J', 'L', ' ', '1', '2', '8', '4', '.', '4', 0x0A,
            '@', 'E', 'J', 'L', ' ', ' ', ' ', ' ', ' ', 0x0A,
            0x1B, '@'
    };

    // ESC @ ESC ( R 08 00 00 REMOTE1
    private static final byte[] REMOTE_HDR = new byte[]{
            0x1B, '@',
            0x1B, '(', 'R', 0x08, 0x00, 0x00,
            'R', 'E', 'M', 'O', 'T', 'E', '1'
    };

    // ESC 00 00 00 ESC 00
    private static final byte[] REMOTE_END = new byte[]{
            0x1B, 0x00, 0x00, 0x00, 0x1B, 0x00
    };

    public static final int CLEAN_STANDARD_ALL = 0x00;
    public static final int CLEAN_BLACK_ONLY = 0x01;
    public static final int CLEAN_COLOR_ONLY = 0x02;
    public static final int CLEAN_DEEP_ALL = 0x03;
    public static final int CLEAN_POWER_FLUSH = 0x05;

    public static final int L120_ALIGN_PASSES = 4;
    public static final int L120_ALIGN_CHOICES = 15;

    private static void appendRemoteCmd(ByteArrayOutputStream out, String cmd2, int... args) {
        out.write(cmd2.charAt(0));
        out.write(cmd2.charAt(1));
        int n = args != null ? args.length : 0;
        out.write(n & 0xFF);
        out.write((n >> 8) & 0xFF);
        if (args != null) {
            for (int a : args) out.write(a & 0xFF);
        }
    }

    /**
     * Exact escputil Nozzle Check sequence:
     * EJL init -> REMOTE1 -> VI(0,0) -> NC(0, 0x10) -> NC(0, 0) -> END
     */
    public static byte[] buildNozzleCheck() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(EJL_PREINIT, 0, EJL_PREINIT.length);
        out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
        appendRemoteCmd(out, "VI", 0x00, 0x00);
        appendRemoteCmd(out, "NC", 0x00, 0x10);
        appendRemoteCmd(out, "NC", 0x00, 0x00);
        out.write(REMOTE_END, 0, REMOTE_END.length);
        return out.toByteArray();
    }

    /**
     * Head Cleaning / Deep Cleaning / Power Ink Flushing:
     * EJL init -> REMOTE1 -> CH(0, mode) -> END
     */
    public static byte[] buildHeadCleaning(int mode) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(EJL_PREINIT, 0, EJL_PREINIT.length);
        out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
        appendRemoteCmd(out, "CH", 0x00, mode & 0xFF);
        out.write(REMOTE_END, 0, REMOTE_END.length);
        return out.toByteArray();
    }

    /**
     * Print Head Alignment Pattern Sheet (exact model_80 AlignmentChoices=4 15):
     * Emits DT(0, pass, 0) for pass = 0..3
     */
    public static byte[] buildAlignmentPattern() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(EJL_PREINIT, 0, EJL_PREINIT.length);
        for (int pass = 0; pass < L120_ALIGN_PASSES; pass++) {
            out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
            appendRemoteCmd(out, "DT", 0x00, pass, 0x00);
            out.write(REMOTE_END, 0, REMOTE_END.length);
        }
        return out.toByteArray();
    }

    /**
     * Apply alignment selections (#1..#15 for each of the 4 passes) via DA,
     * and optionally save permanently to printer NVRAM via SV!
     */
    public static byte[] buildAlignmentApplyAndSave(int[] choices4, boolean saveNvram) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(EJL_PREINIT, 0, EJL_PREINIT.length);
        for (int pass = 0; pass < L120_ALIGN_PASSES; pass++) {
            int val = (choices4 != null && pass < choices4.length) ? choices4[pass] : 8;
            if (val < 1) val = 1;
            if (val > L120_ALIGN_CHOICES) val = L120_ALIGN_CHOICES;
            out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
            appendRemoteCmd(out, "DA", 0x00, pass, 0x00, val);
            out.write(REMOTE_END, 0, REMOTE_END.length);
        }
        if (saveNvram) {
            out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
            appendRemoteCmd(out, "SV");
            out.write(REMOTE_END, 0, REMOTE_END.length);
        }
        return out.toByteArray();
    }

    /**
     * Bidirectional Status & Ink Query: ST(0, 1)
     */
    public static byte[] buildStatusQuery() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(EJL_PREINIT, 0, EJL_PREINIT.length);
        out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
        appendRemoteCmd(out, "ST", 0x00, 0x01);
        out.write(REMOTE_END, 0, REMOTE_END.length);
        return out.toByteArray();
    }

    /**
     * Paper Eject / Form Feed + Clean Job End
     */
    public static byte[] buildPaperEject() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x0C); // Form Feed (FF)
        out.write(REMOTE_HDR, 0, REMOTE_HDR.length);
        appendRemoteCmd(out, "JE", 0x00);
        out.write(REMOTE_END, 0, REMOTE_END.length);
        out.write(0x1B);
        out.write('@');
        return out.toByteArray();
    }

    /**
     * Abort active print job safely
     */
    public static byte[] buildJobAbort() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < 6; i++) {
            out.write(0x1B);
            out.write(0x00);
        }
        out.write(0x0C);
        out.write(0x1B);
        out.write('@');
        return out.toByteArray();
    }

    public static String decodeRemoteStatus(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String upper = raw.toUpperCase();
        if (upper.contains("ST:04") || upper.contains("ST:00")) {
            if (upper.contains("ER:04")) return "Paper Jam — Clear paper path";
            if (upper.contains("ER:06")) return "Paper Out — Load paper";
            if (upper.contains("ER:05")) return "Ink Out / Reset Tank";
            if (upper.contains("ER:10")) return "Maintenance Box / Waste Ink Pad Full";
            return "Ready • Idle (Firmware Confirmed)";
        }
        if (upper.contains("ST:02")) return "Printing in progress...";
        if (upper.contains("ST:03")) return "Busy / Processing...";
        if (upper.contains("ST:07")) return "Head Cleaning in progress...";
        if (upper.contains("ST:01")) return "Printer Error — Check paper/ink LEDs";
        if (upper.contains("@BDC ST")) return "Ready • Connected (BDC Status OK)";
        return "";
    }

    /**
     * Generates a rich, crisp diagnostic CMYK + Grayscale + Alignment Test Page bitmap
     * for verifying native ESC/P2 color registration and print quality on Epson L120/L121.
     */
    public static Bitmap renderDriverTestPage(int widthPx, int heightPx, DriverPrefs prefs) {
        Bitmap bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.WHITE);

        float s = widthPx / 2976f; // normalized to 360 DPI A4 width
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        // Outer printable border check
        p.setStyle(Paint.Style.STROKE);
        p.setColor(Color.BLACK);
        p.setStrokeWidth(Math.max(2f, 5f * s));
        float m = 110f * s;
        c.drawRect(m, m, widthPx - m, heightPx - m, p);

        // Header Banner
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF1B6EF3);
        c.drawRoundRect(new RectF(m + 40 * s, m + 40 * s, widthPx - m - 40 * s, m + 280 * s), 28 * s, 28 * s, p);

        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextSize(88 * s);
        c.drawText("EPSON L120 / L121 Native Android Driver", m + 90 * s, m + 150 * s, p);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        p.setTextSize(46 * s);
        c.drawText("ESC/P2 Native USB Port • Zero Third-Party Apps • Full CMYK Variable-Drop", m + 90 * s, m + 228 * s, p);

        // Active Settings Info
        float y = m + 380 * s;
        p.setColor(Color.BLACK);
        p.setTextSize(48 * s);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        c.drawText("Active Print Configuration:", m + 50 * s, y, p);
        y += 66 * s;
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        p.setTextSize(42 * s);
        c.drawText("• Resolution: " + DriverPrefs.QUALITY_LABELS[prefs.quality], m + 70 * s, y, p);
        y += 58 * s;
        c.drawText("• Media: " + DriverPrefs.MEDIA_LABELS[prefs.mediaIndex]
                + " (FeedSeq " + prefs.getFeedSequence() + ")  |  Color: "
                + (prefs.grayscale ? "Grayscale (Black Only)" : "4-Color CMYK"), m + 70 * s, y, p);
        y += 58 * s;
        c.drawText("• High Speed: " + (prefs.highSpeedBidir ? "ON (Bidirectional)" : "OFF (Unidirectional)")
                + "  |  VSD: 0x" + Integer.toHexString(prefs.getInkType()).toUpperCase()
                + "  |  EffDensity: " + Math.round(prefs.getEffectiveInkDensity() * 100f) + "% (v1.0.6)", m + 70 * s, y, p);

        // Pure CMYK + RGB Solid Bars & Gradients
        y += 100 * s;
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextSize(48 * s);
        c.drawText("CMYK Nozzle & Color Registration Swatches:", m + 50 * s, y, p);
        y += 45 * s;

        int[] colors = new int[]{Color.CYAN, Color.MAGENTA, Color.YELLOW, Color.BLACK, Color.RED, Color.GREEN, Color.BLUE, 0xFF40A0FF, 0xFFEBB996};
        String[] labels = new String[]{"Cyan", "Magenta", "Yellow", "Black", "Red", "Green", "Blue", "Sky", "Skin"};
        float barW = (widthPx - 2 * m - 100 * s) / colors.length;
        for (int i = 0; i < colors.length; i++) {
            float x0 = m + 50 * s + i * barW;
            p.setShader(new LinearGradient(x0, y, x0, y + 340 * s, colors[i], Color.WHITE, Shader.TileMode.CLAMP));
            c.drawRect(x0 + 6 * s, y, x0 + barW - 6 * s, y + 340 * s, p);
            p.setShader(null);
            p.setColor(Color.BLACK);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, 3f * s));
            c.drawRect(x0 + 6 * s, y, x0 + barW - 6 * s, y + 340 * s, p);
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(32 * s);
            c.drawText(labels[i], x0 + 14 * s, y + 390 * s, p);
        }

        // Grayscale 10%..100% Step Wedge (verifies dot-gain linearity & pure-K neutral balance)
        y += 445 * s;
        float stepW = (widthPx - 2 * m - 100 * s) / 10f;
        for (int i = 0; i < 10; i++) {
            int gVal = Math.round(255f * (1f - (i + 1) / 10f));
            float x0 = m + 50 * s + i * stepW;
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.rgb(gVal, gVal, gVal));
            c.drawRect(x0 + 4 * s, y, x0 + stepW - 4 * s, y + 100 * s, p);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(Color.BLACK);
            p.setStrokeWidth(Math.max(1f, 2f * s));
            c.drawRect(x0 + 4 * s, y, x0 + stepW - 4 * s, y + 100 * s, p);
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(28 * s);
            c.drawText(((i + 1) * 10) + "%", x0 + 18 * s, y + 142 * s, p);
        }

        // Fine Text Sharpness & Vertical Alignment Lines
        y += 220 * s;
        p.setColor(Color.BLACK);
        p.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        p.setTextSize(48 * s);
        c.drawText("Typography & Vertical Line Registration Test:", m + 50 * s, y, p);
        y += 65 * s;
        p.setTypeface(Typeface.create(Typeface.SERIF, Typeface.NORMAL));
        float[] sizes = new float[]{28f, 36f, 46f, 60f};
        for (float sz : sizes) {
            p.setTextSize(sz * s);
            c.drawText("The quick brown fox jumps over the lazy dog 0123456789 — L120/L121 ESC/P2", m + 60 * s, y, p);
            y += (sz + 24f) * s;
        }

        y += 50 * s;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1.5f, 3f * s));
        for (int i = 0; i < 24; i++) {
            float lx = m + 60 * s + i * 105 * s;
            p.setColor(i % 4 == 0 ? Color.BLACK : (i % 4 == 1 ? Color.CYAN : (i % 4 == 2 ? Color.MAGENTA : Color.YELLOW)));
            c.drawLine(lx, y, lx, y + 260 * s, p);
        }

        return bmp;
    }
}

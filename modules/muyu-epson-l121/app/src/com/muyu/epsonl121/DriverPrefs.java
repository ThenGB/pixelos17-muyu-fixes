package com.muyu.epsonl121;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Persistent native driver preferences, Gutenprint c82/model_80 media & ink density profiles,
 * color correction, EcoTank counters & job history for Seiko Epson L120 / L121.
 */
public final class DriverPrefs {
    private static final String PREF = "epson_l121_driver_prefs";

    // Print Quality Modes (hardware-calibrated for Epson L120/L121 FA04000 3pL VSDT printhead)
    public static final int QUAL_DRAFT = 0;      // 360 x 180 DPI (ink_type 16, 1-drop)
    public static final int QUAL_STANDARD = 1;   // 360 x 360 DPI (ink_type 16, 2-drop)
    public static final int QUAL_HIGH = 2;       // 720 x 360 DPI (ink_type 17, 2-drop finer)
    public static final int QUAL_PHOTO = 3;      // 720 x 720 DPI (ink_type 18, 3-drop 3pL VSD3)
    public static final int QUAL_BEST_PHOTO = 4; // 1440 x 720 DPI (ink_type 18, 3-drop 3pL VSD3)

    public static final String[] QUALITY_LABELS = new String[]{
            "Draft (360×180 dpi — Fast)",
            "Standard (360×360 dpi — Recommended)",
            "High (720×360 dpi — Crisp Text)",
            "Photo (720×720 dpi — Vivid Color)",
            "Best Photo (1440×720 dpi — Ultra Fine)"
    };

    // Physically invariant base ink density per resolution for Epson 664 Dye Ink on FA04000:
    // Scaled inversely with (dots/in² × droplet optical area) so Draft, Standard, High, Photo,
    // and Best Photo ALL deliver identical bright, natural lightness without over-inking!
    public static final float[] QUALITY_BASE_DENSITY = new float[]{
            0.72f, // Draft    360x180 ( 64.8k px/in², ink_type 16 single large drop)
            0.66f, // Standard 360x360 (129.6k px/in², ink_type 16 2-drop)
            0.38f, // High     720x360 (259.2k px/in², ink_type 17 finer 2-drop)
            0.26f, // Photo    720x720 (518.4k px/in², ink_type 18 3pL VSD3 3-drop!)
            0.13f  // Best    1440x720 (1036.8k px/in², ink_type 18 exact 0.5x of Photo!)
    };

    // Media Types + exact Gutenprint FeedSequence + Epson 664 Dye Ink Yule-Nielsen optical calibration
    public static final String[] MEDIA_LABELS = new String[]{
            "Plain Paper",
            "Plain Paper (Fast Load)",
            "Epson Matte Paper",
            "Photo Quality Inkjet Paper",
            "Photo Paper Glossy",
            "Premium Glossy Photo Paper",
            "Envelope",
            "Postcard"
    };
    public static final int[] MEDIA_FEED_SEQ = new int[]{
            1, 5, 7, 7, 6, 8, 4, 2
    };
    public static final float[] MEDIA_DENSITY = new float[]{
            0.780f, // Plain Paper (compensates HVS cellulose wicking & 664 dye optical gain)
            0.780f, // Plain Paper (Fast Load)
            0.840f, // Epson Matte Paper
            0.860f, // Photo Quality Inkjet Paper
            0.880f, // Photo Paper Glossy (coated micro-porous surface holds crisp 3pL dots)
            0.900f, // Premium Glossy Photo Paper
            0.780f, // Envelope
            0.820f  // Postcard
    };
    public static final float[] MEDIA_GCR_LOWER = new float[]{
            0.280f, 0.280f, 0.300f, 0.320f, 0.380f, 0.380f, 0.280f, 0.300f
    };
    public static final float[] MEDIA_GCR_UPPER = new float[]{
            0.920f, 0.920f, 0.960f, 0.960f, 0.980f, 0.980f, 0.920f, 0.940f
    };
    // Media gamma < 1.0 applies ink^(1/gamma) midtone/highlight lift to counteract paper dot gain!
    public static final float[] MEDIA_GAMMA = new float[]{
            0.80f, 0.80f, 0.84f, 0.86f, 0.90f, 0.90f, 0.80f, 0.84f
    };
    public static final float[] MEDIA_MAX_TIL = new float[]{
            1.45f, 1.45f, 1.75f, 1.85f, 1.95f, 2.00f, 1.45f, 1.65f
    };

    // Paper Sizes (Width x Height in mils = 1/1000 inch, Android PrintAttributes standard)
    public static final String[] PAPER_IDS = new String[]{
            "ISO_A4", "NA_LETTER", "NA_LEGAL", "FOLIO_F4",
            "ISO_A5", "ISO_A6", "JIS_B5", "PHOTO_4X6", "PHOTO_5X7",
            "ENV_DL", "ENV_10", "ENV_C6"
    };
    public static final String[] PAPER_LABELS = new String[]{
            "A4 (210 × 297 mm)",
            "Letter (216 × 279 mm)",
            "Legal (216 × 356 mm)",
            "F4 / Folio (215 × 330 mm)",
            "A5 (148 × 210 mm)",
            "A6 (105 × 148 mm)",
            "B5 JIS (182 × 257 mm)",
            "4 × 6 in Photo (102 × 152 mm)",
            "5 × 7 in Photo (127 × 178 mm)",
            "Envelope DL (110 × 220 mm)",
            "Envelope #10 (105 × 241 mm)",
            "Envelope C6 (114 × 162 mm)"
    };
    public static final int[] PAPER_W_MILS = new int[]{
            8268, 8500, 8500, 8465,
            5827, 4134, 7165, 4000, 5000,
            4331, 4125, 4488
    };
    public static final int[] PAPER_H_MILS = new int[]{
            11693, 11000, 14000, 12992,
            8268, 5827, 10118, 6000, 7000,
            8661, 9500, 6378
    };

    public int quality = QUAL_STANDARD;
    public int mediaIndex = 0;      // Plain Paper
    public int paperIndex = 0;      // A4
    public boolean grayscale = false;
    public boolean highSpeedBidir = true;
    public boolean quietMode = false;
    public boolean borderless = false;
    public boolean mirrorImage = false;
    public boolean reverseOrder = false;
    public boolean fitToPage = true;

    // Color & Ink Density Correction
    public int inkDensity = 0;      // -40% (lighter/thinner) .. +40% (darker/heavier)
    public int brightness = 0;      // -25 .. +25
    public int contrast = 0;
    public int saturation = 0;
    public int cyanAdj = 0;
    public int magentaAdj = 0;
    public int yellowAdj = 0;

    // EcoTank Estimated Ink Levels (0..100%) & Page Counters
    public int inkK = 100;
    public int inkC = 100;
    public int inkM = 100;
    public int inkY = 100;
    public int totalPages = 0;
    public int pagesSinceRefillMono = 0;
    public int pagesSinceRefillColor = 0;

    public static DriverPrefs load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        DriverPrefs p = new DriverPrefs();
        p.quality = clamp(sp.getInt("quality", QUAL_STANDARD), 0, QUALITY_LABELS.length - 1);
        p.mediaIndex = clamp(sp.getInt("mediaIndex", 0), 0, MEDIA_LABELS.length - 1);
        p.paperIndex = clamp(sp.getInt("paperIndex", 0), 0, PAPER_IDS.length - 1);
        p.grayscale = sp.getBoolean("grayscale", false);
        p.highSpeedBidir = sp.getBoolean("highSpeedBidir", true);
        p.quietMode = sp.getBoolean("quietMode", false);
        p.borderless = sp.getBoolean("borderless", false);
        p.mirrorImage = sp.getBoolean("mirrorImage", false);
        p.reverseOrder = sp.getBoolean("reverseOrder", false);
        p.fitToPage = sp.getBoolean("fitToPage", true);
        p.inkDensity = clamp(sp.getInt("inkDensity", 0), -40, 40);
        p.brightness = clamp(sp.getInt("brightness", 0), -25, 25);
        p.contrast = clamp(sp.getInt("contrast", 0), -25, 25);
        p.saturation = clamp(sp.getInt("saturation", 0), -25, 25);
        p.cyanAdj = clamp(sp.getInt("cyanAdj", 0), -25, 25);
        p.magentaAdj = clamp(sp.getInt("magentaAdj", 0), -25, 25);
        p.yellowAdj = clamp(sp.getInt("yellowAdj", 0), -25, 25);
        p.inkK = clamp(sp.getInt("inkK", 100), 0, 100);
        p.inkC = clamp(sp.getInt("inkC", 100), 0, 100);
        p.inkM = clamp(sp.getInt("inkM", 100), 0, 100);
        p.inkY = clamp(sp.getInt("inkY", 100), 0, 100);
        p.totalPages = Math.max(0, sp.getInt("totalPages", 0));
        p.pagesSinceRefillMono = Math.max(0, sp.getInt("pagesSinceRefillMono", 0));
        p.pagesSinceRefillColor = Math.max(0, sp.getInt("pagesSinceRefillColor", 0));
        return p;
    }

    public void save(Context ctx) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit();
        e.putInt("quality", quality);
        e.putInt("mediaIndex", mediaIndex);
        e.putInt("paperIndex", paperIndex);
        e.putBoolean("grayscale", grayscale);
        e.putBoolean("highSpeedBidir", highSpeedBidir);
        e.putBoolean("quietMode", quietMode);
        e.putBoolean("borderless", borderless);
        e.putBoolean("mirrorImage", mirrorImage);
        e.putBoolean("reverseOrder", reverseOrder);
        e.putBoolean("fitToPage", fitToPage);
        e.putInt("inkDensity", inkDensity);
        e.putInt("brightness", brightness);
        e.putInt("contrast", contrast);
        e.putInt("saturation", saturation);
        e.putInt("cyanAdj", cyanAdj);
        e.putInt("magentaAdj", magentaAdj);
        e.putInt("yellowAdj", yellowAdj);
        e.putInt("inkK", inkK);
        e.putInt("inkC", inkC);
        e.putInt("inkM", inkM);
        e.putInt("inkY", inkY);
        e.putInt("totalPages", totalPages);
        e.putInt("pagesSinceRefillMono", pagesSinceRefillMono);
        e.putInt("pagesSinceRefillColor", pagesSinceRefillColor);
        e.apply();
    }

    public void recordPrintedPages(int pages) {
        if (pages <= 0) return;
        totalPages += pages;
        // Epson 664 EcoTank rated yield: ~4500 pages Black, ~7500 pages CMY
        if (grayscale) {
            pagesSinceRefillMono += pages;
        } else {
            pagesSinceRefillMono += pages;
            pagesSinceRefillColor += pages;
        }
        inkK = clamp(100 - (pagesSinceRefillMono / 45), 0, 100);
        int cmyPct = clamp(100 - (pagesSinceRefillColor / 75), 0, 100);
        inkC = cmyPct;
        inkM = cmyPct;
        inkY = cmyPct;
    }

    public void resetEcoTankRefill() {
        inkK = 100;
        inkC = 100;
        inkM = 100;
        inkY = 100;
        pagesSinceRefillMono = 0;
        pagesSinceRefillColor = 0;
    }

    public void resetColorAdjustments() {
        inkDensity = 0;
        brightness = 0;
        contrast = 0;
        saturation = 0;
        cyanAdj = 0;
        magentaAdj = 0;
        yellowAdj = 0;
    }

    public int getFeedSequence() {
        return MEDIA_FEED_SEQ[clamp(mediaIndex, 0, MEDIA_FEED_SEQ.length - 1)];
    }

    public float getEffectiveInkDensity() {
        int q = clamp(quality, 0, QUALITY_BASE_DENSITY.length - 1);
        int m = clamp(mediaIndex, 0, MEDIA_DENSITY.length - 1);
        float userMul = 1.0f + (inkDensity / 100f); // 0.60 .. 1.40
        float d = QUALITY_BASE_DENSITY[q] * MEDIA_DENSITY[m] * userMul;
        return Math.max(0.05f, Math.min(0.95f, d));
    }

    public float getMediaGcrLower() {
        return MEDIA_GCR_LOWER[clamp(mediaIndex, 0, MEDIA_GCR_LOWER.length - 1)];
    }

    public float getMediaGcrUpper() {
        return MEDIA_GCR_UPPER[clamp(mediaIndex, 0, MEDIA_GCR_UPPER.length - 1)];
    }

    public float getMediaGamma() {
        return MEDIA_GAMMA[clamp(mediaIndex, 0, MEDIA_GAMMA.length - 1)];
    }

    public float getMediaMaxTil() {
        return MEDIA_MAX_TIL[clamp(mediaIndex, 0, MEDIA_MAX_TIL.length - 1)];
    }

    public int getHdpi() {
        switch (quality) {
            case QUAL_DRAFT: return 360;
            case QUAL_STANDARD: return 360;
            case QUAL_HIGH: return 720;
            case QUAL_PHOTO: return 720;
            case QUAL_BEST_PHOTO: return 1440;
            default: return 360;
        }
    }

    public int getVdpi() {
        switch (quality) {
            case QUAL_DRAFT: return 180;
            case QUAL_STANDARD: return 360;
            case QUAL_HIGH: return 360;
            case QUAL_PHOTO: return 720;
            case QUAL_BEST_PHOTO: return 720;
            default: return 360;
        }
    }

    public int getInkType() {
        switch (quality) {
            case QUAL_HIGH: return 17;       // 0x11 (VSD2 finer 2-drop)
            case QUAL_PHOTO: return 18;      // 0x12 (VSD3 finest 3pL 3-drop)
            case QUAL_BEST_PHOTO: return 18; // 0x12 (VSD3 finest 3pL 3-drop)
            default: return 16;              // 0x10 (VSD1 Draft/Standard)
        }
    }

    public static void recordJobHistory(Context ctx, String jobName, int pages, String summary,
                                        long bytesSent, boolean ok, String note) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString("jobHistory", "[]"));
            JSONObject obj = new JSONObject();
            obj.put("time", new SimpleDateFormat("dd MMM HH:mm", Locale.US).format(new Date()));
            obj.put("name", jobName != null ? jobName : "Document");
            obj.put("pages", pages);
            obj.put("summary", summary);
            obj.put("bytes", bytesSent);
            obj.put("ok", ok);
            obj.put("note", note != null ? note : "");
            JSONArray next = new JSONArray();
            next.put(obj);
            for (int i = 0; i < arr.length() && i < 19; i++) {
                next.put(arr.get(i));
            }
            sp.edit().putString("jobHistory", next.toString()).apply();
        } catch (Throwable ignored) {}
    }

    public static JSONArray loadJobHistory(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            return new JSONArray(sp.getString("jobHistory", "[]"));
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    public static void clearJobHistory(Context ctx) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString("jobHistory", "[]").apply();
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}

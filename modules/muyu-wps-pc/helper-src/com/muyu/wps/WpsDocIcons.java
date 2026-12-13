package com.muyu.wps;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.util.Locale;

/**
 * Shared WPS document-type classifier and crisp Material icon generator
 * used by both MuyuWpsMwHelper (TaskDescription) and MuyuWpsLauncherHelper (Desktop Taskbar).
 */
final class WpsDocIcons {
    static final String TYPE_WRITER = "writer";
    static final String TYPE_SHEET = "sheet";
    static final String TYPE_SLIDE = "slide";
    static final String TYPE_PDF = "pdf";
    static final String TYPE_HOME = "home";

    static final String ACTION_TASKBAR_WINDOW_ACTION = "com.muyu.wps.ACTION_TASKBAR_WINDOW_ACTION";
    static final String EXTRA_TASK_ID = "task_id";
    static final String EXTRA_ACTION = "action";
    static final String ACTION_DOC_TYPE_CHANGED = "com.muyu.wps.ACTION_DOC_TYPE_CHANGED";
    static final String EXTRA_DOC_TYPE = "doc_type";
    static final String EXTRA_TITLE = "title";

    private WpsDocIcons() {}

    static String cleanTitle(String raw) {
        if (raw == null) return "WPS Office";
        String t = raw.trim();
        if (t.endsWith(" - WPS Office")) {
            t = t.substring(0, t.length() - " - WPS Office".length()).trim();
        }
        if (t.isEmpty() || "wpsoffice".equalsIgnoreCase(t) || "WPS Office".equalsIgnoreCase(t)) {
            return "WPS Office";
        }
        return t;
    }

    static String classifyDocType(String title) {
        if (title == null || title.isEmpty()) return TYPE_HOME;
        String lower = cleanTitle(title).toLowerCase(Locale.ROOT);
        if (lower.endsWith(".docx") || lower.endsWith(".doc") || lower.endsWith(".wps")
                || lower.endsWith(".rtf") || lower.endsWith(".txt") || lower.endsWith(".odt")
                || lower.endsWith(".dotx") || lower.endsWith(".dot")
                || lower.startsWith("document ") || lower.startsWith("document1")
                || lower.startsWith("dokumen") || lower.contains("writer") || lower.contains("文字")) {
            return TYPE_WRITER;
        }
        if (lower.endsWith(".xlsx") || lower.endsWith(".xls") || lower.endsWith(".et")
                || lower.endsWith(".csv") || lower.endsWith(".ods") || lower.endsWith(".xlsm")
                || lower.startsWith("book ") || lower.startsWith("book1")
                || lower.startsWith("sheet ") || lower.contains("spreadsheet") || lower.contains("表格")) {
            return TYPE_SHEET;
        }
        if (lower.endsWith(".pptx") || lower.endsWith(".ppt") || lower.endsWith(".dps")
                || lower.endsWith(".odp") || lower.endsWith(".ppsx")
                || lower.startsWith("presentation ") || lower.startsWith("presentation1")
                || lower.startsWith("slide ") || lower.contains("presentation") || lower.contains("演示")) {
            return TYPE_SLIDE;
        }
        if (lower.endsWith(".pdf") || lower.contains(" pdf") || lower.equals("pdf")) {
            return TYPE_PDF;
        }
        return TYPE_HOME;
    }

    static String displayGroupName(String docType) {
        if (TYPE_WRITER.equals(docType)) return "WPS Writer";
        if (TYPE_SHEET.equals(docType)) return "WPS Spreadsheets";
        if (TYPE_SLIDE.equals(docType)) return "WPS Presentation";
        if (TYPE_PDF.equals(docType)) return "WPS PDF";
        return "WPS Office";
    }

    static int primaryColor(String docType) {
        if (TYPE_WRITER.equals(docType)) return 0xFF1A73E8;
        if (TYPE_SHEET.equals(docType)) return 0xFF1E8E3E;
        if (TYPE_SLIDE.equals(docType)) return 0xFFE8710A;
        if (TYPE_PDF.equals(docType)) return 0xFFD93025;
        return 0xFFEA4335;
    }

    private static int darkColor(String docType) {
        if (TYPE_WRITER.equals(docType)) return 0xFF1557B0;
        if (TYPE_SHEET.equals(docType)) return 0xFF137333;
        if (TYPE_SLIDE.equals(docType)) return 0xFFC25E00;
        if (TYPE_PDF.equals(docType)) return 0xFFA50E0E;
        return 0xFFC5221F;
    }

    private static String badgeGlyph(String docType) {
        if (TYPE_WRITER.equals(docType)) return "W";
        if (TYPE_SHEET.equals(docType)) return "S";
        if (TYPE_SLIDE.equals(docType)) return "P";
        if (TYPE_PDF.equals(docType)) return "PDF";
        return "W";
    }

    static Bitmap createIconBitmap(String docType, int sizePx, int stackCount) {
        int size = Math.max(64, sizePx);
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        float pad = size * 0.08f;
        float radius = size * 0.22f;

        // Stacked back-card accent when 2+ documents of the same type are open
        if (stackCount > 1) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x55FFFFFF);
            RectF backCard = new RectF(pad + size * 0.07f, pad * 0.35f,
                    size - pad * 0.45f, size - pad - size * 0.05f);
            canvas.drawRoundRect(backCard, radius, radius, paint);
        }

        RectF card = new RectF(pad, stackCount > 1 ? pad + size * 0.04f : pad,
                stackCount > 1 ? size - pad - size * 0.04f : size - pad, size - pad);
        paint.setShader(new LinearGradient(card.left, card.top, card.right, card.bottom,
                primaryColor(docType), darkColor(docType), Shader.TileMode.CLAMP));
        canvas.drawRoundRect(card, radius, radius, paint);
        paint.setShader(null);

        // Subtle inner highlight border
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1.5f, size * 0.018f));
        paint.setColor(0x38FFFFFF);
        canvas.drawRoundRect(card, radius, radius, paint);

        // Centered bold glyph ("W", "S", "P", "PDF")
        String glyph = badgeGlyph(docType);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(glyph.length() > 1 ? size * 0.27f : size * 0.46f);
        Paint.FontMetrics fm = paint.getFontMetrics();
        float textY = card.centerY() - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(glyph, card.centerX(), textY, paint);

        // Count pill badge when stacked (stackCount > 1)
        if (stackCount > 1) {
            String countText = stackCount > 9 ? "9+" : String.valueOf(stackCount);
            float badgeR = size * 0.17f;
            float cx = size - badgeR - size * 0.03f;
            float cy = size - badgeR - size * 0.03f;
            paint.setColor(0xFF1F2228);
            canvas.drawCircle(cx, cy, badgeR, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1.5f, size * 0.02f));
            paint.setColor(Color.WHITE);
            canvas.drawCircle(cx, cy, badgeR, paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            paint.setTextSize(size * 0.20f);
            Paint.FontMetrics bfm = paint.getFontMetrics();
            canvas.drawText(countText, cx, cy - (bfm.ascent + bfm.descent) * 0.5f, paint);
        }

        return bmp;
    }
}

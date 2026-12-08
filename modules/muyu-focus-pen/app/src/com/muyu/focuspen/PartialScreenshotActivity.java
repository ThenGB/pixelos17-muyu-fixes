package com.muyu.focuspen;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * HyperOS-style Interactive Partial Screenshot Cropper for Xiaomi Focus Pen.
 * Drag with Focus Pen or finger to capture any region, then Save, Copy, or Share.
 */
public final class PartialScreenshotActivity extends Activity {
    private Bitmap mSource;
    private CropCanvasView mCropView;
    private String mCapPath;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);

        mCapPath = getIntent().getStringExtra("path");
        if (mCapPath == null || mCapPath.isEmpty()) {
            mCapPath = "/data/adb/muyu_focus_pen/cap.png";
        }
        try {
            File f = new File(mCapPath);
            if (f.isFile() && f.canRead()) {
                mSource = BitmapFactory.decodeFile(mCapPath);
            }
        } catch (Throwable ignored) {}

        if (mSource != null) {
            setupCropUi();
        } else {
            // Fetch cleanly over localhost HTTP from muyu_focus_pen_daemon (zero SELinux /data/adb restriction!)
            final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            new Thread(new Runnable() {
                @Override public void run() {
                    Bitmap fetched = null;
                    java.net.HttpURLConnection c = null;
                    try {
                        c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:47624/cap.png").openConnection();
                        c.setConnectTimeout(1500);
                        c.setReadTimeout(3000);
                        if (c.getResponseCode() == 200) {
                            java.io.InputStream is = c.getInputStream();
                            fetched = BitmapFactory.decodeStream(is);
                            is.close();
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (c != null) c.disconnect();
                    }
                    final Bitmap bmp = fetched;
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (isFinishing() || isDestroyed()) return;
                            if (bmp == null) {
                                Toast.makeText(PartialScreenshotActivity.this, "Screenshot capture unavailable", Toast.LENGTH_SHORT).show();
                                finish();
                                return;
                            }
                            mSource = bmp;
                            setupCropUi();
                        }
                    });
                }
            }).start();
        }
    }

    private void setupCropUi() {

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        mCropView = new CropCanvasView(this, mSource);
        root.addView(mCropView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top hint pill
        TextView hint = new TextView(this);
        hint.setText("Drag with Focus Pen or finger to crop");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hint.setPadding(dp(16), dp(8), dp(16), dp(8));
        GradientDrawable hBg = new GradientDrawable();
        hBg.setColor(0xCC18191D);
        hBg.setCornerRadius(dp(999));
        hBg.setStroke(dp(1), 0x44FFFFFF);
        hint.setBackground(hBg);
        FrameLayout.LayoutParams hLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hLp.topMargin = dp(38);
        root.addView(hint, hLp);

        // Floating Material You bottom action bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(0xEB1B1C20);
        bBg.setCornerRadius(dp(999));
        bBg.setStroke(dp(1), 0x38FFFFFF);
        bar.setBackground(bBg);

        bar.addView(makeActionBtn("Cancel", 0xFF3A3C42, Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        }));
        bar.addView(makeActionBtn("Full", 0xFF3A3C42, Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { mCropView.selectFull(); }
        }));
        bar.addView(makeActionBtn("Copy", 0xFF2E3B55, 0xFFD3E3FD, new View.OnClickListener() {
            @Override public void onClick(View v) { saveCropped(true, false); }
        }));
        bar.addView(makeActionBtn("Share", 0xFF2E3B55, 0xFFD3E3FD, new View.OnClickListener() {
            @Override public void onClick(View v) { saveCropped(false, true); }
        }));
        bar.addView(makeActionBtn("Save", 0xFF1B6EF3, Color.WHITE, new View.OnClickListener() {
            @Override public void onClick(View v) { saveCropped(false, false); }
        }));

        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        bLp.bottomMargin = dp(38);
        root.addView(bar, bLp);

        setContentView(root);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mSource != null && !mSource.isRecycled()) {
            mSource.recycle();
            mSource = null;
        }
    }

    private TextView makeActionBtn(String label, int bg, int fg, View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(999));
        tv.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(4);
        lp.rightMargin = dp(4);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void saveCropped(boolean copyClip, boolean share) {
        if (mSource == null || mCropView == null) return;
        Rect crop = mCropView.getSourceCropRect();
        if (crop.width() < 8 || crop.height() < 8) {
            Toast.makeText(this, "Selection too small", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Bitmap out = Bitmap.createBitmap(mSource, crop.left, crop.top, crop.width(), crop.height());
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String name = "FocusPen_" + ts + ".png";
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Screenshots");
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri != null) {
                OutputStream os = getContentResolver().openOutputStream(uri);
                if (os != null) {
                    out.compress(Bitmap.CompressFormat.PNG, 100, os);
                    os.flush();
                    os.close();
                }
                if (copyClip) {
                    ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newUri(getContentResolver(), "Partial Screenshot", uri));
                    }
                    Toast.makeText(this, "Saved & copied (" + crop.width() + "×" + crop.height() + ")", Toast.LENGTH_SHORT).show();
                } else if (share) {
                    Intent sh = new Intent(Intent.ACTION_SEND);
                    sh.setType("image/png");
                    sh.putExtra(Intent.EXTRA_STREAM, uri);
                    sh.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(sh, "Share Partial Screenshot"));
                } else {
                    Toast.makeText(this, "Saved " + name + " (" + crop.width() + "×" + crop.height() + ")", Toast.LENGTH_SHORT).show();
                }
            }
            out.recycle();
        } catch (Throwable t) {
            Toast.makeText(this, "Save failed: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static final class CropCanvasView extends View {
        private final Bitmap mBmp;
        private final float mDensity;
        private final RectF mSel = new RectF();
        private final Rect mSrcRect = new Rect();
        private final RectF mDstRect = new RectF();
        private boolean mInit = false;

        private float mStartX, mStartY;
        private int mDragMode = 0; // 0=new, 1=move, 2..5=corners
        private float mLastX, mLastY;

        private final Paint mScrim = new Paint();
        private final Paint mBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHandle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBadgeBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBadgeTxt = new Paint(Paint.ANTI_ALIAS_FLAG);

        CropCanvasView(Context ctx, Bitmap bmp) {
            super(ctx);
            mBmp = bmp;
            mDensity = ctx.getResources().getDisplayMetrics().density;
            mScrim.setColor(0x9A000000);
            mBorder.setColor(0xFF93C5FD);
            mBorder.setStyle(Paint.Style.STROKE);
            mBorder.setStrokeWidth(2.4f * mDensity);
            mHandle.setColor(Color.WHITE);
            mHandle.setStyle(Paint.Style.STROKE);
            mHandle.setStrokeWidth(4.5f * mDensity);
            mHandle.setStrokeCap(Paint.Cap.ROUND);
            mBadgeBg.setColor(0xD818191D);
            mBadgeTxt.setColor(Color.WHITE);
            mBadgeTxt.setTextSize(12f * mDensity);
            mBadgeTxt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        void selectFull() {
            mSel.set(0, 0, getWidth(), getHeight());
            invalidate();
        }

        Rect getSourceCropRect() {
            float vw = Math.max(1f, getWidth());
            float vh = Math.max(1f, getHeight());
            float sx = mBmp.getWidth() / vw;
            float sy = mBmp.getHeight() / vh;
            int l = Math.max(0, Math.min(mBmp.getWidth() - 1, Math.round(mSel.left * sx)));
            int t = Math.max(0, Math.min(mBmp.getHeight() - 1, Math.round(mSel.top * sy)));
            int r = Math.max(l + 1, Math.min(mBmp.getWidth(), Math.round(mSel.right * sx)));
            int b = Math.max(t + 1, Math.min(mBmp.getHeight(), Math.round(mSel.bottom * sy)));
            return new Rect(l, t, r, b);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            mSrcRect.set(0, 0, mBmp.getWidth(), mBmp.getHeight());
            mDstRect.set(0, 0, w, h);
            if (!mInit && w > 0 && h > 0) {
                mInit = true;
                mSel.set(w * 0.20f, h * 0.22f, w * 0.80f, h * 0.72f);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            float x = Math.max(0f, Math.min(getWidth(), ev.getX()));
            float y = Math.max(0f, Math.min(getHeight(), ev.getY()));
            float hit = 34f * mDensity;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    mStartX = mLastX = x;
                    mStartY = mLastY = y;
                    if (Math.hypot(x - mSel.left, y - mSel.top) < hit) mDragMode = 2;
                    else if (Math.hypot(x - mSel.right, y - mSel.top) < hit) mDragMode = 3;
                    else if (Math.hypot(x - mSel.left, y - mSel.bottom) < hit) mDragMode = 4;
                    else if (Math.hypot(x - mSel.right, y - mSel.bottom) < hit) mDragMode = 5;
                    else if (mSel.contains(x, y)) mDragMode = 1;
                    else {
                        mDragMode = 0;
                        mSel.set(x, y, x, y);
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = x - mLastX;
                    float dy = y - mLastY;
                    mLastX = x;
                    mLastY = y;
                    float minS = 48f * mDensity;
                    if (mDragMode == 0) {
                        mSel.set(Math.min(mStartX, x), Math.min(mStartY, y),
                                Math.max(mStartX, x), Math.max(mStartY, y));
                    } else if (mDragMode == 1) {
                        float w = mSel.width(), h = mSel.height();
                        float nl = Math.max(0f, Math.min(getWidth() - w, mSel.left + dx));
                        float nt = Math.max(0f, Math.min(getHeight() - h, mSel.top + dy));
                        mSel.set(nl, nt, nl + w, nt + h);
                    } else if (mDragMode == 2) {
                        mSel.left = Math.min(x, mSel.right - minS);
                        mSel.top = Math.min(y, mSel.bottom - minS);
                    } else if (mDragMode == 3) {
                        mSel.right = Math.max(x, mSel.left + minS);
                        mSel.top = Math.min(y, mSel.bottom - minS);
                    } else if (mDragMode == 4) {
                        mSel.left = Math.min(x, mSel.right - minS);
                        mSel.bottom = Math.max(y, mSel.top + minS);
                    } else if (mDragMode == 5) {
                        mSel.right = Math.max(x, mSel.left + minS);
                        mSel.bottom = Math.max(y, mSel.top + minS);
                    }
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            canvas.drawBitmap(mBmp, mSrcRect, mDstRect, null);

            // Dim outside selection
            canvas.drawRect(0, 0, w, mSel.top, mScrim);
            canvas.drawRect(0, mSel.bottom, w, h, mScrim);
            canvas.drawRect(0, mSel.top, mSel.left, mSel.bottom, mScrim);
            canvas.drawRect(mSel.right, mSel.top, w, mSel.bottom, mScrim);

            // Selection border + L-shaped corner handles
            canvas.drawRect(mSel, mBorder);
            float cl = 20f * mDensity;
            // TL
            canvas.drawLine(mSel.left, mSel.top, mSel.left + cl, mSel.top, mHandle);
            canvas.drawLine(mSel.left, mSel.top, mSel.left, mSel.top + cl, mHandle);
            // TR
            canvas.drawLine(mSel.right - cl, mSel.top, mSel.right, mSel.top, mHandle);
            canvas.drawLine(mSel.right, mSel.top, mSel.right, mSel.top + cl, mHandle);
            // BL
            canvas.drawLine(mSel.left, mSel.bottom - cl, mSel.left, mSel.bottom, mHandle);
            canvas.drawLine(mSel.left, mSel.bottom, mSel.left + cl, mSel.bottom, mHandle);
            // BR
            canvas.drawLine(mSel.right - cl, mSel.bottom, mSel.right, mSel.bottom, mHandle);
            canvas.drawLine(mSel.right, mSel.bottom - cl, mSel.right, mSel.bottom, mHandle);

            // Live pixel size badge
            Rect cr = getSourceCropRect();
            String sz = cr.width() + " × " + cr.height() + " px";
            float tw = mBadgeTxt.measureText(sz);
            float bx = Math.max(12f * mDensity, Math.min(w - tw - 28f * mDensity, mSel.left));
            float by = Math.max(16f * mDensity, mSel.top - 30f * mDensity);
            RectF br = new RectF(bx, by, bx + tw + 20f * mDensity, by + 24f * mDensity);
            canvas.drawRoundRect(br, 12f * mDensity, 12f * mDensity, mBadgeBg);
            canvas.drawText(sz, bx + 10f * mDensity, by + 16f * mDensity, mBadgeTxt);
        }
    }
}

package com.muyu.computeruse;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class SidebarOverlayService extends Service {
    private static final String CHANNEL_ID = "muyu_cu_overlay";
    private static final int NOTIF_ID = 47899;
    private static final int DAEMON_PORT = 47899;

    // Ultra-low-bandwidth sidebar preview parameters (640px WEBP_LOSSY q=68 -> ~12-16 KB active, 0 KB idle)
    private static final int PREVIEW_MAX_W = 640;
    private static final int PREVIEW_QUALITY = 68;

    private WindowManager mWm;
    private Handler mUi;
    private ExecutorService mNet;

    private View mRootView;
    private WindowManager.LayoutParams mParams;
    private boolean mExpanded = false;
    private boolean mInteractiveControl = false;
    private volatile boolean mRunning = false;

    private int mDisplayId = -1;
    private int mVdWidth = 1920;
    private int mVdHeight = 1080;
    private String mLastAction = "Virtual Display active";
    private long mLastRippleSeq = 0;
    private long mLastFrameSeq = 0;
    private int mCollapsedYOffset = 0;

    private TextView mSubtitleView;
    private TextView mStatusView;
    private TextView mControlBtn;
    private PreviewCanvasView mPreviewView;
    private Thread mPollerThread;

    @Override
    public void onCreate() {
        super.onCreate();
        mWm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        mUi = new Handler(Looper.getMainLooper());
        mNet = Executors.newCachedThreadPool();
        startAsForeground();
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Computer Use Sidebar", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Computer Use Active")
                .setContentText("Isolated virtual display running")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
        try {
            Service.class.getMethod("startForeground", int.class, Notification.class, int.class)
                    .invoke(this, NOTIF_ID, notif, 0x40000000);
        } catch (Throwable t) {
            startForeground(NOTIF_ID, notif);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String cmd = intent.getStringExtra("cmd");
        if ("hide".equals(cmd)) {
            mRunning = false;
            removeOverlay();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent.hasExtra("displayId")) mDisplayId = intent.getIntExtra("displayId", mDisplayId);
        if (intent.hasExtra("width")) mVdWidth = intent.getIntExtra("width", mVdWidth);
        if (intent.hasExtra("height")) mVdHeight = intent.getIntExtra("height", mVdHeight);

        if ("expand".equals(cmd)) {
            mExpanded = true;
            mLastFrameSeq = 0;
        } else if ("collapse".equals(cmd)) {
            mExpanded = false;
        } else if ("toggle".equals(cmd)) {
            mExpanded = !mExpanded;
            if (mExpanded) mLastFrameSeq = 0;
        } else {
            mExpanded = intent.getBooleanExtra("expanded", false);
            mLastFrameSeq = 0;
        }

        mRunning = true;
        rebuildOverlay();
        ensurePollerRunning();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        mRunning = false;
        removeOverlay();
        if (mNet != null) mNet.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private int dp(int v) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return Math.round(v * dm.density);
    }

    private void removeOverlay() {
        if (mRootView != null) {
            try { mWm.removeViewImmediate(mRootView); } catch (Throwable ignored) {}
            mRootView = null;
        }
        mSubtitleView = null;
        mStatusView = null;
        mControlBtn = null;
        mPreviewView = null;
    }

    private void rebuildOverlay() {
        removeOverlay();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        lp.format = PixelFormat.TRANSLUCENT;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        lp.setTitle("MuyuComputerUseSidebar");

        if (!mExpanded) {
            lp.width = dp(34);
            lp.height = dp(112);
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = 0;
            lp.y = mCollapsedYOffset;
            mRootView = buildCollapsedPill(lp);
        } else {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int panelW = (dm.widthPixels >= dm.heightPixels)
                    ? Math.min(dp(440), (int) (dm.widthPixels * 0.42f))
                    : (int) (dm.widthPixels * 0.84f);
            lp.width = panelW;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = 0;
            lp.y = 0;
            mRootView = buildExpandedPanel(panelW);
        }
        mParams = lp;
        mWm.addView(mRootView, mParams);
    }

    private View buildCollapsedPill(WindowManager.LayoutParams lp) {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(dp(4), dp(10), dp(4), dp(10));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE0121722);
        bg.setCornerRadii(new float[]{dp(16), dp(16), 0, 0, 0, 0, dp(16), dp(16)});
        bg.setStroke(dp(1), 0xAA00E5FF);
        pill.setBackground(bg);

        View dot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF00E676);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        dotLp.bottomMargin = dp(8);
        pill.addView(dot, dotLp);

        TextView chevron = new TextView(this);
        chevron.setText("‹");
        chevron.setTextColor(0xFFFFFFFF);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        chevron.setTypeface(Typeface.DEFAULT_BOLD);
        chevron.setGravity(Gravity.CENTER);
        pill.addView(chevron);

        TextView tag = new TextView(this);
        tag.setText("CU");
        tag.setTextColor(0xFF80DEEA);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tag.setTypeface(Typeface.DEFAULT_BOLD);
        tag.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tagLp.topMargin = dp(4);
        pill.addView(tag, tagLp);

        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        pill.setOnTouchListener(new View.OnTouchListener() {
            float downRawY;
            int startY;
            boolean dragged;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = ev.getRawY();
                        startY = lp.y;
                        dragged = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = ev.getRawY() - downRawY;
                        if (Math.abs(dy) > touchSlop) dragged = true;
                        if (dragged) {
                            lp.y = startY + Math.round(dy);
                            mCollapsedYOffset = lp.y;
                            try { mWm.updateViewLayout(v, lp); } catch (Throwable ignored) {}
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!dragged) {
                            mExpanded = true;
                            mLastFrameSeq = 0;
                            rebuildOverlay();
                        }
                        return true;
                }
                return false;
            }
        });
        return pill;
    }

    private View buildExpandedPanel(int panelW) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF0101520);
        bg.setCornerRadii(new float[]{dp(20), dp(20), 0, 0, 0, 0, dp(20), dp(20)});
        bg.setStroke(dp(1), 0x6600E5FF);
        panel.setBackground(bg);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hdrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hdrLp.bottomMargin = dp(10);

        View dot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF00E676);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.rightMargin = dp(8);
        header.addView(dot, dotLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Computer Use");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        mSubtitleView = new TextView(this);
        mSubtitleView.setText("Display #" + mDisplayId + " · " + mVdWidth + "×" + mVdHeight + " · Eco");
        mSubtitleView.setTextColor(0xFF90A4AE);
        mSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        titleCol.addView(mSubtitleView);

        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(makeChipBtn("⚙", 0x33FFFFFF, 0xFFE0F7FA, v -> openExternalDisplaySettings()));
        header.addView(makeChipBtn("›", 0x3300E5FF, 0xFFFFFFFF, v -> {
            mExpanded = false;
            rebuildOverlay();
        }));
        header.addView(makeChipBtn("■", 0x44FF5252, 0xFFFF8A80, v -> sendAsync("STOP")));
        panel.addView(header, hdrLp);

        int previewW = panelW - dp(28);
        int previewH = Math.max(dp(180), Math.round(previewW * ((float) mVdHeight / (float) Math.max(1, mVdWidth))));
        FrameLayout previewBox = new FrameLayout(this);
        GradientDrawable pBg = new GradientDrawable();
        pBg.setColor(0xFF05070B);
        pBg.setCornerRadius(dp(12));
        pBg.setStroke(dp(1), 0x33FFFFFF);
        previewBox.setBackground(pBg);
        previewBox.setPadding(dp(2), dp(2), dp(2), dp(2));

        mPreviewView = new PreviewCanvasView(this, mVdWidth, mVdHeight);
        previewBox.addView(mPreviewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, previewH);
        pLp.bottomMargin = dp(8);
        panel.addView(previewBox, pLp);

        mStatusView = new TextView(this);
        mStatusView.setText("● " + mLastAction);
        mStatusView.setTextColor(0xFF80DEEA);
        mStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mStatusView.setSingleLine(true);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = dp(8);
        panel.addView(mStatusView, stLp);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        // Only display-isolated controls (no global HOME/RECENTS that can hijack Display 0 launcher)
        controls.addView(makeNavBtn("◀ Back", v -> sendAsync("KEY 4")));
        controls.addView(makeNavBtn("↗ Main", v -> sendAsync("RETURN")));

        mControlBtn = makeNavBtn(mInteractiveControl ? "Touch: ON" : "Watch", v -> {
            mInteractiveControl = !mInteractiveControl;
            mControlBtn.setText(mInteractiveControl ? "Touch: ON" : "Watch");
            GradientDrawable b = (GradientDrawable) mControlBtn.getBackground();
            b.setColor(mInteractiveControl ? 0x5500E676 : 0x22FFFFFF);
            mControlBtn.setTextColor(mInteractiveControl ? 0xFF00E676 : 0xFFCFD8DC);
        });
        if (mInteractiveControl) {
            ((GradientDrawable) mControlBtn.getBackground()).setColor(0x5500E676);
            mControlBtn.setTextColor(0xFF00E676);
        }
        controls.addView(mControlBtn);
        panel.addView(controls);

        return panel;
    }

    private TextView makeChipBtn(String label, int bgColor, int txtColor, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(txtColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(10));
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(34), dp(30));
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private TextView makeNavBtn(String label, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(0xFFCFD8DC);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(6), dp(7), dp(6), dp(7));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0x22FFFFFF);
        gd.setCornerRadius(dp(10));
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void openExternalDisplaySettings() {
        try {
            Intent i = new Intent("android.settings.CONNECTED_DEVICES_SETTINGS");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {}
    }

    private void sendAsync(String cmd) {
        mNet.execute(() -> sendTextCmd(cmd));
    }

    private String sendTextCmd(String cmd) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", DAEMON_PORT), 1500);
            s.setSoTimeout(3000);
            OutputStream os = s.getOutputStream();
            os.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
            os.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            return br.readLine();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Bitmap fetchFrameIfChanged() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", DAEMON_PORT), 1000);
            s.setSoTimeout(2000);
            OutputStream os = s.getOutputStream();
            String req = "FRAME_DIFF " + PREVIEW_MAX_W + " " + PREVIEW_QUALITY + " " + mLastFrameSeq + "\n";
            os.write(req.getBytes(StandardCharsets.UTF_8));
            os.flush();
            DataInputStream dis = new DataInputStream(s.getInputStream());
            long newSeq = dis.readLong();
            int len = dis.readInt();
            if (newSeq < 0) return null;
            if (len <= 0 || len > 2 * 1024 * 1024) {
                return null; // Unchanged (0 bytes transferred!)
            }
            byte[] data = new byte[len];
            dis.readFully(data);
            mLastFrameSeq = newSeq;
            return BitmapFactory.decodeByteArray(data, 0, len);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void ensurePollerRunning() {
        if (mPollerThread != null && mPollerThread.isAlive()) return;
        mPollerThread = new Thread(() -> {
            int tick = 0;
            int idleTicks = 0;
            while (mRunning) {
                try {
                    if (mExpanded) {
                        Bitmap bmp = fetchFrameIfChanged();
                        if (bmp != null) {
                            idleTicks = 0;
                            mUi.post(() -> {
                                if (mPreviewView != null && mExpanded) mPreviewView.setFrame(bmp);
                                else bmp.recycle();
                            });
                        } else {
                            idleTicks = Math.min(idleTicks + 1, 30);
                        }
                        if (tick % 3 == 0) pollStatus();
                        tick++;
                        // Adaptive cadence: 140ms (~7 FPS) while changing, 350ms when static (0 KB/s)
                        Thread.sleep(idleTicks >= 10 ? 350 : 140);
                    } else {
                        idleTicks = 0;
                        pollStatus();
                        Thread.sleep(750);
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable ignored) {
                    try { Thread.sleep(500); } catch (InterruptedException ie) { break; }
                }
            }
        }, "cu-sidebar-poll");
        mPollerThread.start();
    }

    private void pollStatus() {
        String json = sendTextCmd("STATUS");
        if (json == null) return;
        try {
            JSONObject obj = new JSONObject(json);
            if (!obj.optBoolean("running", false)) {
                mRunning = false;
                mUi.post(() -> {
                    removeOverlay();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
                return;
            }
            String action = obj.optString("lastAction", mLastAction);
            long rSeq = obj.optLong("rippleSeq", 0);
            float rx = (float) obj.optDouble("rippleX", -1);
            float ry = (float) obj.optDouble("rippleY", -1);
            mUi.post(() -> {
                mLastAction = action;
                if (mStatusView != null) mStatusView.setText("● " + action);
                if (rSeq > mLastRippleSeq) {
                    mLastRippleSeq = rSeq;
                    if (mPreviewView != null && rx >= 0 && ry >= 0) {
                        mPreviewView.showRipple(rx, ry);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private final class PreviewCanvasView extends View {
        private final int mW;
        private final int mH;
        private final Paint mBmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mRipplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mDstRect = new RectF();
        private Bitmap mFrame;
        private float mRippleX = -1, mRippleY = -1;
        private long mRippleStartMs = 0;
        private float mDownX, mDownY;
        private long mDownTime;

        PreviewCanvasView(Context c, int vdW, int vdH) {
            super(c);
            mW = Math.max(1, vdW);
            mH = Math.max(1, vdH);
            mTextPaint.setColor(0xFF78909C);
            mTextPaint.setTextSize(dp(12));
            mTextPaint.setTextAlign(Paint.Align.CENTER);
            mRipplePaint.setStyle(Paint.Style.STROKE);
            mRipplePaint.setStrokeWidth(dp(3));
            mRipplePaint.setColor(0xFF00E5FF);
        }

        void setFrame(Bitmap b) {
            Bitmap old = mFrame;
            mFrame = b;
            invalidate();
            if (old != null && old != b && !old.isRecycled()) old.recycle();
        }

        void showRipple(float vdX, float vdY) {
            mRippleX = vdX;
            mRippleY = vdY;
            mRippleStartMs = System.currentTimeMillis();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.drawColor(0xFF070A10);
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0) return;

            float scale = Math.min((float) vw / mW, (float) vh / mH);
            float dw = mW * scale;
            float dh = mH * scale;
            float left = (vw - dw) * 0.5f;
            float top = (vh - dh) * 0.5f;
            mDstRect.set(left, top, left + dw, top + dh);

            if (mFrame != null && !mFrame.isRecycled()) {
                canvas.drawBitmap(mFrame, null, mDstRect, mBmpPaint);
            } else {
                canvas.drawText("Connecting to Virtual Display...",
                        vw * 0.5f, vh * 0.5f, mTextPaint);
            }

            if (mRippleX >= 0 && mRippleY >= 0) {
                long dt = System.currentTimeMillis() - mRippleStartMs;
                if (dt < 550) {
                    float progress = dt / 550f;
                    mRipplePaint.setAlpha(Math.round(255 * (1f - progress)));
                    float cx = left + (mRippleX / mW) * dw;
                    float cy = top + (mRippleY / mH) * dh;
                    canvas.drawCircle(cx, cy, dp(8) + dp(24) * progress, mRipplePaint);
                    postInvalidateDelayed(30);
                } else {
                    mRippleX = -1;
                    mRippleY = -1;
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!mInteractiveControl) return false;
            float dw = mDstRect.width();
            float dh = mDstRect.height();
            if (dw <= 0 || dh <= 0) return false;
            float vx = Math.max(0, Math.min(mW, ((ev.getX() - mDstRect.left) / dw) * mW));
            float vy = Math.max(0, Math.min(mH, ((ev.getY() - mDstRect.top) / dh) * mH));
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownX = vx;
                    mDownY = vy;
                    mDownTime = System.currentTimeMillis();
                    return true;
                case MotionEvent.ACTION_UP:
                    float dist = (float) Math.hypot(vx - mDownX, vy - mDownY);
                    if (dist < 24f) {
                        sendAsync("TAP " + Math.round(vx) + " " + Math.round(vy));
                    } else {
                        int dur = (int) Math.max(100, Math.min(1200, System.currentTimeMillis() - mDownTime));
                        sendAsync("SWIPE " + Math.round(mDownX) + " " + Math.round(mDownY)
                                + " " + Math.round(vx) + " " + Math.round(vy) + " " + dur);
                    }
                    return true;
            }
            return true;
        }
    }
}

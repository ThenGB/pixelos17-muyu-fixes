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

/**
 * Muyu Computer Use Sidebar Overlay Service (v1.3.0)
 * - 3 display modes:
 *     1. Collapsed edge pill (0 bytes/s)
 *     2. Compact expanded sidebar (Eco: 640px WEBP q=68, ~7fps active / 0 KB/s idle)
 *     3. Maximized floating live view (Dynamic HD: 1440px WEBP q=82, ~24fps active / 0 KB/s idle)
 * - One-tap Takeover Control toggle (maps touch & swipe to Virtual Display with visual border cue).
 */
public final class SidebarOverlayService extends Service {
    private static final String CHANNEL_ID = "muyu_cu_overlay";
    private static final int NOTIF_ID = 47899;
    private static final int DAEMON_PORT = 47899;

    // Eco sidebar preview parameters (~12-16 KB active, 0 KB idle)
    private static final int ECO_MAX_W = 640;
    private static final int ECO_QUALITY = 68;
    private static final int ECO_ACTIVE_MS = 140;  // ~7 FPS
    private static final int ECO_IDLE_MS = 350;

    // Maximized HD live takeover parameters (crisp text + fluid ~24 FPS active, 0 KB idle)
    private static final int MAX_HD_W = 1440;
    private static final int MAX_HD_QUALITY = 82;
    private static final int MAX_ACTIVE_MS = 42;   // ~24 FPS
    private static final int MAX_IDLE_MS = 220;

    private WindowManager mWm;
    private Handler mUi;
    private ExecutorService mNet;

    private View mRootView;
    private WindowManager.LayoutParams mParams;
    private volatile boolean mExpanded = false;
    private volatile boolean mMaximized = false;
    private volatile boolean mInteractiveControl = false;
    private volatile boolean mRunning = false;

    private int mDisplayId = -1;
    private int mVdWidth = 1920;
    private int mVdHeight = 1080;
    private String mLastAction = "Virtual Display active";
    private long mLastRippleSeq = 0;
    private volatile long mLastFrameSeq = 0;
    private int mCollapsedYOffset = 0;

    private TextView mSubtitleView;
    private TextView mStatusView;
    private TextView mControlBtn;
    private FrameLayout mPreviewBox;
    private PreviewCanvasView mPreviewView;
    private Thread mPollerThread;
    private final Object mPollWakeLock = new Object();
    private final Object mStreamLock = new Object();
    private Socket mStreamSocket;
    private OutputStream mStreamOut;
    private DataInputStream mStreamIn;
    private byte[] mFrameBuf = new byte[65536];
    private final Object mBmpPoolLock = new Object();
    private Bitmap mSpareBmp;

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
            mMaximized = false;
            mInteractiveControl = false;
            closeStreamLocked();
            wakePoller();
            removeOverlay();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent.hasExtra("displayId")) mDisplayId = intent.getIntExtra("displayId", mDisplayId);
        if (intent.hasExtra("width")) mVdWidth = intent.getIntExtra("width", mVdWidth);
        if (intent.hasExtra("height")) mVdHeight = intent.getIntExtra("height", mVdHeight);

        if ("maximize".equals(cmd)) {
            mExpanded = true;
            mMaximized = true;
            mLastFrameSeq = 0;
        } else if ("expand".equals(cmd)) {
            mExpanded = true;
            mMaximized = false;
            mLastFrameSeq = 0;
        } else if ("collapse".equals(cmd)) {
            mExpanded = false;
            mMaximized = false;
            closeStreamLocked();
        } else if ("toggle".equals(cmd)) {
            mExpanded = !mExpanded;
            if (!mExpanded) {
                mMaximized = false;
                closeStreamLocked();
            } else {
                mLastFrameSeq = 0;
            }
        } else {
            mExpanded = intent.getBooleanExtra("expanded", false);
            mMaximized = false;
            mLastFrameSeq = 0;
        }

        mRunning = true;
        rebuildOverlay();
        ensurePollerRunning();
        wakePoller();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        mRunning = false;
        closeStreamLocked();
        wakePoller();
        synchronized (mBmpPoolLock) {
            if (mSpareBmp != null && !mSpareBmp.isRecycled()) mSpareBmp.recycle();
            mSpareBmp = null;
        }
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
        mPreviewBox = null;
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

        DisplayMetrics dm = getResources().getDisplayMetrics();
        if (!mExpanded) {
            lp.width = dp(34);
            lp.height = dp(112);
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = 0;
            lp.y = mCollapsedYOffset;
            mRootView = buildCollapsedPill(lp);
        } else if (mMaximized) {
            int maxW = Math.round(dm.widthPixels * 0.90f);
            int maxH = Math.round(dm.heightPixels * 0.88f);
            lp.width = maxW;
            lp.height = maxH;
            lp.gravity = Gravity.CENTER;
            lp.x = 0;
            lp.y = 0;
            mRootView = buildExpandedPanel(maxW, maxH, true);
        } else {
            int panelW = (dm.widthPixels >= dm.heightPixels)
                    ? Math.min(dp(440), (int) (dm.widthPixels * 0.42f))
                    : (int) (dm.widthPixels * 0.84f);
            lp.width = panelW;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            lp.x = 0;
            lp.y = 0;
            mRootView = buildExpandedPanel(panelW, 0, false);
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
                            mMaximized = false;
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

    private View buildExpandedPanel(int panelW, int panelH, boolean maximized) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(maximized ? 16 : 14), dp(12), dp(maximized ? 16 : 14), dp(12));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(maximized ? 0xF70C111B : 0xF0101520);
        if (maximized) {
            bg.setCornerRadius(dp(22));
            bg.setStroke(dp(2), mInteractiveControl ? 0xAA00E676 : 0x8800E5FF);
        } else {
            bg.setCornerRadii(new float[]{dp(20), dp(20), 0, 0, 0, 0, dp(20), dp(20)});
            bg.setStroke(dp(1), mInteractiveControl ? 0x9900E676 : 0x6600E5FF);
        }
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
        dotBg.setColor(mInteractiveControl ? 0xFF00E676 : 0xFF00E5FF);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dotLp.rightMargin = dp(8);
        header.addView(dot, dotLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(maximized ? "Computer Use · Live Studio" : "Computer Use");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, maximized ? 15 : 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        mSubtitleView = new TextView(this);
        updateSubtitleText();
        mSubtitleView.setTextColor(maximized ? 0xFF80DEEA : 0xFF90A4AE);
        mSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        titleCol.addView(mSubtitleView);

        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // Maximize / Restore toggle button
        header.addView(makeChipBtn(maximized ? "⤡" : "⤢",
                maximized ? 0x4400E676 : 0x3300E5FF,
                0xFFFFFFFF,
                v -> {
                    mMaximized = !mMaximized;
                    mLastFrameSeq = 0; // Force immediate re-encode at new dynamic quality!
                    rebuildOverlay();
                }));

        header.addView(makeChipBtn("›", 0x33FFFFFF, 0xFFE0F7FA, v -> {
            mExpanded = false;
            mMaximized = false;
            rebuildOverlay();
        }));
        header.addView(makeChipBtn("■", 0x44FF5252, 0xFFFF8A80, v -> sendAsync("STOP")));
        panel.addView(header, hdrLp);

        mPreviewBox = new FrameLayout(this);
        updatePreviewBorder();
        mPreviewBox.setPadding(dp(2), dp(2), dp(2), dp(2));

        mPreviewView = new PreviewCanvasView(this, mVdWidth, mVdHeight);
        mPreviewBox.addView(mPreviewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams pLp;
        if (maximized) {
            pLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        } else {
            int previewW = panelW - dp(28);
            int previewH = Math.max(dp(180), Math.round(previewW * ((float) mVdHeight / (float) Math.max(1, mVdWidth))));
            pLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, previewH);
        }
        pLp.bottomMargin = dp(8);
        panel.addView(mPreviewBox, pLp);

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
        controls.addView(makeNavBtn("◀ Back", v -> sendAsync("KEY 4")));
        if (maximized) {
            controls.addView(makeNavBtn("↵ Enter", v -> sendAsync("KEY 66")));
        }
        controls.addView(makeNavBtn("↗ Main", v -> sendAsync("RETURN")));

        mControlBtn = makeNavBtn(mInteractiveControl ? "🖐 Takeover: ON" : "👁 View Only", v -> {
            mInteractiveControl = !mInteractiveControl;
            refreshControlVisuals();
        });
        controls.addView(mControlBtn);
        refreshControlVisuals();
        panel.addView(controls);

        return panel;
    }

    private void updateSubtitleText() {
        if (mSubtitleView == null) return;
        String modeTag = mMaximized ? "HD 24fps" : "Eco";
        String ctrlTag = mInteractiveControl ? " · Control ON" : "";
        mSubtitleView.setText("Display #" + mDisplayId + " · " + mVdWidth + "×" + mVdHeight
                + " · " + modeTag + ctrlTag);
    }

    private void updatePreviewBorder() {
        if (mPreviewBox == null) return;
        GradientDrawable pBg = new GradientDrawable();
        pBg.setColor(0xFF05070B);
        pBg.setCornerRadius(dp(12));
        pBg.setStroke(dp(mInteractiveControl ? 2 : 1),
                mInteractiveControl ? 0xCC00E676 : 0x33FFFFFF);
        mPreviewBox.setBackground(pBg);
    }

    private void refreshControlVisuals() {
        if (mControlBtn != null) {
            mControlBtn.setText(mInteractiveControl ? "🖐 Takeover: ON" : "👁 View Only");
            GradientDrawable b = (GradientDrawable) mControlBtn.getBackground();
            b.setColor(mInteractiveControl ? 0x5500E676 : 0x22FFFFFF);
            mControlBtn.setTextColor(mInteractiveControl ? 0xFF00E676 : 0xFFCFD8DC);
        }
        updatePreviewBorder();
        updateSubtitleText();
    }

    private TextView makeChipBtn(String label, int bgColor, int txtColor, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextColor(txtColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(10));
        b.setBackground(gd);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(32));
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
        b.setPadding(dp(6), dp(8), dp(6), dp(8));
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

    private void wakePoller() {
        synchronized (mPollWakeLock) {
            mPollWakeLock.notifyAll();
        }
    }

    private void sleepWakeable(long ms) throws InterruptedException {
        synchronized (mPollWakeLock) {
            if (!mRunning) return;
            mPollWakeLock.wait(Math.max(10L, ms));
        }
    }

    private void closeStreamLocked() {
        synchronized (mStreamLock) {
            if (mStreamOut != null) {
                try {
                    mStreamOut.write("QUIT\n".getBytes(StandardCharsets.UTF_8));
                    mStreamOut.flush();
                } catch (Throwable ignored) {}
            }
            if (mStreamSocket != null) {
                try { mStreamSocket.close(); } catch (Throwable ignored) {}
            }
            mStreamSocket = null;
            mStreamOut = null;
            mStreamIn = null;
        }
    }

    private Bitmap fetchFrameIfChanged() {
        boolean hd = mMaximized;
        int reqW = hd ? MAX_HD_W : ECO_MAX_W;
        int reqQ = hd ? MAX_HD_QUALITY : ECO_QUALITY;
        synchronized (mStreamLock) {
            try {
                if (mStreamSocket == null || mStreamSocket.isClosed()) {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress("127.0.0.1", DAEMON_PORT), 1000);
                    s.setSoTimeout(3000);
                    s.setTcpNoDelay(true);
                    OutputStream os = s.getOutputStream();
                    os.write("FRAME_STREAM\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    mStreamSocket = s;
                    mStreamOut = os;
                    mStreamIn = new DataInputStream(s.getInputStream());
                }
                String req = "NEXT " + reqW + " " + reqQ + " " + mLastFrameSeq + "\n";
                mStreamOut.write(req.getBytes(StandardCharsets.UTF_8));
                mStreamOut.flush();
                long newSeq = mStreamIn.readLong();
                int len = mStreamIn.readInt();
                if (newSeq < 0) return null;
                if (len <= 0 || len > 4 * 1024 * 1024) {
                    return null; // Unchanged (0 bytes transferred!)
                }
                if (mFrameBuf.length < len) {
                    mFrameBuf = new byte[Math.min(4 * 1024 * 1024, Math.max(len, mFrameBuf.length * 2))];
                }
                mStreamIn.readFully(mFrameBuf, 0, len);
                mLastFrameSeq = newSeq;
                return decodeReusableBitmap(mFrameBuf, len);
            } catch (Throwable ignored) {
                closeStreamLocked();
                return null;
            }
        }
    }

    private Bitmap decodeReusableBitmap(byte[] data, int len) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inMutable = true;
        opts.inSampleSize = 1;
        Bitmap candidate;
        synchronized (mBmpPoolLock) {
            candidate = mSpareBmp;
            mSpareBmp = null;
        }
        if (candidate != null && !candidate.isRecycled()) {
            opts.inBitmap = candidate;
            try {
                return BitmapFactory.decodeByteArray(data, 0, len, opts);
            } catch (IllegalArgumentException mismatch) {
                try { candidate.recycle(); } catch (Throwable ignored) {}
                opts.inBitmap = null;
            }
        }
        return BitmapFactory.decodeByteArray(data, 0, len, opts);
    }

    private void ensurePollerRunning() {
        if (mPollerThread != null && mPollerThread.isAlive()) return;
        mPollerThread = new Thread(() -> {
            int tick = 0;
            int idleTicks = 0;
            while (mRunning) {
                try {
                    if (mExpanded) {
                        boolean hd = mMaximized;
                        Bitmap bmp = fetchFrameIfChanged();
                        if (bmp != null) {
                            idleTicks = 0;
                            mUi.post(() -> {
                                if (mPreviewView != null && mExpanded) {
                                    mPreviewView.setFrame(bmp);
                                } else {
                                    synchronized (mBmpPoolLock) {
                                        if (mSpareBmp != null && mSpareBmp != bmp && !mSpareBmp.isRecycled()) mSpareBmp.recycle();
                                        mSpareBmp = bmp;
                                    }
                                }
                            });
                        } else {
                            idleTicks = Math.min(idleTicks + 1, 30);
                        }
                        int statusMod = hd ? 10 : 3;
                        if (tick % statusMod == 0) pollStatus();
                        tick++;
                        int sleepMs = hd
                                ? (idleTicks >= 16 ? MAX_IDLE_MS : MAX_ACTIVE_MS)
                                : (idleTicks >= 10 ? ECO_IDLE_MS : ECO_ACTIVE_MS);
                        sleepWakeable(sleepMs);
                    } else {
                        idleTicks = 0;
                        closeStreamLocked();
                        pollStatus();
                        sleepWakeable(2000);
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable ignored) {
                    try { sleepWakeable(500); } catch (InterruptedException ie) { break; }
                }
            }
            closeStreamLocked();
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
            if (old != null && old != b && !old.isRecycled()) {
                synchronized (mBmpPoolLock) {
                    if (mSpareBmp == null) {
                        mSpareBmp = old;
                    } else {
                        if (mSpareBmp != old && !mSpareBmp.isRecycled()) mSpareBmp.recycle();
                        mSpareBmp = old;
                    }
                }
            }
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
                    showRipple(vx, vy);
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

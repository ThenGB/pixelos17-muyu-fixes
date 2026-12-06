package com.muyu.wfdsink;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Muyu Wireless Display (Miracast Primary Sink) Receiver Activity.
 *
 * - Auto-discoverable immediately when opened (configurable)
 * - Prominent ON/OFF Master Toggle
 * - Live animated discovery radar pulse + incoming approval card
 * - Quality preset selector (1080p60 / 1080p30 / 720p60), UIBC Touch Control, Auto-Accept, Rename
 * - Fullscreen hardware-accelerated SurfaceView Cast Stage with dynamic portrait/landscape aspect scaling
 *   and auto-hiding frosted-glass telemetry HUD (Resolution, FPS, Mbps, Codec, Audio, Fit/Fill, Mute, Disconnect).
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {

    public static final String EXTRA_DIRECT_HOST = "direct_host";
    public static final String EXTRA_DIRECT_PORT = "direct_port";

    // Palette — Refined Dark Material 3 Surface with Luminous Cyan/Emerald Accents
    private static final int COL_BG = 0xFF0E1117;
    private static final int COL_CARD = 0xFF171C26;
    private static final int COL_CARD_ELEV = 0xFF1E2534;
    private static final int COL_BORDER = 0xFF283144;
    private static final int COL_TEXT_PRI = 0xFFF2F5FA;
    private static final int COL_TEXT_SEC = 0xFF9AA5BA;
    private static final int COL_ACCENT = 0xFF34D399;      // Emerald (Discoverable ON)
    private static final int COL_ACCENT_BLUE = 0xFF60A5FA; // Sky Blue (Streaming)
    private static final int COL_ACCENT_AMBER = 0xFFFBBF24;
    private static final int COL_DANGER = 0xFFEF4444;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mIo = Executors.newSingleThreadExecutor();

    // Root containers
    private FrameLayout mRoot;
    private ScrollView mLobbyContainer;
    private FrameLayout mStageContainer;

    // Lobby UI widgets
    private RadarPulseView mRadarView;
    private TextView mStatusBadge;
    private TextView mStatusHeadline;
    private TextView mStatusSub;
    private Switch mMasterToggle;
    private LinearLayout mPendingCard;
    private TextView mPendingText;
    private TextView mDeviceNameValue;
    private TextView mPreset1080p60, mPreset1080p30, mPreset720p60;
    private Switch mSwAutoDiscover, mSwKeepBg, mSwAutoAccept, mSwUibc;
    private TextView mFooterInfo;

    // Fullscreen Cast Stage widgets
    private SurfaceView mSurfaceView;
    private volatile boolean mSurfaceReady = false;
    private LinearLayout mHudBar;
    private TextView mHudTitle;
    private TextView mHudStats;
    private TextView mHudOrientBtn;
    private TextView mHudScaleBtn;
    private TextView mHudMuteBtn;
    private int mOrientMode = 0; // 0=Auto, 1=Landscape, 2=Portrait
    private boolean mHudVisible = true;
    private final Runnable mHideHudRunnable = () -> setHudVisible(false);

    // Runtime state
    private volatile boolean mReceiverOn = false;
    private volatile boolean mSuppressToggleCb = false;
    private volatile boolean mPolling = false;
    private volatile DaemonClient.Status mLastStatus = new DaemonClient.Status();
    private volatile MiracastSession mActiveSession = null;
    private volatile String mActiveSessionKey = "";
    private volatile String mPendingDirectHost = null;
    private volatile int mPendingDirectPort = 7236;
    private volatile int mVideoW = 1920;
    private volatile int mVideoH = 1080;
    private volatile int mSavedWifiDisplayOn = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COL_BG);
        getWindow().setNavigationBarColor(COL_BG);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        buildUi();
        handleIntent(getIntent());

        // Auto-enable & become discoverable immediately when app opens!
        if (mPendingDirectHost == null && SinkPrefs.isAutoDiscoverOnOpen(this)) {
            setReceiverEnabled(true);
        } else {
            syncInitialStatus();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String directHost = intent.getStringExtra(EXTRA_DIRECT_HOST);
        int directPort = intent.getIntExtra(EXTRA_DIRECT_PORT, 7236);
        if (directHost != null && !directHost.trim().isEmpty()) {
            mPendingDirectHost = directHost.trim();
            mPendingDirectPort = directPort;
            enterCastStage("Direct Miracast (" + mPendingDirectHost + ")");
            startSessionWhenSurfaceReady(mPendingDirectHost, mPendingDirectPort);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        mPolling = true;
        schedulePoll(150);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mPolling = false;
        mMain.removeCallbacks(mPollRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mPolling = false;
        mMain.removeCallbacksAndMessages(null);
        stopActiveSessionOnly();
        if (!SinkPrefs.isKeepInBackground(this)) {
            // Restore tablet back to normal Miracast Source mode cleanly when app closes!
            mIo.submit(DaemonClient::stop);
            setWifiDisplayArbitration(false);
            WfdSinkService.update(this, false, null);
        }
        mIo.shutdown();
    }

    // ==================== UI Construction (Material 3 Expressive) ====================

    private void buildUi() {
        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(COL_BG);

        // --- 1. Lobby Container ---
        mLobbyContainer = new ScrollView(this);
        mLobbyContainer.setFillViewport(true);
        mLobbyContainer.setBackgroundColor(COL_BG);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(24);
        int padV = dp(20);
        col.setPadding(padH, dp(36), padH, padV);

        // Constrain max width nicely on wide tablet screens
        FrameLayout.LayoutParams colWrapperLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mLobbyContainer.addView(col, colWrapperLp);

        LinearLayout centerBox = new LinearLayout(this);
        centerBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            dp(640), ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.gravity = Gravity.CENTER_HORIZONTAL;
        // On narrow portrait screens fall back to match_parent
        int screenW = getResources().getDisplayMetrics().widthPixels;
        if (screenW < dp(688)) cLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        col.addView(centerBox, cLp);

        // Header Row (App Title + Master ON/OFF Switch Pill)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(16));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        TextView appTitle = new TextView(this);
        appTitle.setText("Wireless Display");
        appTitle.setTextColor(COL_TEXT_PRI);
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        appTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        TextView appSubtitle = new TextView(this);
        appSubtitle.setText("Miracast / Magic Cast Receiver • 1080p60 HW");
        appSubtitle.setTextColor(COL_TEXT_SEC);
        appSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        titleBox.addView(appTitle);
        titleBox.addView(appSubtitle);
        header.addView(titleBox, tbLp);

        // Master Toggle Pill
        LinearLayout togglePill = new LinearLayout(this);
        togglePill.setOrientation(LinearLayout.HORIZONTAL);
        togglePill.setGravity(Gravity.CENTER_VERTICAL);
        togglePill.setBackground(roundRect(COL_CARD_ELEV, COL_BORDER, dp(24), dp(1)));
        togglePill.setPadding(dp(16), dp(8), dp(12), dp(8));

        TextView toggleLbl = new TextView(this);
        toggleLbl.setText("Receiver");
        toggleLbl.setTextColor(COL_TEXT_PRI);
        toggleLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        toggleLbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        toggleLbl.setPadding(0, 0, dp(10), 0);

        mMasterToggle = new Switch(this);
        mMasterToggle.setOnCheckedChangeListener((btn, checked) -> {
            if (!mSuppressToggleCb) setReceiverEnabled(checked);
        });
        togglePill.setOnClickListener(v -> mMasterToggle.setChecked(!mMasterToggle.isChecked()));
        togglePill.addView(toggleLbl);
        togglePill.addView(mMasterToggle);
        header.addView(togglePill);
        centerBox.addView(header);

        // Hero Discovery Card
        LinearLayout heroCard = new LinearLayout(this);
        heroCard.setOrientation(LinearLayout.VERTICAL);
        heroCard.setGravity(Gravity.CENTER_HORIZONTAL);
        heroCard.setBackground(roundRect(COL_CARD, COL_BORDER, dp(24), dp(1)));
        heroCard.setPadding(dp(24), dp(26), dp(24), dp(24));

        mRadarView = new RadarPulseView(this);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(dp(116), dp(116));
        rLp.bottomMargin = dp(14);
        heroCard.addView(mRadarView, rLp);

        mStatusBadge = new TextView(this);
        mStatusBadge.setText("INITIALIZING");
        mStatusBadge.setTextColor(COL_ACCENT);
        mStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mStatusBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mStatusBadge.setLetterSpacing(0.12f);
        mStatusBadge.setPadding(dp(14), dp(5), dp(14), dp(5));
        mStatusBadge.setBackground(roundRect(0x2234D399, 0x5534D399, dp(14), dp(1)));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        heroCard.addView(mStatusBadge, badgeLp);

        mStatusHeadline = new TextView(this);
        mStatusHeadline.setText("Starting Wireless Display Receiver...");
        mStatusHeadline.setTextColor(COL_TEXT_PRI);
        mStatusHeadline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        mStatusHeadline.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mStatusHeadline.setGravity(Gravity.CENTER);
        mStatusHeadline.setPadding(0, dp(12), 0, dp(6));
        heroCard.addView(mStatusHeadline);

        mStatusSub = new TextView(this);
        mStatusSub.setText("Open Cast / Smart View / Wireless Display on your phone and select this tablet.");
        mStatusSub.setTextColor(COL_TEXT_SEC);
        mStatusSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        mStatusSub.setGravity(Gravity.CENTER);
        heroCard.addView(mStatusSub);

        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.bottomMargin = dp(16);
        centerBox.addView(heroCard, heroLp);

        // Incoming Connection Approval Banner (hidden unless Auto-Accept is OFF & peer connects)
        mPendingCard = new LinearLayout(this);
        mPendingCard.setOrientation(LinearLayout.VERTICAL);
        mPendingCard.setBackground(roundRect(0xFF1E293B, COL_ACCENT_BLUE, dp(20), dp(1.5f)));
        mPendingCard.setPadding(dp(20), dp(16), dp(20), dp(16));
        mPendingCard.setVisibility(View.GONE);

        mPendingText = new TextView(this);
        mPendingText.setTextColor(COL_TEXT_PRI);
        mPendingText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        mPendingText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mPendingCard.addView(mPendingText);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(12), 0, 0);
        TextView btnAccept = makePillButton("Accept Cast", COL_ACCENT, 0xFF062016);
        btnAccept.setOnClickListener(v -> sendPendingDecision(true));
        TextView btnReject = makePillButton("Decline", COL_CARD_ELEV, COL_TEXT_PRI);
        btnReject.setOnClickListener(v -> sendPendingDecision(false));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bLp.rightMargin = dp(10);
        btnRow.addView(btnAccept, bLp);
        btnRow.addView(btnReject, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mPendingCard.addView(btnRow);

        LinearLayout.LayoutParams pendLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pendLp.bottomMargin = dp(16);
        centerBox.addView(mPendingCard, pendLp);

        // Settings & Optimization Card
        LinearLayout cfgCard = new LinearLayout(this);
        cfgCard.setOrientation(LinearLayout.VERTICAL);
        cfgCard.setBackground(roundRect(COL_CARD, COL_BORDER, dp(24), dp(1)));
        cfgCard.setPadding(dp(20), dp(18), dp(20), dp(18));

        // 1. Device Display Name Row
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        nameRow.setPadding(0, dp(4), 0, dp(14));
        LinearLayout nameTextCol = new LinearLayout(this);
        nameTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView nameTitle = new TextView(this);
        nameTitle.setText("Visible Display Name");
        nameTitle.setTextColor(COL_TEXT_PRI);
        nameTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nameTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mDeviceNameValue = new TextView(this);
        mDeviceNameValue.setText(SinkPrefs.getDeviceName(this));
        mDeviceNameValue.setTextColor(COL_ACCENT);
        mDeviceNameValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        nameTextCol.addView(nameTitle);
        nameTextCol.addView(mDeviceNameValue);
        nameRow.addView(nameTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView renameBtn = makePillButton("Rename", COL_CARD_ELEV, COL_TEXT_PRI);
        renameBtn.setOnClickListener(v -> showRenameDialog());
        nameRow.addView(renameBtn);
        cfgCard.addView(nameRow);
        cfgCard.addView(makeDivider());

        // 2. Quality Preset Segmented Pills
        TextView qTitle = new TextView(this);
        qTitle.setText("Max Cast Quality");
        qTitle.setTextColor(COL_TEXT_PRI);
        qTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        qTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        qTitle.setPadding(0, dp(12), 0, dp(8));
        cfgCard.addView(qTitle);

        LinearLayout qRow = new LinearLayout(this);
        qRow.setOrientation(LinearLayout.HORIZONTAL);
        qRow.setPadding(0, 0, 0, dp(14));
        mPreset1080p60 = makePresetPill("1080p 60fps", SinkPrefs.QUALITY_1080P60);
        mPreset1080p30 = makePresetPill("1080p 30fps", SinkPrefs.QUALITY_1080P30);
        mPreset720p60 = makePresetPill("720p 60fps", SinkPrefs.QUALITY_720P60);
        LinearLayout.LayoutParams pLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pLp1.rightMargin = dp(8);
        LinearLayout.LayoutParams pLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pLp2.rightMargin = dp(8);
        LinearLayout.LayoutParams pLp3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        qRow.addView(mPreset1080p60, pLp1);
        qRow.addView(mPreset1080p30, pLp2);
        qRow.addView(mPreset720p60, pLp3);
        cfgCard.addView(qRow);
        refreshPresetPills();
        cfgCard.addView(makeDivider());

        // 3. Switches
        mSwAutoDiscover = addSwitchRow(cfgCard, "Discoverable When App Opens",
            "Automatically turns receiver ON & visible when opened",
            SinkPrefs.isAutoDiscoverOnOpen(this),
            v -> SinkPrefs.setAutoDiscoverOnOpen(this, v));
        cfgCard.addView(makeDivider());

        mSwAutoAccept = addSwitchRow(cfgCard, "Auto-Accept Incoming Cast",
            "Connect phones instantly without confirmation popup",
            SinkPrefs.isAutoAccept(this),
            v -> {
                SinkPrefs.setAutoAccept(this, v);
                mIo.submit(() -> DaemonClient.setAutoAccept(v));
            });
        cfgCard.addView(makeDivider());

        mSwUibc = addSwitchRow(cfgCard, "Input Control Back-Channel (UIBC)",
            "Touch, keyboard & trackpad control on supported phones",
            SinkPrefs.isUibcEnabled(this),
            v -> SinkPrefs.setUibcEnabled(this, v));
        cfgCard.addView(makeDivider());

        mSwKeepBg = addSwitchRow(cfgCard, "Keep Discoverable in Background",
            "Stay visible after closing app (uses foreground service)",
            SinkPrefs.isKeepInBackground(this),
            v -> {
                SinkPrefs.setKeepInBackground(this, v);
                if (mReceiverOn) {
                    WfdSinkService.update(this, v, "Discoverable as " + SinkPrefs.getDeviceName(this));
                }
            });

        LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cfgLp.bottomMargin = dp(16);
        centerBox.addView(cfgCard, cfgLp);

        // Footer (Hardware Codec + Direct IP Connect option)
        LinearLayout footRow = new LinearLayout(this);
        footRow.setOrientation(LinearLayout.HORIZONTAL);
        footRow.setGravity(Gravity.CENTER_VERTICAL);
        mFooterInfo = new TextView(this);
        mFooterInfo.setText("Decoder: c2.qti.avc/hevc.low_latency • Audio: Low-Latency AAC/LPCM");
        mFooterInfo.setTextColor(COL_TEXT_SEC);
        mFooterInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        footRow.addView(mFooterInfo, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView directBtn = makePillButton("Direct IP", COL_CARD_ELEV, COL_TEXT_SEC);
        directBtn.setOnClickListener(v -> showDirectConnectDialog());
        footRow.addView(directBtn);
        centerBox.addView(footRow);

        // --- 2. Fullscreen Cast Stage Container ---
        mStageContainer = new FrameLayout(this);
        mStageContainer.setBackgroundColor(Color.BLACK);
        mStageContainer.setVisibility(View.GONE);

        mSurfaceView = new SurfaceView(this);
        mSurfaceView.getHolder().addCallback(this);
        FrameLayout.LayoutParams svLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        svLp.gravity = Gravity.CENTER;
        mStageContainer.addView(mSurfaceView, svLp);

        // Touch handler on Cast Stage: forwards to UIBC + toggles HUD on tap
        mStageContainer.setOnTouchListener((v, ev) -> {
            MiracastSession sess = mActiveSession;
            if (sess != null && SinkPrefs.isUibcEnabled(this)) {
                sess.dispatchTouch(ev, mSurfaceView.getWidth(), mSurfaceView.getHeight());
            }
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (!mHudVisible) {
                    setHudVisible(true);
                } else {
                    scheduleHudAutoHide();
                }
            }
            return true;
        });

        // Floating Frosted-Glass HUD Pill at top of Cast Stage
        mHudBar = new LinearLayout(this);
        mHudBar.setOrientation(LinearLayout.HORIZONTAL);
        mHudBar.setGravity(Gravity.CENTER_VERTICAL);
        mHudBar.setBackground(roundRect(0xCC121722, 0x66475569, dp(24), dp(1)));
        mHudBar.setPadding(dp(18), dp(10), dp(14), dp(10));

        LinearLayout hudTextCol = new LinearLayout(this);
        hudTextCol.setOrientation(LinearLayout.VERTICAL);
        mHudTitle = new TextView(this);
        mHudTitle.setText("Casting");
        mHudTitle.setTextColor(COL_TEXT_PRI);
        mHudTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mHudTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mHudStats = new TextView(this);
        mHudStats.setText("Connecting...");
        mHudStats.setTextColor(COL_ACCENT);
        mHudStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hudTextCol.addView(mHudTitle);
        hudTextCol.addView(mHudStats);
        mHudBar.addView(hudTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mHudOrientBtn = makePillButton("Auto", 0xFF232C3F, COL_TEXT_PRI);
        mHudOrientBtn.setOnClickListener(v -> {
            mOrientMode = (mOrientMode + 1) % 3;
            applyStageOrientation();
            scheduleHudAutoHide();
        });

        mHudScaleBtn = makePillButton(SinkPrefs.getScaleMode(this) == SinkPrefs.SCALE_FILL ? "Fill" : "Fit",
            0xFF232C3F, COL_TEXT_PRI);
        mHudScaleBtn.setOnClickListener(v -> {
            int next = (SinkPrefs.getScaleMode(this) == SinkPrefs.SCALE_FIT) ? SinkPrefs.SCALE_FILL : SinkPrefs.SCALE_FIT;
            SinkPrefs.setScaleMode(this, next);
            mHudScaleBtn.setText(next == SinkPrefs.SCALE_FILL ? "Fill" : "Fit");
            applyVideoAspectLayout();
            scheduleHudAutoHide();
        });

        mHudMuteBtn = makePillButton("Audio", 0xFF232C3F, COL_TEXT_PRI);
        mHudMuteBtn.setOnClickListener(v -> {
            MiracastSession s = mActiveSession;
            if (s != null) {
                boolean next = !s.isMuted();
                s.setMuted(next);
                mHudMuteBtn.setText(next ? "Muted" : "Audio");
                mHudMuteBtn.setTextColor(next ? COL_ACCENT_AMBER : COL_TEXT_PRI);
            }
            scheduleHudAutoHide();
        });

        TextView hudDiscBtn = makePillButton("Disconnect", COL_DANGER, Color.WHITE);
        hudDiscBtn.setOnClickListener(v -> disconnectCurrentCast());

        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spLp.leftMargin = dp(8);
        mHudBar.addView(mHudOrientBtn, spLp);
        mHudBar.addView(mHudScaleBtn, spLp);
        mHudBar.addView(mHudMuteBtn, spLp);
        mHudBar.addView(hudDiscBtn, spLp);

        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
            Math.min(screenW - dp(32), dp(780)), ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hudLp.topMargin = dp(24);
        mStageContainer.addView(mHudBar, hudLp);

        mRoot.addView(mLobbyContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mRoot.addView(mStageContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(mRoot);
    }

    // ==================== Receiver Control & Polling ====================

    private void syncInitialStatus() {
        mIo.submit(() -> {
            DaemonClient.Status st = DaemonClient.getStatus();
            mMain.post(() -> applyDaemonStatus(st));
        });
    }

    private void setReceiverEnabled(boolean enable) {
        mReceiverOn = enable;
        mSuppressToggleCb = true;
        mMasterToggle.setChecked(enable);
        mSuppressToggleCb = false;

        if (enable) {
            setWifiDisplayArbitration(true);
            mRadarView.setMode(RadarPulseView.MODE_DISCOVERABLE);
            mStatusBadge.setText("STARTING");
            mStatusHeadline.setText("Enabling Miracast Receiver...");
            String name = SinkPrefs.getDeviceName(this);
            boolean autoAccept = SinkPrefs.isAutoAccept(this);
            if (SinkPrefs.isKeepInBackground(this)) {
                WfdSinkService.update(this, true, "Discoverable as " + name);
            }
            mIo.submit(() -> {
                DaemonClient.Status st = DaemonClient.start(name, autoAccept);
                mMain.post(() -> applyDaemonStatus(st));
            });
        } else {
            stopActiveSessionOnly();
            exitCastStage();
            WfdSinkService.update(this, false, null);
            mRadarView.setMode(RadarPulseView.MODE_OFF);
            mStatusBadge.setText("OFF");
            mStatusBadge.setTextColor(COL_TEXT_SEC);
            mStatusBadge.setBackground(roundRect(0x229AA5BA, 0x449AA5BA, dp(12), dp(1)));
            mStatusHeadline.setText("Wireless Display Receiver is Off");
            mStatusSub.setText("Turn ON the Receiver toggle above to make this tablet discoverable for Miracast / Magic Cast.");
            mIo.submit(() -> {
                DaemonClient.Status st = DaemonClient.stop();
                setWifiDisplayArbitration(false);
                mMain.post(() -> applyDaemonStatus(st));
            });
        }
    }

    private void setWifiDisplayArbitration(boolean sinkOn) {
        try {
            if (sinkOn) {
                if (mSavedWifiDisplayOn < 0) {
                    mSavedWifiDisplayOn = Settings.Global.getInt(getContentResolver(), "wifi_display_on", 1);
                }
                Settings.Global.putInt(getContentResolver(), "wifi_display_on", 0);
            } else if (mSavedWifiDisplayOn >= 0) {
                int restore = mSavedWifiDisplayOn;
                mSavedWifiDisplayOn = -1;
                Settings.Global.putInt(getContentResolver(), "wifi_display_on", restore);
            }
        } catch (Throwable ignored) {}
    }

    private final Runnable mPollRunnable = () -> {
        if (!mPolling) return;
        mIo.submit(() -> {
            DaemonClient.Status st = DaemonClient.getStatus();
            mMain.post(() -> {
                applyDaemonStatus(st);
                if (mPolling) schedulePoll(mActiveSession != null ? 1500 : 600);
            });
        });
    };

    private void schedulePoll(long delayMs) {
        mMain.removeCallbacks(mPollRunnable);
        mMain.postDelayed(mPollRunnable, delayMs);
    }

    private void applyDaemonStatus(DaemonClient.Status st) {
        mLastStatus = st;
        if (!st.daemonReachable) {
            mRadarView.setMode(RadarPulseView.MODE_OFF);
            mStatusBadge.setText("DAEMON OFFLINE");
            mStatusBadge.setTextColor(COL_DANGER);
            mStatusBadge.setBackground(roundRect(0x22EF4444, 0x55EF4444, dp(12), dp(1)));
            mStatusHeadline.setText("WFD Sink Daemon Not Running");
            mStatusSub.setText("Ensure the muyu-wfd-sink KernelSU module is enabled and reboot.");
            return;
        }

        mReceiverOn = st.enabled;
        if (mMasterToggle.isChecked() != st.enabled) {
            mSuppressToggleCb = true;
            mMasterToggle.setChecked(st.enabled);
            mSuppressToggleCb = false;
        }

        // Handle pending approval card
        if (!st.pendingPeerMac.isEmpty()) {
            mPendingCard.setVisibility(View.VISIBLE);
            mPendingText.setText("Incoming Cast from \"" + st.pendingPeerName + "\"");
        } else {
            mPendingCard.setVisibility(View.GONE);
        }

        // If a P2P peer connected and IP is resolved -> start live Miracast Sink session!
        if (st.groupFormed && !st.peerIp.isEmpty()) {
            String key = st.peerIp + ":" + st.rtspPort;
            if (!key.equals(mActiveSessionKey) || mActiveSession == null) {
                mActiveSessionKey = key;
                String peerLabel = !st.peerName.isEmpty() ? st.peerName : st.peerIp;
                enterCastStage(peerLabel);
                startSessionWhenSurfaceReady(st.peerIp, st.rtspPort);
            }
            return;
        }

        // If P2P group dropped while casting (and not a manual direct-IP session) -> exit cast stage
        if (!st.groupFormed && mActiveSession != null && mPendingDirectHost == null) {
            stopActiveSessionOnly();
            exitCastStage();
        }

        // Update Lobby status
        if (!st.enabled) {
            mRadarView.setMode(RadarPulseView.MODE_OFF);
            mStatusBadge.setText("OFF");
            mStatusBadge.setTextColor(COL_TEXT_SEC);
            mStatusBadge.setBackground(roundRect(0x229AA5BA, 0x449AA5BA, dp(12), dp(1)));
            mStatusHeadline.setText("Wireless Display Receiver is Off");
            mStatusSub.setText("Turn ON the Receiver toggle above to make this tablet discoverable for Miracast / Magic Cast.");
        } else if ("CONNECTING".equals(st.p2pState) || "RESOLVING_IP".equals(st.p2pState)) {
            mRadarView.setMode(RadarPulseView.MODE_CONNECTING);
            mStatusBadge.setText("CONNECTING");
            mStatusBadge.setTextColor(COL_ACCENT_AMBER);
            mStatusBadge.setBackground(roundRect(0x22FBBF24, 0x55FBBF24, dp(12), dp(1)));
            String pn = !st.peerName.isEmpty() ? st.peerName : "Phone";
            mStatusHeadline.setText("Connecting to " + pn + "...");
            mStatusSub.setText("Negotiating Wi-Fi Direct group & IP address...");
        } else if (st.discoverable) {
            mRadarView.setMode(RadarPulseView.MODE_DISCOVERABLE);
            mStatusBadge.setText("DISCOVERABLE • WFD SINK");
            mStatusBadge.setTextColor(COL_ACCENT);
            mStatusBadge.setBackground(roundRect(0x2234D399, 0x5534D399, dp(12), dp(1)));
            mStatusHeadline.setText("Ready as \"" + st.deviceName + "\"");
            mStatusSub.setText("On your phone, open Cast / Magic Cast / Smart View / Wireless Display and tap \"" + st.deviceName + "\".");
        } else {
            mRadarView.setMode(RadarPulseView.MODE_CONNECTING);
            mStatusBadge.setText("STARTING P2P");
            mStatusBadge.setTextColor(COL_ACCENT_BLUE);
            mStatusBadge.setBackground(roundRect(0x2260A5FA, 0x5560A5FA, dp(12), dp(1)));
            mStatusHeadline.setText("Initializing Wi-Fi Direct Sink...");
            mStatusSub.setText("Activating Primary Sink beacon on p2p0...");
        }
    }

    private void sendPendingDecision(boolean accept) {
        String mac = mLastStatus.pendingPeerMac;
        mPendingCard.setVisibility(View.GONE);
        if (mac != null && !mac.isEmpty()) {
            mIo.submit(() -> {
                DaemonClient.Status st = DaemonClient.approve(mac, accept);
                mMain.post(() -> applyDaemonStatus(st));
            });
        }
    }

    // ==================== Cast Stage & Surface Lifecycle ====================

    private void enterCastStage(String peerTitle) {
        mLobbyContainer.setVisibility(View.GONE);
        mStageContainer.setVisibility(View.VISIBLE);
        mHudTitle.setText(peerTitle);
        mHudStats.setText("Connecting RTSP...");
        setHudVisible(true);
        setImmersiveMode(true);
        WfdSinkService.update(this, true, "Casting from " + peerTitle);
    }

    private void exitCastStage() {
        mPendingDirectHost = null;
        mActiveSessionKey = "";
        mOrientMode = 0;
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (mHudOrientBtn != null) {
            mHudOrientBtn.setText("Auto");
            mHudOrientBtn.setTextColor(COL_TEXT_PRI);
        }
        mStageContainer.setVisibility(View.GONE);
        mLobbyContainer.setVisibility(View.VISIBLE);
        setImmersiveMode(false);
        if (!SinkPrefs.isKeepInBackground(this)) {
            WfdSinkService.update(this, false, null);
        } else if (mReceiverOn) {
            WfdSinkService.update(this, true, "Discoverable as " + SinkPrefs.getDeviceName(this));
        }
    }

    private void applyStageOrientation() {
        if (mOrientMode == 1) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            mHudOrientBtn.setText("Land");
            mHudOrientBtn.setTextColor(COL_ACCENT);
        } else if (mOrientMode == 2) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            mHudOrientBtn.setText("Port");
            mHudOrientBtn.setTextColor(COL_ACCENT);
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            mHudOrientBtn.setText("Auto");
            mHudOrientBtn.setTextColor(COL_TEXT_PRI);
        }
        mMain.postDelayed(this::applyVideoAspectLayout, 180);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (mStageContainer != null && mStageContainer.getVisibility() == View.VISIBLE) {
            int kc = event.getKeyCode();
            // Never intercept hardware volume/power/mute keys
            if (kc != KeyEvent.KEYCODE_VOLUME_UP && kc != KeyEvent.KEYCODE_VOLUME_DOWN
                    && kc != KeyEvent.KEYCODE_VOLUME_MUTE && kc != KeyEvent.KEYCODE_POWER) {
                MiracastSession sess = mActiveSession;
                if (sess != null && SinkPrefs.isUibcEnabled(this) && sess.dispatchKeyEvent(event)) {
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        if (mStageContainer != null && mStageContainer.getVisibility() == View.VISIBLE) {
            MiracastSession sess = mActiveSession;
            if (sess != null && SinkPrefs.isUibcEnabled(this) && sess.dispatchGenericMotion(ev)) {
                return true;
            }
        }
        return super.dispatchGenericMotionEvent(ev);
    }

    @SuppressWarnings("deprecation")
    private void setImmersiveMode(boolean immersive) {
        View decor = getWindow().getDecorView();
        if (immersive) {
            decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private void setHudVisible(boolean visible) {
        mHudVisible = visible;
        mHudBar.animate().alpha(visible ? 1f : 0f).setDuration(200)
            .withStartAction(() -> { if (visible) mHudBar.setVisibility(View.VISIBLE); })
            .withEndAction(() -> { if (!visible) mHudBar.setVisibility(View.GONE); })
            .start();
        if (visible) scheduleHudAutoHide();
    }

    private void scheduleHudAutoHide() {
        mMain.removeCallbacks(mHideHudRunnable);
        mMain.postDelayed(mHideHudRunnable, 4000);
    }

    private String mWaitHost = null;
    private int mWaitPort = 7236;

    private void startSessionWhenSurfaceReady(String host, int port) {
        stopActiveSessionOnly();
        mWaitHost = host;
        mWaitPort = port;
        if (mSurfaceReady && mSurfaceView.getHolder().getSurface() != null && mSurfaceView.getHolder().getSurface().isValid()) {
            launchSession(host, port, mSurfaceView.getHolder().getSurface());
        }
    }

    private void launchSession(String host, int port, Surface surface) {
        mWaitHost = null;
        int quality = SinkPrefs.getQualityPreset(this);
        boolean uibc = SinkPrefs.isUibcEnabled(this);
        MiracastSession sess = new MiracastSession(host, port, surface, quality, uibc, new MiracastSession.Callback() {
            @Override
            public void onSessionState(String message) {
                mMain.post(() -> mHudStats.setText(message));
            }

            @Override
            public void onStreamingStarted(int width, int height, int fps) {
                mVideoW = width;
                mVideoH = height;
                mMain.post(() -> {
                    applyVideoAspectLayout();
                    mHudStats.setText(width + "×" + height + " • " + fps + " fps • Starting stream...");
                    scheduleHudAutoHide();
                });
            }

            @Override
            public void onVideoSizeChanged(int width, int height) {
                mVideoW = width;
                mVideoH = height;
                mMain.post(MainActivity.this::applyVideoAspectLayout);
            }

            @Override
            public void onTelemetry(int width, int height, float fps, float mbps, String videoCodec, String audioCodec, boolean uibcActive) {
                String line = String.format(Locale.US, "%d×%d • %.0f fps • %.1f Mbps • %s • %s%s",
                    width, height, fps, mbps, videoCodec, audioCodec, uibcActive ? " • UIBC" : "");
                mMain.post(() -> mHudStats.setText(line));
            }

            @Override
            public void onSessionEnded(String reason) {
                mMain.post(() -> {
                    Toast.makeText(MainActivity.this, "Cast ended: " + reason, Toast.LENGTH_SHORT).show();
                    disconnectCurrentCast();
                });
            }
        });
        mActiveSession = sess;
        sess.start();
    }

    private void applyVideoAspectLayout() {
        int sw = mStageContainer.getWidth();
        int sh = mStageContainer.getHeight();
        if (sw <= 0 || sh <= 0 || mVideoW <= 0 || mVideoH <= 0) return;

        float videoRatio = (float) mVideoW / (float) mVideoH;
        float screenRatio = (float) sw / (float) sh;
        int targetW, targetH;
        boolean fill = SinkPrefs.getScaleMode(this) == SinkPrefs.SCALE_FILL;
        if ((!fill && videoRatio > screenRatio) || (fill && videoRatio < screenRatio)) {
            targetW = sw;
            targetH = Math.round(sw / videoRatio);
        } else {
            targetH = sh;
            targetW = Math.round(sh * videoRatio);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(targetW, targetH);
        lp.gravity = Gravity.CENTER;
        mSurfaceView.setLayoutParams(lp);
    }

    private void stopActiveSessionOnly() {
        MiracastSession s = mActiveSession;
        mActiveSession = null;
        if (s != null) s.stop();
    }

    private void disconnectCurrentCast() {
        stopActiveSessionOnly();
        boolean wasDirect = (mPendingDirectHost != null);
        exitCastStage();
        if (!wasDirect) {
            mIo.submit(() -> {
                DaemonClient.Status st = DaemonClient.disconnectPeer();
                mMain.post(() -> applyDaemonStatus(st));
            });
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        mSurfaceReady = true;
        if (mWaitHost != null) {
            launchSession(mWaitHost, mWaitPort, holder.getSurface());
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        applyVideoAspectLayout();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        mSurfaceReady = false;
        stopActiveSessionOnly();
    }

    // ==================== Dialogs & UI Helpers ====================

    private void showRenameDialog() {
        EditText et = new EditText(this);
        et.setText(SinkPrefs.getDeviceName(this));
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setSelection(et.getText().length());
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Visible Display Name")
            .setView(et)
            .setPositiveButton("Save", (d, w) -> {
                String n = et.getText().toString().trim();
                if (!n.isEmpty()) {
                    SinkPrefs.setDeviceName(this, n);
                    mDeviceNameValue.setText(n);
                    mIo.submit(() -> {
                        DaemonClient.Status st = DaemonClient.rename(n);
                        mMain.post(() -> applyDaemonStatus(st));
                    });
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showDirectConnectDialog() {
        EditText et = new EditText(this);
        et.setHint("192.168.49.1:7236");
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Direct Miracast RTSP Source")
            .setMessage("Enter Source IP:port to connect directly over Wi-Fi / Loopback:")
            .setView(et)
            .setPositiveButton("Connect", (d, w) -> {
                String raw = et.getText().toString().trim();
                if (raw.isEmpty()) return;
                String host = raw;
                int port = 7236;
                int colon = raw.indexOf(':');
                if (colon > 0) {
                    host = raw.substring(0, colon).trim();
                    try { port = Integer.parseInt(raw.substring(colon + 1).trim()); } catch (Exception ignored) {}
                }
                mPendingDirectHost = host;
                mPendingDirectPort = port;
                enterCastStage("Direct: " + host);
                startSessionWhenSurfaceReady(host, port);
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private TextView makePresetPill(String label, final int preset) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(10), dp(10), dp(10), dp(10));
        tv.setOnClickListener(v -> {
            SinkPrefs.setQualityPreset(this, preset);
            refreshPresetPills();
        });
        return tv;
    }

    private void refreshPresetPills() {
        int cur = SinkPrefs.getQualityPreset(this);
        stylePreset(mPreset1080p60, cur == SinkPrefs.QUALITY_1080P60);
        stylePreset(mPreset1080p30, cur == SinkPrefs.QUALITY_1080P30);
        stylePreset(mPreset720p60, cur == SinkPrefs.QUALITY_720P60);
    }

    private void stylePreset(TextView tv, boolean selected) {
        if (selected) {
            tv.setBackground(roundRect(0x3334D399, COL_ACCENT, dp(14), dp(1.5f)));
            tv.setTextColor(COL_ACCENT);
        } else {
            tv.setBackground(roundRect(COL_CARD_ELEV, COL_BORDER, dp(14), dp(1)));
            tv.setTextColor(COL_TEXT_SEC);
        }
    }

    private interface BoolConsumer { void accept(boolean v); }

    private Switch addSwitchRow(LinearLayout parent, String title, String sub, boolean initVal, BoolConsumer onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(12), 0, dp(12));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COL_TEXT_PRI);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(COL_TEXT_SEC);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        textCol.addView(t);
        textCol.addView(s);
        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(initVal);
        sw.setOnCheckedChangeListener((b, c) -> onChange.accept(c));
        row.setOnClickListener(v -> sw.setChecked(!sw.isChecked()));
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private TextView makePillButton(String text, int bg, int fg) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(14), dp(8), dp(14), dp(8));
        tv.setBackground(roundRect(bg, 0x00000000, dp(16), 0));
        return tv;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(0xFF232B3D);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private GradientDrawable roundRect(int fill, int stroke, int radiusPx, float strokePx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        if (strokePx > 0) gd.setStroke(Math.round(strokePx), stroke);
        return gd;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    // ==================== Animated Radar Pulse Indicator ====================

    private static final class RadarPulseView extends View {
        static final int MODE_OFF = 0;
        static final int MODE_DISCOVERABLE = 1;
        static final int MODE_CONNECTING = 2;

        private final Paint mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int mMode = MODE_OFF;
        private float mPhase = 0f;

        RadarPulseView(Context ctx) {
            super(ctx);
            mRingPaint.setStyle(Paint.Style.STROKE);
            mRingPaint.setStrokeWidth(4f);
            mCorePaint.setStyle(Paint.Style.FILL);
            mIconPaint.setStyle(Paint.Style.STROKE);
            mIconPaint.setStrokeWidth(5f);
            mIconPaint.setStrokeCap(Paint.Cap.ROUND);
            mIconPaint.setColor(0xFFFFFFFF);
        }

        void setMode(int mode) {
            if (mMode != mode) {
                mMode = mode;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float maxR = Math.min(cx, cy) - 6f;
            float coreR = maxR * 0.44f;

            int color = (mMode == MODE_DISCOVERABLE) ? COL_ACCENT
                      : (mMode == MODE_CONNECTING) ? COL_ACCENT_AMBER
                      : 0xFF475569;

            if (mMode != MODE_OFF) {
                mPhase = (mPhase + 0.018f) % 1f;
                for (int i = 0; i < 2; i++) {
                    float p = (mPhase + i * 0.5f) % 1f;
                    float r = coreR + p * (maxR - coreR);
                    int alpha = Math.round((1f - p) * 180f);
                    mRingPaint.setColor((alpha << 24) | (color & 0x00FFFFFF));
                    c.drawCircle(cx, cy, r, mRingPaint);
                }
                postInvalidateOnAnimation();
            } else {
                mRingPaint.setColor(0x44475569);
                c.drawCircle(cx, cy, maxR * 0.72f, mRingPaint);
            }

            mCorePaint.setColor((0x33 << 24) | (color & 0x00FFFFFF));
            c.drawCircle(cx, cy, coreR * 1.15f, mCorePaint);
            mCorePaint.setColor(color);
            c.drawCircle(cx, cy, coreR * 0.86f, mCorePaint);

            // Minimal crisp wireless cast arcs inside core
            mIconPaint.setColor(mMode == MODE_OFF ? 0xFFCBD5E1 : 0xFF062016);
            RectF screen = new RectF(cx - coreR * 0.42f, cy - coreR * 0.30f, cx + coreR * 0.42f, cy + coreR * 0.30f);
            c.drawRoundRect(screen, 6f, 6f, mIconPaint);
        }
    }
}

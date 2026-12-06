package com.muyu.sunshine;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Material 3 Sunshine GameStream Host Control Center for Xiaomi Pad 7 Pro (SM8635).
 */
public final class MainActivity extends Activity {

    private static final int COL_BG          = 0xFF0E1117;
    private static final int COL_CARD        = 0xFF171C26;
    private static final int COL_CARD_ELEV   = 0xFF1E2534;
    private static final int COL_BORDER      = 0xFF283144;
    private static final int COL_TEXT_PRI    = 0xFFF2F5FA;
    private static final int COL_TEXT_SEC    = 0xFF9AA5BA;
    private static final int COL_AMBER       = 0xFFFBBF24;
    private static final int COL_EMERALD     = 0xFF34D399;
    private static final int COL_SKY         = 0xFF60A5FA;
    private static final int COL_DANGER      = 0xFFEF4444;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mIo = Executors.newSingleThreadExecutor();
    private volatile boolean mPolling = false;
    private volatile boolean mSuppressCb = false;
    private HostClient.Status mLast = new HostClient.Status();

    private Switch mMasterToggle;
    private TextView mStatusBadge;
    private TextView mStatusHeadline;
    private TextView mStatusSub;
    private TextView mTelemetryBar;
    private TextView mBtnStopStream;

    private LinearLayout mPairCard;
    private TextView mPairTitle;
    private EditText mPinInput;

    private TextView mHostNameVal;
    private TextView mFps60, mFps90, mFps120, mFps144;
    private TextView mFec0, mFec10, mFec20;
    private Switch mSwGamesOnVd, mSwMuteLocal, mSwScreenOff, mSwAutoBoot, mSwAutoPair;
    private TextView mPairedSummary;
    private TextView mBtnUnpairAll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(COL_BG);
        getWindow().setNavigationBarColor(COL_BG);
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mPolling = true;
        pollNow();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mPolling = false;
        mMain.removeCallbacks(mPollTick);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mPolling = false;
        mMain.removeCallbacksAndMessages(null);
        mIo.shutdown();
    }

    private final Runnable mPollTick = this::pollNow;

    private void pollNow() {
        if (!mPolling) return;
        mIo.submit(() -> {
            HostClient.Status st = HostClient.getStatus();
            mMain.post(() -> {
                applyStatus(st);
                if (mPolling) {
                    mMain.removeCallbacks(mPollTick);
                    mMain.postDelayed(mPollTick, st.streaming || st.pairPending ? 800 : 1500);
                }
            });
        });
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(COL_BG);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setPadding(dp(24), dp(36), dp(24), dp(28));
        sv.addView(outer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int scrW = getResources().getDisplayMetrics().widthPixels;
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                scrW < dp(700) ? ViewGroup.LayoutParams.MATCH_PARENT : dp(660),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.gravity = Gravity.CENTER_HORIZONTAL;
        outer.addView(col, cLp);

        // 1. Header + Master Host Toggle
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(0, 0, 0, dp(16));

        LinearLayout tCol = new LinearLayout(this);
        tCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("Sunshine GameStream Host");
        title.setTextColor(COL_TEXT_PRI);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        TextView sub = new TextView(this);
        sub.setText("SM8635 Cortex-X4 LTO • HEVC/HDR10 144 Hz • 2nd Screen VD");
        sub.setTextColor(COL_TEXT_SEC);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tCol.addView(title);
        tCol.addView(sub);
        hdr.addView(tCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(roundRect(COL_CARD_ELEV, COL_BORDER, dp(24), dp(1)));
        pill.setPadding(dp(14), dp(7), dp(10), dp(7));
        TextView pLbl = new TextView(this);
        pLbl.setText("Host");
        pLbl.setTextColor(COL_TEXT_PRI);
        pLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pLbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        pLbl.setPadding(0, 0, dp(8), 0);
        mMasterToggle = new Switch(this);
        mMasterToggle.setOnCheckedChangeListener((b, c) -> {
            if (!mSuppressCb) {
                mIo.submit(() -> {
                    HostClient.Status st = c ? HostClient.startHost() : HostClient.stopHost();
                    mMain.post(() -> applyStatus(st));
                });
            }
        });
        pill.setOnClickListener(v -> mMasterToggle.setChecked(!mMasterToggle.isChecked()));
        pill.addView(pLbl);
        pill.addView(mMasterToggle);
        hdr.addView(pill);
        col.addView(hdr);

        // 2. Hero Status & Telemetry Card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setBackground(roundRect(COL_CARD, COL_BORDER, dp(24), dp(1)));
        hero.setPadding(dp(22), dp(22), dp(22), dp(20));

        mStatusBadge = new TextView(this);
        mStatusBadge.setText("CONNECTING...");
        mStatusBadge.setTextColor(COL_AMBER);
        mStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        mStatusBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mStatusBadge.setLetterSpacing(0.11f);
        mStatusBadge.setPadding(dp(14), dp(5), dp(14), dp(5));
        mStatusBadge.setBackground(roundRect(0x22FBBF24, 0x55FBBF24, dp(14), dp(1)));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        hero.addView(mStatusBadge, badgeLp);

        mStatusHeadline = new TextView(this);
        mStatusHeadline.setText("Checking Sunshine Daemon...");
        mStatusHeadline.setTextColor(COL_TEXT_PRI);
        mStatusHeadline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mStatusHeadline.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mStatusHeadline.setGravity(Gravity.CENTER);
        mStatusHeadline.setPadding(0, dp(10), 0, dp(4));
        hero.addView(mStatusHeadline);

        mStatusSub = new TextView(this);
        mStatusSub.setText("Open Moonlight on another phone, tablet, or PC on the same Wi-Fi.");
        mStatusSub.setTextColor(COL_TEXT_SEC);
        mStatusSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        mStatusSub.setGravity(Gravity.CENTER);
        hero.addView(mStatusSub);

        mTelemetryBar = new TextView(this);
        mTelemetryBar.setVisibility(View.GONE);
        mTelemetryBar.setTextColor(COL_EMERALD);
        mTelemetryBar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mTelemetryBar.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mTelemetryBar.setGravity(Gravity.CENTER);
        mTelemetryBar.setBackground(roundRect(0x2234D399, 0x4434D399, dp(12), dp(1)));
        mTelemetryBar.setPadding(dp(14), dp(7), dp(14), dp(7));
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = dp(12);
        hero.addView(mTelemetryBar, tLp);

        mBtnStopStream = makePillButton("Stop Active Stream", COL_DANGER, Color.WHITE);
        mBtnStopStream.setVisibility(View.GONE);
        mBtnStopStream.setOnClickListener(v -> mIo.submit(() -> {
            HostClient.Status st = HostClient.stopStream();
            mMain.post(() -> applyStatus(st));
        }));
        LinearLayout.LayoutParams ssLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ssLp.topMargin = dp(12);
        hero.addView(mBtnStopStream, ssLp);

        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        heroLp.bottomMargin = dp(16);
        col.addView(hero, heroLp);

        // 3. Incoming Moonlight PIN Pairing Banner
        mPairCard = new LinearLayout(this);
        mPairCard.setOrientation(LinearLayout.VERTICAL);
        mPairCard.setBackground(roundRect(0xFF1B2438, COL_AMBER, dp(22), dp(1.5f)));
        mPairCard.setPadding(dp(20), dp(16), dp(20), dp(16));
        mPairCard.setVisibility(View.GONE);

        mPairTitle = new TextView(this);
        mPairTitle.setText("Moonlight Pairing Request");
        mPairTitle.setTextColor(COL_TEXT_PRI);
        mPairTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        mPairTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mPairCard.addView(mPairTitle);

        TextView pairSub = new TextView(this);
        pairSub.setText("Enter the 4-digit PIN displayed in Moonlight:");
        pairSub.setTextColor(COL_TEXT_SEC);
        pairSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        pairSub.setPadding(0, dp(3), 0, dp(10));
        mPairCard.addView(pairSub);

        LinearLayout pinRow = new LinearLayout(this);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);
        mPinInput = new EditText(this);
        mPinInput.setHint("4-digit PIN");
        mPinInput.setHintTextColor(0xFF64748B);
        mPinInput.setTextColor(COL_TEXT_PRI);
        mPinInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mPinInput.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        mPinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        mPinInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        mPinInput.setBackground(roundRect(COL_CARD, COL_BORDER, dp(14), dp(1)));
        mPinInput.setPadding(dp(16), dp(10), dp(16), dp(10));
        LinearLayout.LayoutParams pinLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pinLp.rightMargin = dp(10);
        pinRow.addView(mPinInput, pinLp);

        TextView btnPair = makePillButton("Pair", COL_EMERALD, 0xFF062016);
        btnPair.setOnClickListener(v -> {
            String pin = mPinInput.getText().toString().trim();
            if (pin.length() != 4) {
                Toast.makeText(this, "Enter 4-digit PIN", Toast.LENGTH_SHORT).show();
                return;
            }
            mPinInput.setText("");
            mIo.submit(() -> {
                HostClient.Status st = HostClient.submitPin(pin);
                mMain.post(() -> applyStatus(st));
            });
        });
        TextView btnDecline = makePillButton("Decline", COL_CARD_ELEV, COL_TEXT_PRI);
        btnDecline.setOnClickListener(v -> mIo.submit(() -> {
            HostClient.Status st = HostClient.cancelPair();
            mMain.post(() -> applyStatus(st));
        }));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.rightMargin = dp(8);
        pinRow.addView(btnPair, bLp);
        pinRow.addView(btnDecline);
        mPairCard.addView(pinRow);

        LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pairLp.bottomMargin = dp(16);
        col.addView(mPairCard, pairLp);

        // 4. Native SM8635 Performance & Stream Settings Card
        LinearLayout cfg = new LinearLayout(this);
        cfg.setOrientation(LinearLayout.VERTICAL);
        cfg.setBackground(roundRect(COL_CARD, COL_BORDER, dp(24), dp(1)));
        cfg.setPadding(dp(20), dp(18), dp(20), dp(18));

        // Host Name Row
        LinearLayout nameRow = new LinearLayout(this);
        nameRow.setOrientation(LinearLayout.HORIZONTAL);
        nameRow.setGravity(Gravity.CENTER_VERTICAL);
        nameRow.setPadding(0, dp(2), 0, dp(12));
        LinearLayout nCol = new LinearLayout(this);
        nCol.setOrientation(LinearLayout.VERTICAL);
        TextView nT = new TextView(this);
        nT.setText("Moonlight Host Name");
        nT.setTextColor(COL_TEXT_PRI);
        nT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nT.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mHostNameVal = new TextView(this);
        mHostNameVal.setText("Xiaomi Pad 7 Pro");
        mHostNameVal.setTextColor(COL_AMBER);
        mHostNameVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        nCol.addView(nT);
        nCol.addView(mHostNameVal);
        nameRow.addView(nCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView renameBtn = makePillButton("Rename", COL_CARD_ELEV, COL_TEXT_PRI);
        renameBtn.setOnClickListener(v -> showRenameDialog());
        nameRow.addView(renameBtn);
        cfg.addView(nameRow);
        cfg.addView(makeDivider());

        // Max Refresh Rate / FPS Cap
        TextView fpsTitle = new TextView(this);
        fpsTitle.setText("Max Advertised Frame Rate (SM8635 Hardware VPU)");
        fpsTitle.setTextColor(COL_TEXT_PRI);
        fpsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        fpsTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        fpsTitle.setPadding(0, dp(12), 0, dp(8));
        cfg.addView(fpsTitle);

        LinearLayout fpsRow = new LinearLayout(this);
        fpsRow.setOrientation(LinearLayout.HORIZONTAL);
        fpsRow.setPadding(0, 0, 0, dp(14));
        mFps60  = makeSegPill("60 fps",  () -> sendCfg("maxFps=60"));
        mFps90  = makeSegPill("90 fps",  () -> sendCfg("maxFps=90"));
        mFps120 = makeSegPill("120 fps", () -> sendCfg("maxFps=120"));
        mFps144 = makeSegPill("144 fps", () -> sendCfg("maxFps=144"));
        addRowPills(fpsRow, mFps60, mFps90, mFps120, mFps144);
        cfg.addView(fpsRow);
        cfg.addView(makeDivider());

        // Reed-Solomon FEC Strength
        TextView fecTitle = new TextView(this);
        fecTitle.setText("Wi-Fi Error Correction (ARM64 NEON Reed-Solomon FEC)");
        fecTitle.setTextColor(COL_TEXT_PRI);
        fecTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        fecTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        fecTitle.setPadding(0, dp(12), 0, dp(8));
        cfg.addView(fecTitle);

        LinearLayout fecRow = new LinearLayout(this);
        fecRow.setOrientation(LinearLayout.HORIZONTAL);
        fecRow.setPadding(0, 0, 0, dp(14));
        mFec0  = makeSegPill("Off (Lowest BW)", () -> sendCfg("fecPct=0"));
        mFec10 = makeSegPill("10% Balanced",    () -> sendCfg("fecPct=10"));
        mFec20 = makeSegPill("20% Solid Wi-Fi", () -> sendCfg("fecPct=20"));
        addRowPills(fecRow, mFec0, mFec10, mFec20);
        cfg.addView(fecRow);
        cfg.addView(makeDivider());

        mSwGamesOnVd = addSwitchRow(cfg, "Launch Games on 2nd Virtual Display",
                "Creates an exact-aspect independent 2nd screen (no black bars, main screen stays free)",
                true, v -> sendCfg("gamesOnVd=" + (v ? "1" : "0")));
        cfg.addView(makeDivider());

        mSwMuteLocal = addSwitchRow(cfg, "Mute Tablet Speakers While Streaming",
                "Routes game audio cleanly to Moonlight without local echo",
                true, v -> sendCfg("muteLocal=" + (v ? "1" : "0")));
        cfg.addView(makeDivider());

        mSwScreenOff = addSwitchRow(cfg, "Turn Off Tablet Screen While Streaming",
                "Powers down display panel during GameStream to save battery & heat",
                false, v -> sendCfg("screenOff=" + (v ? "1" : "0")));
        cfg.addView(makeDivider());

        mSwAutoBoot = addSwitchRow(cfg, "Auto-Start Host on Boot",
                "Automatically start mDNS & Moonlight Host service at boot",
                true, v -> sendCfg("autoBoot=" + (v ? "1" : "0")));
        cfg.addView(makeDivider());

        mSwAutoPair = addSwitchRow(cfg, "Quick Auto-Pair PIN (1234)",
                "Accept Moonlight pairing automatically with PIN 1234 (trusted LAN only)",
                false, v -> sendCfg("autoPair=" + (v ? "1" : "0")));

        LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cfgLp.bottomMargin = dp(16);
        col.addView(cfg, cfgLp);

        // 5. Paired Clients Card
        LinearLayout pairInfoCard = new LinearLayout(this);
        pairInfoCard.setOrientation(LinearLayout.HORIZONTAL);
        pairInfoCard.setGravity(Gravity.CENTER_VERTICAL);
        pairInfoCard.setBackground(roundRect(COL_CARD, COL_BORDER, dp(20), dp(1)));
        pairInfoCard.setPadding(dp(20), dp(14), dp(16), dp(14));

        mPairedSummary = new TextView(this);
        mPairedSummary.setText("Paired Moonlight Clients: 0");
        mPairedSummary.setTextColor(COL_TEXT_PRI);
        mPairedSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pairInfoCard.addView(mPairedSummary, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mBtnUnpairAll = makePillButton("Unpair All", COL_CARD_ELEV, COL_DANGER);
        mBtnUnpairAll.setOnClickListener(v -> mIo.submit(() -> {
            HostClient.Status st = HostClient.unpairAll();
            mMain.post(() -> applyStatus(st));
        }));
        pairInfoCard.addView(mBtnUnpairAll);
        col.addView(pairInfoCard);

        setContentView(sv);
    }

    private void applyStatus(HostClient.Status st) {
        mLast = st;
        if (!st.daemonReachable) {
            mStatusBadge.setText("DAEMON OFFLINE");
            mStatusBadge.setTextColor(COL_DANGER);
            mStatusBadge.setBackground(roundRect(0x22EF4444, 0x55EF4444, dp(14), dp(1)));
            mStatusHeadline.setText("Sunshine Host Daemon Not Running");
            mStatusSub.setText("Ensure muyu-sunshine-host KernelSU module is active and reboot.");
            mTelemetryBar.setVisibility(View.GONE);
            mBtnStopStream.setVisibility(View.GONE);
            mPairCard.setVisibility(View.GONE);
            return;
        }

        mSuppressCb = true;
        mMasterToggle.setChecked(st.enabled);
        mSwGamesOnVd.setChecked(st.gamesOnVirtualDisplay);
        mSwMuteLocal.setChecked(st.muteLocalAudio);
        mSwScreenOff.setChecked(st.turnOffScreen);
        mSwAutoBoot.setChecked(st.autoStartOnBoot);
        mSwAutoPair.setChecked(st.autoPairEnabled);
        mSuppressCb = false;

        mHostNameVal.setText(st.hostName + " • " + st.gameCount + " detected games");
        stylePill(mFps60,  st.maxFps == 60);
        stylePill(mFps90,  st.maxFps == 90);
        stylePill(mFps120, st.maxFps == 120);
        stylePill(mFps144, st.maxFps == 144);
        stylePill(mFec0,   st.fecPct == 0);
        stylePill(mFec10,  st.fecPct == 10);
        stylePill(mFec20,  st.fecPct >= 20);

        if (st.pairPending) {
            mPairCard.setVisibility(View.VISIBLE);
            mPairTitle.setText("Pairing Request from " + (st.pairClientIp.isEmpty() ? "Moonlight" : st.pairClientIp));
        } else {
            mPairCard.setVisibility(View.GONE);
        }

        if (st.streaming) {
            mStatusBadge.setText(st.virtualDisplayActive ? "2ND SCREEN VD • SM8635 HW" : "STREAMING LIVE • SM8635 HW");
            mStatusBadge.setTextColor(COL_EMERALD);
            mStatusBadge.setBackground(roundRect(0x2234D399, 0x5534D399, dp(14), dp(1)));
            mStatusHeadline.setText("Active GameStream" + (st.clientIp.isEmpty() ? "" : " → " + st.clientIp));
            mStatusSub.setText(st.statusNote);
            mTelemetryBar.setVisibility(View.VISIBLE);
            String codecShort = st.codecName.contains("hevc") ? "HEVC" : (st.codecName.contains("avc") ? "H.264" : st.codecName);
            mTelemetryBar.setText(String.format(Locale.US, "%s • %.1f fps • %.1f Mbps • %.1f ms enc • %.2f ms net",
                    codecShort, st.liveFps, st.liveMbps, st.encodeMs, st.avgPacketizeUs / 1000f));
            mBtnStopStream.setVisibility(View.VISIBLE);
        } else if (st.enabled) {
            mStatusBadge.setText("ONLINE • MDNS DISCOVERABLE");
            mStatusBadge.setTextColor(COL_AMBER);
            mStatusBadge.setBackground(roundRect(0x22FBBF24, 0x55FBBF24, dp(14), dp(1)));
            mStatusHeadline.setText("Ready at " + st.localIp + ":" + st.httpPort);
            mStatusSub.setText("In Moonlight, select \"" + st.hostName + "\" or add IP " + st.localIp + " manually.");
            mTelemetryBar.setVisibility(View.GONE);
            mBtnStopStream.setVisibility(View.GONE);
        } else {
            mStatusBadge.setText("OFF • 0% IDLE CPU");
            mStatusBadge.setTextColor(COL_TEXT_SEC);
            mStatusBadge.setBackground(roundRect(0x229AA5BA, 0x449AA5BA, dp(14), dp(1)));
            mStatusHeadline.setText("Sunshine Host is Off");
            mStatusSub.setText("Toggle Host ON above or via Quick Settings to stream games to Moonlight.");
            mTelemetryBar.setVisibility(View.GONE);
            mBtnStopStream.setVisibility(View.GONE);
        }

        int n = st.pairedNames.size();
        mPairedSummary.setText("Paired Moonlight Devices: " + n);
        mBtnUnpairAll.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
    }

    private void sendCfg(String q) {
        mIo.submit(() -> {
            HostClient.Status st = HostClient.setConfig(q);
            mMain.post(() -> applyStatus(st));
        });
    }

    private void showRenameDialog() {
        EditText et = new EditText(this);
        et.setText(mLast.hostName);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Moonlight Host Name")
                .setView(et)
                .setPositiveButton("Save", (d, w) -> {
                    String n = et.getText().toString().trim();
                    if (!n.isEmpty()) sendCfg("name=" + HostClient.enc(n));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private TextView makeSegPill(String text, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(8), dp(9), dp(8), dp(9));
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void addRowPills(LinearLayout row, TextView... pills) {
        for (int i = 0; i < pills.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < pills.length - 1) lp.rightMargin = dp(8);
            row.addView(pills[i], lp);
        }
    }

    private void stylePill(TextView tv, boolean sel) {
        if (sel) {
            tv.setBackground(roundRect(0x33FBBF24, COL_AMBER, dp(14), dp(1.5f)));
            tv.setTextColor(COL_AMBER);
        } else {
            tv.setBackground(roundRect(COL_CARD_ELEV, COL_BORDER, dp(14), dp(1)));
            tv.setTextColor(COL_TEXT_SEC);
        }
    }

    private interface BoolCb { void onChanged(boolean v); }

    private Switch addSwitchRow(LinearLayout parent, String title, String sub, boolean init, BoolCb cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(11), 0, dp(11));

        LinearLayout tc = new LinearLayout(this);
        tc.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COL_TEXT_PRI);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(COL_TEXT_SEC);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tc.addView(t);
        tc.addView(s);
        row.addView(tc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(init);
        sw.setOnCheckedChangeListener((b, c) -> { if (!mSuppressCb) cb.onChanged(c); });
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
        tv.setBackground(roundRect(bg, 0, dp(16), 0));
        return tv;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(0xFF232B3D);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        return v;
    }

    private GradientDrawable roundRect(int fill, int stroke, int rad, float strokePx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(rad);
        if (strokePx > 0) g.setStroke(Math.round(strokePx), stroke);
        return g;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}

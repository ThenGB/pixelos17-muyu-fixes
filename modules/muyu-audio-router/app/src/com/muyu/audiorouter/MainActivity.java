package com.muyu.audiorouter;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Windows-style Adaptive Material You Audio Device Selector, Per-App Audio Router,
 * Format / Sample Rate / Codec Controller, and Complete Mic Test Studio.
 */
public final class MainActivity extends Activity {
    private static final String DAEMON_URL = "http://127.0.0.1:47621";
    private static final int REQ_RECORD_AUDIO = 101;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService mVolExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean mResumed = false;
    private String mLastLiveTelSig = "";
    private final Runnable mLiveTelPoll = new Runnable() {
        @Override
        public void run() {
            if (!mResumed) return;
            mVolExec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        final JSONObject res = httpJson("GET", "/telemetry", null);
                        if (res != null && res.optBoolean("ok", false)) {
                            final JSONObject tel = res.optJSONObject("telemetry");
                            if (tel != null) {
                                final String sig = tel.optBoolean("isPlaying", false) + "|"
                                        + tel.optInt("sampleRateHz", 0) + "|"
                                        + tel.optInt("trackSampleRateHz", 0) + "|"
                                        + tel.optString("codecName", "") + "|"
                                        + tel.optString("bitPerfectStatus", "") + "|"
                                        + tel.optString("activeDeviceName", "");
                                if (!sig.equals(mLastLiveTelSig)) {
                                    mLastLiveTelSig = sig;
                                    mMain.post(new Runnable() {
                                        @Override public void run() {
                                            if (!mResumed) return;
                                            mTelemetry = tel;
                                            if (mTabIndex == 0) renderActiveTab();
                                        }
                                    });
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            mMain.postDelayed(this, 1500L);
        }
    };
    private AudioManager mAudio;
    private final Runnable mDeviceRefreshTask = new Runnable() {
        @Override
        public void run() {
            if (!mResumed) return;
            fetchDaemonStatus();
        }
    };
    private final AudioDeviceCallback mDeviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
            if (!mResumed) return;
            mMain.removeCallbacks(mDeviceRefreshTask);
            mMain.postDelayed(mDeviceRefreshTask, 350L);
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
            if (!mResumed) return;
            if (mMicRunning && removedDevices != null) {
                JSONObject defIn = mConfig.optJSONObject("defaultInput");
                int selType = defIn != null ? defIn.optInt("type", 0) : 0;
                String selAddr = defIn != null ? defIn.optString("address", "") : "";
                if (selType > 0) {
                    for (AudioDeviceInfo d : removedDevices) {
                        if (d != null && d.isSource() && d.getType() == selType
                                && (selAddr.isEmpty() || selAddr.equalsIgnoreCase(d.getAddress() != null ? d.getAddress() : ""))) {
                            stopMicEngine();
                            break;
                        }
                    }
                }
            }
            mMain.removeCallbacks(mDeviceRefreshTask);
            mMain.postDelayed(mDeviceRefreshTask, 350L);
        }
    };

    // Adaptive Monet colors
    private boolean mDark;
    private int cBg, cCard, cCardAlt, cBorder, cAccent, cAccentSoft, cOnAccent, cText, cTextSub, cGood, cWarn, cRed;

    // Daemon & live state
    private boolean mDaemonOk = false;
    private boolean mMultiAudioFocus = false;
    private boolean mAutoBitPerfect = true;
    private String mLowLatencyMode = "auto_game";
    private boolean mGameModeEngaged = false;
    private boolean mStatusBarRateNotif = true;
    private String mDynamicPolicyStatus = "Idle";
    private String mActiveStatus = "Connecting...";
    private JSONObject mConfig = new JSONObject();
    private JSONObject mTelemetry = new JSONObject();
    private JSONArray mMixerApps = new JSONArray();
    private JSONArray mActivePlaybackDevices = new JSONArray();
    private final List<DeviceItem> mOutputs = new ArrayList<DeviceItem>();
    private final List<DeviceItem> mInputs = new ArrayList<DeviceItem>();
    private JSONObject mBtCodecInfo = new JSONObject();
    private final List<AppItem> mAllApps = new ArrayList<AppItem>();

    // UI Tabs
    private int mTabIndex = 0; // 0 = Output, 1 = Input & Mic Test, 2 = Per-App
    private TextView mStatusPill, mSummaryOut, mSummaryIn;
    private TextView[] mTabButtons = new TextView[3];
    private LinearLayout mContentHost;

    // Mic Test Studio Engine state
    private volatile boolean mMicRunning = false;
    private volatile boolean mListenEnabled = false;
    private volatile boolean mRecordingTest = false;
    private volatile int mMicSampleRate = 48000;
    private volatile int mMicChannels = 1;
    private volatile int mMicSource = MediaRecorder.AudioSource.MIC;
    private volatile int mMicGainDb = 0;
    private volatile boolean mMicAec = true;
    private volatile boolean mMicNs = true;
    private volatile boolean mMicAgc = false;
    private volatile short[] mLastTestClip = null;
    private volatile int mLastTestSampleRate = 48000;
    private volatile int mLastTestChannels = 1;
    private volatile float mLastTestMaxPct = 0f;
    private volatile float mLastTestPeakDb = -60f;
    private Thread mMicThread;

    // Live Mic Test UI refs (updated at 30-60fps when on Input tab)
    private MicMeterView mMeterView;
    private WaveformView mWaveView;
    private TextView mMicTelemetryView;
    private TextView mMicResultView;
    private TextView mBtnLiveMonitor;
    private TextView mBtnRecordTest;
    private TextView mBtnReplayTest;

    // Per-App search
    private String mAppSearchQuery = "";
    private boolean mShowConfiguredOnly = false;

    private static final class DeviceItem {
        int id, type;
        String name, typeLabel, address;
        boolean bitPerfectSupported;
        List<Integer> sampleRates = new ArrayList<Integer>();
        DeviceItem(int id, int type, String name, String typeLabel, String address) {
            this.id = id; this.type = type; this.name = name; this.typeLabel = typeLabel; this.address = address;
        }
    }

    private static final class AppItem {
        String pkg, label;
        Drawable icon;
        AppItem(String pkg, String label, Drawable icon) {
            this.pkg = pkg; this.label = label; this.icon = icon;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mAudio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        refreshMonetColors();
        buildRootUi();
        loadInstalledAppsAsync();
        fetchDaemonStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (mAudio != null) {
            try { mAudio.registerAudioDeviceCallback(mDeviceCallback, mMain); } catch (Throwable ignored) {}
        }
        fetchDaemonStatus();
        mMain.removeCallbacks(mLiveTelPoll);
        mMain.postDelayed(mLiveTelPoll, 1500L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mResumed = false;
        if (mAudio != null) {
            try { mAudio.unregisterAudioDeviceCallback(mDeviceCallback); } catch (Throwable ignored) {}
        }
        mMain.removeCallbacks(mDeviceRefreshTask);
        mMain.removeCallbacks(mLiveTelPoll);
        stopMicEngine();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshMonetColors();
        buildRootUi();
        renderActiveTab();
    }

    // =========================================================================
    // ADAPTIVE MONET PALETTE
    // =========================================================================

    private void refreshMonetColors() {
        Resources res = getResources();
        mDark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;

        int a100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
        int a200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
        int a600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
        int a700 = sysColor(res, "system_accent1_700", 0xFF0B57D0);
        int a900 = sysColor(res, "system_accent1_900", 0xFF062E6F);

        int n50  = sysColor(res, "system_neutral1_50",  0xFFF8F9FA);
        int n100 = sysColor(res, "system_neutral1_100", 0xFFF1F3F4);
        int n800 = sysColor(res, "system_neutral1_800", 0xFF28292D);
        int n900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);
        int n1000= sysColor(res, "system_neutral1_1000",0xFF111214);
        int n2_200 = sysColor(res, "system_neutral2_200", 0xFFC4C7C5);
        int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5E6368);
        int n2_700 = sysColor(res, "system_neutral2_700", 0xFF444746);

        if (mDark) {
            cBg = blend(n1000, n900, 0.35f);
            cCard = n900;
            cCardAlt = n800;
            cBorder = withAlpha(a200, 48);
            cAccent = a200;
            cAccentSoft = withAlpha(a700, 120);
            cOnAccent = a900;
            cText = n50;
            cTextSub = n2_200;
            cGood = 0xFF6DD58C;
            cWarn = 0xFFFDD663;
            cRed  = 0xFFF28B82;
        } else {
            cBg = n100;
            cCard = Color.WHITE;
            cCardAlt = n50;
            cBorder = withAlpha(a600, 38);
            cAccent = a600;
            cAccentSoft = a100;
            cOnAccent = Color.WHITE;
            cText = n900;
            cTextSub = n2_600;
            cGood = 0xFF188038;
            cWarn = 0xFFE37400;
            cRed  = 0xFFD93025;
        }

        Window w = getWindow();
        w.setStatusBarColor(cBg);
        w.setNavigationBarColor(cBg);
        int vis = w.getDecorView().getSystemUiVisibility();
        if (mDark) {
            vis &= ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            vis |= (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        w.getDecorView().setSystemUiVisibility(vis);
    }

    // =========================================================================
    // ROOT LAYOUT & NAVIGATION SHELL
    // =========================================================================

    private void buildRootUi() {
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackgroundColor(cBg);
        outer.setFitsSystemWindows(true);

        // Centered tablet-friendly container (max width ~820dp)
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout centerWrap = new LinearLayout(this);
        centerWrap.setOrientation(LinearLayout.VERTICAL);
        centerWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        centerWrap.setPadding(dp(20), dp(14), dp(20), dp(28));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int maxW = Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(820));
        col.setLayoutParams(new LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 1. Top Header Bar
        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setPadding(dp(4), dp(4), dp(4), dp(12));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvTitle = makeText("Audio Device Router", 24, true, cText);
        TextView tvSub = makeText("Windows-style Output, Mic & Per-App Sound Control", 12.5f, false, cTextSub);
        titleBox.addView(tvTitle);
        titleBox.addView(tvSub);

        mStatusPill = makeChip("● Connecting...", cCardAlt, cTextSub);
        mStatusPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { fetchDaemonStatus(); }
        });

        headerRow.addView(titleBox);
        headerRow.addView(mStatusPill);
        col.addView(headerRow);

        // 2. Live Routing Overview Card
        LinearLayout overviewCard = makeCard(cCard);
        LinearLayout overviewRow = new LinearLayout(this);
        overviewRow.setOrientation(LinearLayout.HORIZONTAL);
        overviewRow.setBaselineAligned(false);

        LinearLayout outBox = new LinearLayout(this);
        outBox.setOrientation(LinearLayout.VERTICAL);
        outBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        outBox.setPadding(0, 0, dp(10), 0);
        outBox.addView(makeText("ACTIVE OUTPUT", 10.5f, true, cAccent));
        mSummaryOut = makeText("System Default (Auto)", 13.5f, true, cText);
        mSummaryOut.setPadding(0, dp(3), 0, 0);
        outBox.addView(mSummaryOut);

        View divider = new View(this);
        divider.setBackgroundColor(cBorder);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT);
        divLp.setMargins(dp(4), dp(2), dp(12), dp(2));
        divider.setLayoutParams(divLp);

        LinearLayout inBox = new LinearLayout(this);
        inBox.setOrientation(LinearLayout.VERTICAL);
        inBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        inBox.addView(makeText("ACTIVE MICROPHONE", 10.5f, true, cAccent));
        mSummaryIn = makeText("System Default (Auto)", 13.5f, true, cText);
        mSummaryIn.setPadding(0, dp(3), 0, 0);
        inBox.addView(mSummaryIn);

        overviewRow.addView(outBox);
        overviewRow.addView(divider);
        overviewRow.addView(inBox);
        overviewCard.addView(overviewRow);
        col.addView(overviewCard);

        // 3. Segmented Tab Bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(makeRoundedBg(cCard, dp(26), cBorder, dp(1)));
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tbLp.setMargins(0, dp(12), 0, dp(14));
        tabBar.setLayoutParams(tbLp);

        String[] tabLabels = new String[]{"Mixer & Output", "Input & Mic Test", "Per-App Profiles"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView btn = makeText(tabLabels[i], 13f, true, cTextSub);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(10), dp(11), dp(10), dp(11));
            btn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (mTabIndex == idx) return;
                    if (mTabIndex == 1) stopMicEngine();
                    mTabIndex = idx;
                    updateTabStyles();
                    renderActiveTab();
                }
            });
            mTabButtons[i] = btn;
            tabBar.addView(btn);
        }
        col.addView(tabBar);
        updateTabStyles();

        // 4. Dynamic Tab Content Host
        mContentHost = new LinearLayout(this);
        mContentHost.setOrientation(LinearLayout.VERTICAL);
        col.addView(mContentHost);

        centerWrap.addView(col);
        scroll.addView(centerWrap);
        outer.addView(scroll);
        setContentView(outer);
    }

    private void updateTabStyles() {
        for (int i = 0; i < 3; i++) {
            if (mTabButtons[i] == null) continue;
            if (i == mTabIndex) {
                mTabButtons[i].setBackground(makeRoundedBg(cAccent, dp(22), 0, 0));
                mTabButtons[i].setTextColor(cOnAccent);
            } else {
                mTabButtons[i].setBackground(null);
                mTabButtons[i].setTextColor(cTextSub);
            }
        }
    }

    private void renderActiveTab() {
        if (mContentHost == null) return;
        mContentHost.removeAllViews();
        if (mTabIndex == 0) {
            renderOutputTab();
        } else if (mTabIndex == 1) {
            renderInputAndMicTestTab();
        } else {
            renderPerAppTab();
        }
    }

    // =========================================================================
    // TAB 1: OUTPUT DEVICE SELECTOR + FORMAT / SAMPLE RATE / CODEC SETTINGS
    // =========================================================================

    private void renderOutputTab() {
        final JSONObject defOut = mConfig.optJSONObject("defaultOutput") != null
                ? mConfig.optJSONObject("defaultOutput") : new JSONObject();
        final int selType = defOut.optInt("type", 0);
        final String selAddr = defOut.optString("address", "");

        // Section -1: Live Sample Rate, Bit-Perfect Status & Low-Latency Game Sync Card
        LinearLayout telCard = makeCard(cCard);
        telCard.addView(makeSectionHeader("Live Audio Pipeline, Bit-Perfect & Low-Latency",
                "Real-time sample rate, Bit-Perfect capability status, and zero-quality-loss game latency optimization"));

        boolean isPlaying = mTelemetry.optBoolean("isPlaying", false);
        int srHz = mTelemetry.optInt("sampleRateHz", 48000);
        int trackSrHz = mTelemetry.optInt("trackSampleRateHz", 0);
        int trackBits = mTelemetry.optInt("trackBitDepth", 16);
        String srcLabel = mTelemetry.optString("sourceAppLabel", "");
        int bits = mTelemetry.optInt("bitDepth", 24);
        String srText = (srHz % 1000 == 0) ? (srHz / 1000) + " kHz"
                : String.format(Locale.US, "%.1f kHz", srHz / 1000.0);
        String trackSrText = trackSrHz > 0
                ? ((trackSrHz % 1000 == 0) ? (trackSrHz / 1000) + " kHz" : String.format(Locale.US, "%.1f kHz", trackSrHz / 1000.0))
                : "";
        String codecLabel = mTelemetry.optString("codecName", "PCM");
        String pipeMode = mTelemetry.optString("pipelineMode", "Idle");
        String actDevName = mTelemetry.optString("activeDeviceName", "Built-in Speaker");
        int latMs = mTelemetry.optInt("latencyMs", 0);
        boolean bpAct = mTelemetry.optBoolean("bitPerfectActive", false);
        String bpStatus = mTelemetry.optString("bitPerfectStatus", bpAct ? "ON" : "OFF");
        String bpReason = mTelemetry.optString("bitPerfectReason", "Bit-Perfect: OFF");
        String activeFx = mTelemetry.optString("activeEffect", "");

        // Telemetry readout banner
        LinearLayout telBanner = new LinearLayout(this);
        telBanner.setOrientation(LinearLayout.VERTICAL);
        telBanner.setBackground(makeRoundedBg(cCardAlt, dp(14), bpAct ? cGood : cBorder, dp(1)));
        telBanner.setPadding(dp(14), dp(10), dp(14), dp(10));

        LinearLayout telTop = new LinearLayout(this);
        telTop.setOrientation(LinearLayout.HORIZONTAL);
        telTop.setGravity(Gravity.CENTER_VERTICAL);
        String rateHeadline = isPlaying
                ? (srText + "  •  " + bits + "-bit  •  " + codecLabel)
                : ("Idle  •  " + codecLabel + " on " + actDevName);
        TextView tvRate = makeText(rateHeadline, 14f, true, bpAct ? cGood : (isPlaying ? cAccent : cText));
        tvRate.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        telTop.addView(tvRate);

        String bpBadgeText = "Bit-Perfect: " + bpStatus;
        int bpBadgeBg = bpAct ? cGood : cCard;
        int bpBadgeFg = bpAct ? Color.BLACK : cTextSub;
        telTop.addView(makeChip(bpBadgeText, bpBadgeBg, bpBadgeFg));
        telBanner.addView(telTop);

        if (!activeFx.isEmpty() || isPackageInstalled("co.aospa.dolby")) {
            LinearLayout fxRow = new LinearLayout(this);
            fxRow.setOrientation(LinearLayout.HORIZONTAL);
            fxRow.setGravity(Gravity.CENTER_VERTICAL);
            fxRow.setPadding(0, dp(6), 0, dp(1));
            boolean fxOn = !activeFx.isEmpty();
            TextView fxChip = makeChip(
                    fxOn ? ("✦ " + activeFx + " Active ↗") : "Dolby Atmos (OFF) ↗",
                    fxOn ? cAccentSoft : cCard,
                    fxOn ? cAccent : cTextSub);
            fxChip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        Intent di = new Intent();
                        di.setClassName("co.aospa.dolby", "co.aospa.dolby.DolbyActivity");
                        di.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(di);
                    } catch (Throwable ignored) {}
                }
            });
            fxRow.addView(fxChip);
            TextView fxNote = makeText(
                    fxOn ? "  FX preserved in audio pipeline" : "  Tap to configure Dolby Atmos",
                    11f, false, cTextSub);
            fxRow.addView(fxNote);
            telBanner.addView(fxRow);
        }

        if (isPlaying && trackSrHz > 0) {
            String chainTxt = "♫ " + (srcLabel.isEmpty() ? "Playing Source" : srcLabel)
                    + " (" + trackSrText + " / " + trackBits + "-bit)  →  "
                    + srText + " / " + bits + "-bit" + (trackSrHz == srHz ? "  1:1 ✓" : "");
            TextView tvChain = makeText(chainTxt, 12f, true, trackSrHz == srHz ? cGood : cAccent);
            tvChain.setPadding(0, dp(5), 0, dp(1));
            telBanner.addView(tvChain);
        }

        int selBtMask = mTelemetry.optInt("selectableSampleRatesMask", 0);
        String btRatesStr = formatBtRateMaskSummary(selBtMask);
        String detailStr = "Output: " + actDevName + "  •  " + pipeMode
                + (!btRatesStr.isEmpty() ? ("  •  [" + btRatesStr + "]") : "")
                + (latMs > 0 ? ("  •  ~" + latMs + " ms") : "")
                + (mGameModeEngaged ? "  •  Game LL ✓" : "");
        TextView tvPipe = makeText(detailStr, 12f, false, cText);
        tvPipe.setPadding(0, dp(4), 0, dp(2));
        telBanner.addView(tvPipe);
        telBanner.addView(makeText(bpReason, 11.5f, false, cTextSub));
        telCard.addView(telBanner);

        // Adaptive Auto True Bit-Perfect master switch
        final Switch swAutoBp = new Switch(this);
        swAutoBp.setChecked(mAutoBitPerfect);
        swAutoBp.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                mAutoBitPerfect = checked;
                try {
                    JSONObject req = new JSONObject();
                    req.put("enabled", checked);
                    postDaemon("/set_auto_bit_perfect", req,
                            checked ? "Auto True Bit-Perfect enabled (per-song sample rate)" : "Auto True Bit-Perfect disabled");
                } catch (Throwable ignored) {}
            }
        });
        telCard.addView(makeSwitchRow("Auto True Bit-Perfect (Per-Song Rate)",
                "Detects active tracks instantly across Apple Music, YouTube Music, etc. and adapts USB DAC (384 kHz Bypass), BT A2DP (aptX Lossless/Adaptive/LDAC/LHDCv5), LE Audio (LC3), Wired & Speaker",
                swAutoBp));

        // Status Bar Sample Rate Notification switch
        final Switch swRateNotif = new Switch(this);
        swRateNotif.setChecked(mStatusBarRateNotif);
        swRateNotif.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                mStatusBarRateNotif = checked;
                syncTelemetryService(checked);
                try {
                    JSONObject req = new JSONObject();
                    req.put("enabled", checked);
                    postDaemon("/set_statusbar_notif", req,
                            checked ? "Status bar sample-rate monitor enabled" : "Status bar monitor disabled");
                } catch (Throwable ignored) {}
            }
        });
        telCard.addView(makeSwitchRow("Status Bar Sample Rate Icon",
                "Shows live monochrome kHz notification badge (44.1 / 48 / 96 / 192) while playing",
                swRateNotif));

        boolean sbOn = mTelemetry.optBoolean("sidebarEnabled", true);
        final Switch swSidebar = new Switch(this);
        swSidebar.setChecked(sbOn);
        swSidebar.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                try {
                    JSONObject req = new JSONObject();
                    req.put("enabled", checked);
                    postDaemon("/set_sidebar_enabled", req,
                            checked ? "Side Audio Monitor handle shown" : "Side Audio Monitor handle hidden");
                } catch (Throwable ignored) {}
            }
        });
        telCard.addView(makeSwitchRow("Side Audio Monitor Sidebar",
                "Shows collapsible edge button & full-detail side telemetry panel (Codec, Rate, Bit-Perfect, Game LL)",
                swSidebar));

        // Low-Latency Game & Audio Sync Mode Selector
        final String[] llLabels = new String[]{
                "Auto Game ULL (~45ms · 48kHz/24-bit — Recommended)",
                "Auto Game LL (~60ms · 48kHz/24-bit Balanced)",
                "Always Ultra Low-Latency (ULL)",
                "Always Low-Latency (LL)",
                "Off (Lossless / Stock Buffering)"
        };
        final String[] llVals = new String[]{"auto_game", "auto_game_ll", "always_ull", "always", "off"};
        int llIdx = 0;
        for (int i = 0; i < llVals.length; i++) if (llVals[i].equals(mLowLatencyMode)) llIdx = i;
        final Spinner spLowLat = makeStyledSpinner(llLabels, llIdx);
        spLowLat.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean initDone = false;
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!initDone) { initDone = true; return; }
                String picked = llVals[position];
                if (!picked.equals(mLowLatencyMode)) {
                    mLowLatencyMode = picked;
                    try {
                        JSONObject req = new JSONObject();
                        req.put("mode", picked);
                        postDaemon("/set_low_latency_mode", req, "Low-Latency Sync: " + llLabels[position]);
                    } catch (Throwable ignored) {}
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        telCard.addView(makeLabeledRow("Low-Latency Sync", spLowLat));
        mContentHost.addView(telCard);

        // Section 0: Multi Audio Focus & Live Windows-Style Volume Mixer
        LinearLayout mixerCard = makeCard(cCard);
        addMarginTop(mixerCard, dp(12));
        mixerCard.addView(makeSectionHeader("Multi-Audio & Live Now-Playing Mixer",
                "Play multiple apps simultaneously, control each playing app's volume, and route apps to separate devices"));

        final Switch swMultiFocus = new Switch(this);
        swMultiFocus.setChecked(mMultiAudioFocus);
        swMultiFocus.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                mMultiAudioFocus = isChecked;
                try {
                    JSONObject req = new JSONObject();
                    req.put("enabled", isChecked);
                    postDaemon("/set_multi_audio_focus", req,
                            isChecked ? "Multi Audio Focus enabled (simultaneous apps)" : "Multi Audio Focus disabled");
                } catch (Throwable ignored) {}
            }
        });
        mixerCard.addView(makeSwitchRow("Multi Audio Focus",
                "Synced with Android Settings → Sound • Allows 2+ apps to play together without pausing",
                swMultiFocus));

        // If 2+ devices are actively playing simultaneously, show separate per-device volume controls!
        if (mActivePlaybackDevices != null && mActivePlaybackDevices.length() >= 2) {
            TextView tvDevHdr = makeText("SIMULTANEOUS ACTIVE OUTPUT DEVICES (" + mActivePlaybackDevices.length() + ")", 10.5f, true, cGood);
            tvDevHdr.setPadding(0, dp(10), 0, dp(4));
            mixerCard.addView(tvDevHdr);
            for (int i = 0; i < mActivePlaybackDevices.length(); i++) {
                JSONObject devObj = mActivePlaybackDevices.optJSONObject(i);
                if (devObj != null) mixerCard.addView(buildActiveDeviceVolRow(devObj));
            }
        }

        // Live Per-App Volume & Quick Output Device rows (STRICT: playing apps ONLY!)
        if (mMixerApps != null && mMixerApps.length() > 0) {
            TextView tvActiveHdr = makeText("NOW PLAYING APPS (" + mMixerApps.length() + ")  •  " + mDynamicPolicyStatus, 10.5f, true, cAccent);
            tvActiveHdr.setPadding(0, dp(10), 0, dp(4));
            mixerCard.addView(tvActiveHdr);

            for (int i = 0; i < mMixerApps.length(); i++) {
                JSONObject appObj = mMixerApps.optJSONObject(i);
                if (appObj != null) {
                    mixerCard.addView(buildLiveMixerAppRow(appObj));
                }
            }
        } else {
            TextView tvEmpty = makeText("No apps actively playing audio right now.\nLive per-app volume sliders appear automatically as soon as playback starts.",
                    12f, false, cTextSub);
            tvEmpty.setPadding(0, dp(8), 0, dp(2));
            mixerCard.addView(tvEmpty);
        }
        mContentHost.addView(mixerCard);

        // Section 1: Output Device Picker
        LinearLayout devCard = makeCard(cCard);
        addMarginTop(devCard, dp(12));
        devCard.addView(makeSectionHeader("Choose Global Output Device", "Default playback device for apps set to Follow Global Default"));

        // Auto option
        devCard.addView(makeDeviceRow("System Default (Auto)", "Android automatic audio routing",
                selType == 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        updateDefaultOutput(0, "", "System Default (Auto)", defOut);
                    }
                }));

        for (final DeviceItem d : mOutputs) {
            boolean checked = (d.type == selType) && (selAddr.isEmpty() || selAddr.equalsIgnoreCase(d.address));
            String subtitle = d.typeLabel + (d.address.isEmpty() ? "" : " • " + d.address);
            if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && mBtCodecInfo.has("codecName")) {
                subtitle += " • " + mBtCodecInfo.optString("codecName")
                        + (mBtCodecInfo.optInt("sampleRate", 0) > 0 ? (" " + (mBtCodecInfo.optInt("sampleRate") / 1000f) + " kHz") : "");
            }
            devCard.addView(makeDeviceRow(d.name, subtitle, checked, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    updateDefaultOutput(d.type, d.address, d.name, defOut);
                }
            }));
        }
        mContentHost.addView(devCard);

        // Section 2: Output Audio Format, Sample Rate, Bit Depth & Bluetooth Codec
        LinearLayout fmtCard = makeCard(cCard);
        addMarginTop(fmtCard, dp(12));
        fmtCard.addView(makeSectionHeader("Output Format & Quality",
                "Controls real Bluetooth A2DP Codec / Sample Rate or USB/Speaker AudioFlinger Mixer"));

        final String[] codecLabels = new String[]{
                "Auto (Device Default)",
                "aptX Lossless (44.1 kHz / 24-bit)",
                "aptX Adaptive Ultra Low-Latency (48 kHz / 24-bit)",
                "aptX Adaptive Low-Latency (48 kHz / 24-bit)",
                "aptX Adaptive (96 kHz / 24-bit)",
                "aptX Adaptive (48 kHz / 24-bit)",
                "LDAC",
                "LHDC V5",
                "aptX HD",
                "aptX",
                "AAC",
                "SBC"
        };
        final int[] codecVals = new int[]{-1, 100, 103, 102, 101, 8, 4, 7, 3, 2, 1, 0};

        final String[] srLabels = new String[]{"Auto", "44.1 kHz", "48 kHz", "88.2 kHz", "96 kHz", "192 kHz"};
        final int[] srVals = new int[]{0, 44100, 48000, 88200, 96000, 192000};

        final String[] bitLabels = new String[]{"Auto", "16-bit PCM", "24-bit PCM", "32-bit PCM", "32-bit Float"};
        final int[] bitVals = new int[]{0, 16, 24, 32, 33};

        final Spinner spCodec = makeStyledSpinner(codecLabels, indexOf(codecVals, defOut.optInt("btCodec", -1)));
        final Spinner spSr = makeStyledSpinner(srLabels, indexOf(srVals, defOut.optInt("sampleRate", 0)));
        final Spinner spBit = makeStyledSpinner(bitLabels, indexOf(bitVals, defOut.optInt("bitDepth", 0)));

        fmtCard.addView(makeLabeledRow("Bluetooth A2DP Codec", spCodec));
        fmtCard.addView(makeLabeledRow("Sample Rate", spSr));
        fmtCard.addView(makeLabeledRow("Bit Depth / Format", spBit));

        boolean anyBitPerfect = false;
        for (DeviceItem d : mOutputs) {
            if (d.bitPerfectSupported) { anyBitPerfect = true; break; }
        }
        final Switch swBitPerfect = new Switch(this);
        swBitPerfect.setChecked(defOut.optInt("mixerBehavior", 0) == 1);
        String bpSub = anyBitPerfect
                ? "USB DAC True Bit-Perfect Bypass ready (AUDIO_OUTPUT_FLAG_BIT_PERFECT up to 384 kHz)"
                : "USB Bit-Perfect Bypass activates automatically when a USB-C DAC is connected; BT A2DP uses adaptive 1:1 rate";
        fmtCard.addView(makeSwitchRow("Bit-Perfect Mixer Mode", bpSub, swBitPerfect));

        // Action Buttons Row: Apply + Speaker Stereo L/R Test
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(12), 0, 0);

        TextView btnApply = makePrimaryButton("Apply Format & Routing", cAccent, cOnAccent);
        btnApply.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f));
        btnApply.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    JSONObject req = new JSONObject(defOut.toString());
                    req.put("btCodec", codecVals[spCodec.getSelectedItemPosition()]);
                    req.put("sampleRate", srVals[spSr.getSelectedItemPosition()]);
                    req.put("bitDepth", bitVals[spBit.getSelectedItemPosition()]);
                    req.put("mixerBehavior", swBitPerfect.isChecked() ? 1 : 0);
                    postDaemon("/set_default_output", req, "Output format & routing applied");
                } catch (Throwable ignored) {}
            }
        });

        TextView btnTestSpk = makePrimaryButton("Test Speaker (L → R)", cAccentSoft, cText);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tsLp.setMargins(dp(10), 0, 0, 0);
        btnTestSpk.setLayoutParams(tsLp);
        btnTestSpk.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                playStereoSpeakerTest(selType, selAddr);
            }
        });

        btnRow.addView(btnApply);
        btnRow.addView(btnTestSpk);
        fmtCard.addView(btnRow);
        mContentHost.addView(fmtCard);
    }

    private View buildActiveDeviceVolRow(JSONObject devObj) {
        final String devKey = devObj.optString("deviceKey", "");
        final boolean isPrimary = devObj.optBoolean("isPrimary", false);
        String name = devObj.optString("name", "Audio Device");
        final int[] vol = new int[]{devObj.optInt("volumePct", 100)};

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(makeRoundedBg(cCardAlt, dp(14), isPrimary ? cAccent : cGood, dp(1)));
        box.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        box.setLayoutParams(lp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView tvN = makeText(name + (isPrimary ? "  (Primary • Keyboard)" : "  (Secondary • Touch)"),
                13f, true, isPrimary ? cAccent : cGood);
        tvN.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView tvPct = makeText(vol[0] + "%", 12.5f, true, cText);
        top.addView(tvN);
        top.addView(tvPct);
        box.addView(top);

        ThickPillSlider sb = new ThickPillSlider(this, isPrimary ? cAccent : cGood, cCard, dp(18));
        sb.setMax(100);
        sb.setProgress(vol[0]);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        sbLp.setMargins(0, dp(4), 0, 0);
        sb.setLayoutParams(sbLp);
        sb.setOnValueChangeListener(new ThickPillSlider.OnValueChangeListener() {
            @Override
            public void onValueChanged(final int progress, boolean fromUser) {
                if (!fromUser) return;
                vol[0] = progress;
                tvPct.setText(progress + "%");
                if (isPrimary && mAudio != null) {
                    int max = Math.max(1, mAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    mAudio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(progress * max / 100f), 0);
                } else {
                    mVolExec.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("deviceKey", devKey);
                                req.put("volumePct", progress);
                                req.put("muted", progress == 0);
                                httpJson("POST", "/set_device_volume", req);
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            }
        });
        box.addView(sb);
        return box;
    }

    private void syncTelemetryService(boolean enabled) {
        try {
            Intent svc = new Intent(this, AudioTelemetryService.class);
            if (enabled) {
                if (!mTelemetry.optBoolean("isPlaying", false)) return;
                svc.putExtra("sr", mTelemetry.optInt("sampleRateHz", 48000));
                svc.putExtra("trackSr", mTelemetry.optInt("trackSampleRateHz", 0));
                svc.putExtra("bits", mTelemetry.optInt("bitDepth", 24));
                svc.putExtra("srcLabel", mTelemetry.optString("sourceAppLabel", ""));
                svc.putExtra("dev", mTelemetry.optString("activeDeviceName", "Output"));
                svc.putExtra("codec", mTelemetry.optString("codecName", "PCM"));
                svc.putExtra("pipeline", mTelemetry.optString("pipelineMode", "Mixer"));
                svc.putExtra("bpAct", mTelemetry.optBoolean("bitPerfectActive", false));
                svc.putExtra("bpStatus", mTelemetry.optString("bitPerfectStatus", "OFF"));
                svc.putExtra("activeEffect", mTelemetry.optString("activeEffect", ""));
                svc.putExtra("latMs", mTelemetry.optInt("latencyMs", 0));
                svc.putExtra("gameMode", mTelemetry.optBoolean("gameModeEngaged", false));
                startForegroundService(svc);
            } else {
                svc.setAction("STOP");
                startService(svc);
            }
        } catch (Throwable ignored) {}
    }

    private View buildLiveMixerAppRow(JSONObject appObj) {
        final String pkg = appObj.optString("pkg", "");
        final String label = appObj.optString("label", pkg);
        final boolean playing = appObj.optBoolean("playing", false);
        final int[] curVol = new int[]{appObj.optInt("volumePct", 100)};
        final boolean[] curMuted = new boolean[]{appObj.optBoolean("muted", false)};
        final String curOutName = appObj.optString("outName", "Default");

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(makeRoundedBg(cCardAlt, dp(14), playing ? cAccent : 0, playing ? dp(1) : 0));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.setMargins(0, dp(6), 0, 0);
        box.setLayoutParams(bLp);

        // Top row: App Name + Playing badge + Quick Output Device selector chip
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView tvName = makeText(label + (playing ? "  ● Playing" : ""), 13.5f, true, playing ? cAccent : cText);
        tvName.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(tvName);

        String shortOut = "Default".equals(curOutName) ? "Default Out" : curOutName;
        if (shortOut.length() > 18) shortOut = shortOut.substring(0, 18) + "…";
        TextView outChip = makeChip("Out: " + shortOut + " ▾",
                "Default".equals(curOutName) ? cCard : cAccentSoft, cText);
        outChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showQuickOutputPicker(pkg, label);
            }
        });
        top.addView(outChip);
        box.addView(top);

        // Bottom row: Mute button + Volume SeekBar + %
        LinearLayout bot = new LinearLayout(this);
        bot.setOrientation(LinearLayout.HORIZONTAL);
        bot.setGravity(Gravity.CENTER_VERTICAL);
        bot.setPadding(0, dp(6), 0, 0);

        final TextView btnMute = makeChip(curMuted[0] ? "Muted" : "Mute",
                curMuted[0] ? cRed : cCard, curMuted[0] ? Color.WHITE : cTextSub);
        final TextView tvPct = makeText(curMuted[0] ? "0%" : (curVol[0] + "%"), 12.5f, true, cText);
        tvPct.setMinWidth(dp(40));
        tvPct.setGravity(Gravity.END);

        final ThickPillSlider sb = new ThickPillSlider(this, playing ? cAccent : blend(cAccent, cTextSub, 0.25f), cCard, dp(16));
        sb.setMax(100);
        sb.setProgress(curMuted[0] ? 0 : curVol[0]);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, dp(34), 1f);
        sbLp.setMargins(dp(10), 0, dp(10), 0);
        sb.setLayoutParams(sbLp);

        sb.setOnValueChangeListener(new ThickPillSlider.OnValueChangeListener() {
            @Override
            public void onValueChanged(int progress, boolean fromUser) {
                if (!fromUser) return;
                curVol[0] = progress;
                curMuted[0] = (progress == 0);
                tvPct.setText(progress + "%");
                btnMute.setText(curMuted[0] ? "Muted" : "Mute");
                btnMute.setBackground(makeRoundedBg(curMuted[0] ? cRed : cCard, dp(16), 0, 0));
                btnMute.setTextColor(curMuted[0] ? Color.WHITE : cTextSub);
                sendAppVolumeSilent(pkg, progress, curMuted[0]);
            }
        });

        btnMute.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                curMuted[0] = !curMuted[0];
                if (!curMuted[0] && curVol[0] == 0) curVol[0] = 80;
                sb.setProgress(curMuted[0] ? 0 : curVol[0]);
                tvPct.setText(curMuted[0] ? "0%" : (curVol[0] + "%"));
                btnMute.setText(curMuted[0] ? "Muted" : "Mute");
                btnMute.setBackground(makeRoundedBg(curMuted[0] ? cRed : cCard, dp(16), 0, 0));
                btnMute.setTextColor(curMuted[0] ? Color.WHITE : cTextSub);
                sendAppVolumeSilent(pkg, curVol[0], curMuted[0]);
            }
        });

        bot.addView(btnMute);
        bot.addView(sb);
        bot.addView(tvPct);
        box.addView(bot);
        return box;
    }

    private void showQuickOutputPicker(final String pkg, final String appLabel) {
        final List<DeviceItem> choices = new ArrayList<DeviceItem>();
        choices.add(new DeviceItem(0, 0, "Follow Global Default", "", ""));
        choices.addAll(mOutputs);
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) labels[i] = choices.get(i).name;

        new AlertDialog.Builder(this)
                .setTitle("Output Device for " + appLabel)
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        DeviceItem picked = choices.get(which);
                        try {
                            JSONObject req = new JSONObject();
                            req.put("pkg", pkg);
                            req.put("outType", picked.type);
                            req.put("outAddr", picked.address);
                            req.put("outName", picked.type == 0 ? "Default" : picked.name);
                            postDaemon("/set_app_output", req, appLabel + " → " + picked.name);
                        } catch (Throwable ignored) {}
                    }
                })
                .show();
    }

    private void sendAppVolumeSilent(final String pkg, final int pct, final boolean muted) {
        mVolExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("pkg", pkg);
                    req.put("volumePct", pct);
                    req.put("muted", muted);
                    httpJson("POST", "/set_app_volume", req);
                } catch (Throwable ignored) {}
            }
        });
    }

    private void updateDefaultOutput(int type, String addr, String name, JSONObject existing) {
        try {
            JSONObject req = new JSONObject(existing.toString());
            req.put("type", type);
            req.put("address", addr);
            req.put("name", name);
            postDaemon("/set_default_output", req, "Output set to " + name);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // TAB 2: INPUT (MIC) SELECTOR + FORMAT + COMPLETE WINDOWS MIC TEST STUDIO
    // =========================================================================

    private void renderInputAndMicTestTab() {
        final JSONObject defIn = mConfig.optJSONObject("defaultInput") != null
                ? mConfig.optJSONObject("defaultInput") : new JSONObject();
        final int selType = defIn.optInt("type", 0);
        final String selAddr = defIn.optString("address", "");

        mMicSampleRate = defIn.optInt("sampleRate", 48000);
        mMicChannels = defIn.optInt("channels", 1);
        mMicSource = defIn.optInt("audioSource", MediaRecorder.AudioSource.MIC);
        mMicGainDb = defIn.optInt("gainDb", 0);
        mMicAec = defIn.optBoolean("aec", true);
        mMicNs = defIn.optBoolean("ns", true);
        mMicAgc = defIn.optBoolean("agc", false);

        // Section 1: Input Microphone Selector
        LinearLayout micCard = makeCard(cCard);
        micCard.addView(makeSectionHeader("Choose Input Device (Microphone)",
                "Tip: Pick Built-in Mic to keep Bluetooth Earbuds in aptX Lossless during calls/gaming"));

        micCard.addView(makeDeviceRow("System Default (Auto)", "Android automatic microphone routing",
                selType == 0, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        updateDefaultInput(0, "", "System Default (Auto)", defIn);
                    }
                }));

        for (final DeviceItem d : mInputs) {
            boolean checked = (d.type == selType) && (selAddr.isEmpty() || selAddr.equalsIgnoreCase(d.address));
            String subtitle = d.typeLabel + (d.address.isEmpty() ? "" : " • " + d.address);
            micCard.addView(makeDeviceRow(d.name, subtitle, checked, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    updateDefaultInput(d.type, d.address, d.name, defIn);
                }
            }));
        }
        mContentHost.addView(micCard);

        // Section 2: Complete Windows-Style Mic Test Studio!
        LinearLayout testCard = makeCard(cCard);
        addMarginTop(testCard, dp(12));
        testCard.addView(makeSectionHeader("Microphone Test Studio (Windows-Style)",
                "Live dBFS level meter, waveform oscilloscope, sidetone monitor, and record/playback test"));

        mMeterView = new MicMeterView(this);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        mLp.setMargins(0, dp(6), 0, dp(8));
        mMeterView.setLayoutParams(mLp);
        testCard.addView(mMeterView);

        mWaveView = new WaveformView(this);
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        wLp.setMargins(0, 0, 0, dp(8));
        mWaveView.setLayoutParams(wLp);
        testCard.addView(mWaveView);

        mMicTelemetryView = makeText("Status: Idle • Tap 'Start Live Monitor' or 'Start 4s Test'", 12f, false, cTextSub);
        mMicTelemetryView.setTypeface(Typeface.MONOSPACE);
        testCard.addView(mMicTelemetryView);

        mMicResultView = makeText(
                mLastTestClip != null
                        ? String.format(Locale.US, "Last test: Highest %.0f%% of max volume (Peak %.1f dBFS)", mLastTestMaxPct, mLastTestPeakDb)
                        : "Speak into your microphone during test to check clarity & loudness.",
                12.5f, true, cAccent);
        mMicResultView.setPadding(0, dp(6), 0, dp(10));
        testCard.addView(mMicResultView);

        // Listen to this device (Windows sidetone loopback!)
        final Switch swListen = new Switch(this);
        swListen.setChecked(mListenEnabled);
        swListen.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                mListenEnabled = checked;
            }
        });
        testCard.addView(makeSwitchRow("Listen to this device (Live Sidetone)",
                "Hear microphone audio live through selected output device (use headphones to avoid feedback)", swListen));

        // 3 Studio Action Buttons
        LinearLayout studioBtns = new LinearLayout(this);
        studioBtns.setOrientation(LinearLayout.HORIZONTAL);
        studioBtns.setPadding(0, dp(10), 0, 0);

        mBtnLiveMonitor = makePrimaryButton(mMicRunning ? "Stop Monitor" : "Live Monitor", cAccent, cOnAccent);
        mBtnLiveMonitor.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mBtnLiveMonitor.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (mMicRunning) stopMicEngine();
                else startMicEngine(false, selType, selAddr);
            }
        });

        mBtnRecordTest = makePrimaryButton("Start 4s Test", cAccentSoft, cText);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.setMargins(dp(8), 0, dp(8), 0);
        mBtnRecordTest.setLayoutParams(rLp);
        mBtnRecordTest.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                stopMicEngine();
                startMicEngine(true, selType, selAddr);
            }
        });

        mBtnReplayTest = makePrimaryButton("Replay Clip", cCardAlt, cText);
        mBtnReplayTest.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));
        mBtnReplayTest.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                replayLastMicClip();
            }
        });

        studioBtns.addView(mBtnLiveMonitor);
        studioBtns.addView(mBtnRecordTest);
        studioBtns.addView(mBtnReplayTest);
        testCard.addView(studioBtns);
        mContentHost.addView(testCard);

        // Section 3: Mic Format & Hardware DSP Settings
        LinearLayout propCard = makeCard(cCard);
        addMarginTop(propCard, dp(12));
        propCard.addView(makeSectionHeader("Microphone Format & DSP Properties",
                "Sample rate, channel count, boost gain, and Android AudioEffect processing"));

        final String[] micSrLabels = new String[]{"16 kHz (Wideband Voice)", "44.1 kHz (CD Quality)", "48 kHz (Studio / Default)"};
        final int[] micSrVals = new int[]{16000, 44100, 48000};

        final String[] chLabels = new String[]{"Mono (1 ch)", "Stereo (2 ch)"};
        final int[] chVals = new int[]{1, 2};

        final String[] srcLabels = new String[]{"Default Mic", "Voice Communication (VoIP)", "Unprocessed (Raw)", "Camcorder"};
        final int[] srcVals = new int[]{
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.CAMCORDER
        };

        final Spinner spMicSr = makeStyledSpinner(micSrLabels, indexOf(micSrVals, mMicSampleRate));
        final Spinner spMicCh = makeStyledSpinner(chLabels, indexOf(chVals, mMicChannels));
        final Spinner spMicSrc = makeStyledSpinner(srcLabels, indexOf(srcVals, mMicSource));

        propCard.addView(makeLabeledRow("Mic Sample Rate", spMicSr));
        propCard.addView(makeLabeledRow("Channels", spMicCh));
        propCard.addView(makeLabeledRow("Capture Mode", spMicSrc));

        // Gain Boost slider (0 to +18 dB)
        final TextView tvGain = makeText("Input Gain Boost: +" + mMicGainDb + " dB", 13f, true, cText);
        tvGain.setPadding(0, dp(8), 0, dp(4));
        propCard.addView(tvGain);

        final ThickPillSlider sbGain = new ThickPillSlider(this, cAccent, cCardAlt, dp(18));
        sbGain.setMax(18);
        sbGain.setProgress(mMicGainDb);
        LinearLayout.LayoutParams sgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        sgLp.setMargins(0, dp(2), 0, dp(4));
        sbGain.setLayoutParams(sgLp);
        sbGain.setOnValueChangeListener(new ThickPillSlider.OnValueChangeListener() {
            @Override public void onValueChanged(int p, boolean fromUser) {
                mMicGainDb = p;
                tvGain.setText("Input Gain Boost: +" + p + " dB");
            }
        });
        propCard.addView(sbGain);

        final Switch swAec = new Switch(this); swAec.setChecked(mMicAec);
        final Switch swNs  = new Switch(this); swNs.setChecked(mMicNs);
        final Switch swAgc = new Switch(this); swAgc.setChecked(mMicAgc);
        propCard.addView(makeSwitchRow("Acoustic Echo Canceler (AEC)", "Reduces speaker bleed during calls", swAec));
        propCard.addView(makeSwitchRow("Noise Suppression (NS)", "Filters ambient fan/room noise", swNs));
        propCard.addView(makeSwitchRow("Automatic Gain Control (AGC)", "Normalizes quiet/loud speech", swAgc));

        TextView btnSaveMic = makePrimaryButton("Save & Apply Mic Properties", cAccent, cOnAccent);
        addMarginTop(btnSaveMic, dp(10));
        btnSaveMic.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    mMicSampleRate = micSrVals[spMicSr.getSelectedItemPosition()];
                    mMicChannels = chVals[spMicCh.getSelectedItemPosition()];
                    mMicSource = srcVals[spMicSrc.getSelectedItemPosition()];
                    mMicAec = swAec.isChecked();
                    mMicNs = swNs.isChecked();
                    mMicAgc = swAgc.isChecked();
                    JSONObject req = new JSONObject(defIn.toString());
                    req.put("sampleRate", mMicSampleRate);
                    req.put("channels", mMicChannels);
                    req.put("audioSource", mMicSource);
                    req.put("gainDb", mMicGainDb);
                    req.put("aec", mMicAec);
                    req.put("ns", mMicNs);
                    req.put("agc", mMicAgc);
                    postDaemon("/set_default_input", req, "Mic properties saved (" + (mMicSampleRate / 1000f) + " kHz)");
                } catch (Throwable ignored) {}
            }
        });
        propCard.addView(btnSaveMic);
        mContentHost.addView(propCard);
    }

    private void updateDefaultInput(int type, String addr, String name, JSONObject existing) {
        try {
            JSONObject req = new JSONObject(existing.toString());
            req.put("type", type);
            req.put("address", addr);
            req.put("name", name);
            postDaemon("/set_default_input", req, "Microphone set to " + name);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // TAB 3: PER-APP AUDIO PROFILES (WINDOWS APP VOLUME & DEVICE PREFERENCES)
    // =========================================================================

    private void renderPerAppTab() {
        final JSONObject perApp = mConfig.optJSONObject("perApp") != null
                ? mConfig.optJSONObject("perApp") : new JSONObject();

        LinearLayout topCard = makeCard(cCard);
        topCard.addView(makeSectionHeader("Per-App Audio Profiles",
                "Assign a dedicated Output Device, Microphone, and Codec/Sample Rate per app"));

        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        filterRow.setPadding(0, dp(4), 0, dp(6));

        EditText etSearch = new EditText(this);
        etSearch.setHint("Search apps (e.g. WhatsApp, Spotify, Discord)...");
        etSearch.setText(mAppSearchQuery);
        etSearch.setTextColor(cText);
        etSearch.setHintTextColor(cTextSub);
        etSearch.setTextSize(13.5f);
        etSearch.setSingleLine(true);
        etSearch.setBackground(makeRoundedBg(cCardAlt, dp(14), cBorder, dp(1)));
        etSearch.setPadding(dp(14), dp(10), dp(14), dp(10));
        etSearch.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                mAppSearchQuery = s.toString().trim().toLowerCase(Locale.US);
                populatePerAppList(listContainer, perApp);
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        TextView btnFilter = makeChip(mShowConfiguredOnly ? "Custom Only ✓" : "All Apps",
                mShowConfiguredOnly ? cAccent : cCardAlt,
                mShowConfiguredOnly ? cOnAccent : cText);
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.setMargins(dp(8), 0, 0, 0);
        btnFilter.setLayoutParams(fLp);
        btnFilter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mShowConfiguredOnly = !mShowConfiguredOnly;
                renderActiveTab();
            }
        });

        TextView btnReset = makeChip("Reset All", cCardAlt, cRed);
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rsLp.setMargins(dp(6), 0, 0, 0);
        btnReset.setLayoutParams(rsLp);
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                postDaemon("/reset_all", new JSONObject(), "Reset all audio profiles to Default");
            }
        });

        filterRow.addView(etSearch);
        filterRow.addView(btnFilter);
        filterRow.addView(btnReset);
        topCard.addView(filterRow);
        topCard.addView(listContainer);

        populatePerAppList(listContainer, perApp);
        mContentHost.addView(topCard);
    }

    private void populatePerAppList(LinearLayout container, final JSONObject perApp) {
        container.removeAllViews();
        List<AppItem> sorted = new ArrayList<AppItem>(mAllApps);
        Collections.sort(sorted, new Comparator<AppItem>() {
            @Override public int compare(AppItem a, AppItem b) {
                boolean ha = perApp.has(a.pkg);
                boolean hb = perApp.has(b.pkg);
                if (ha != hb) return ha ? -1 : 1;
                return a.label.compareToIgnoreCase(b.label);
            }
        });

        int shown = 0;
        for (final AppItem app : sorted) {
            JSONObject vols = mConfig.optJSONObject("appVolumes");
            boolean hasCustomVol = vols != null && vols.has(app.pkg);
            boolean hasCustom = perApp.has(app.pkg) || hasCustomVol;
            if (mShowConfiguredOnly && !hasCustom) continue;
            if (!mAppSearchQuery.isEmpty()
                    && !app.label.toLowerCase(Locale.US).contains(mAppSearchQuery)
                    && !app.pkg.toLowerCase(Locale.US).contains(mAppSearchQuery)) {
                continue;
            }
            if (shown >= 60 && mAppSearchQuery.isEmpty() && !hasCustom) break;
            shown++;

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(makeRoundedBg(hasCustom ? cAccentSoft : cCardAlt, dp(14),
                    hasCustom ? cAccent : 0, hasCustom ? dp(1) : 0));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.setMargins(0, dp(6), 0, 0);
            row.setLayoutParams(rLp);

            ImageView iv = new ImageView(this);
            iv.setImageDrawable(app.icon);
            iv.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
            row.addView(iv);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setPadding(dp(12), 0, dp(8), 0);
            info.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            info.addView(makeText(app.label, 14f, true, cText));

            String desc;
            if (hasCustom) {
                JSONObject p = perApp.optJSONObject(app.pkg);
                JSONObject vObj = vols != null ? vols.optJSONObject(app.pkg) : null;
                String outN = (p != null && p.optInt("outType", 0) > 0) ? p.optString("outName", "Custom Out") : "Default Out";
                String inN  = (p != null && p.optInt("inType", 0) > 0) ? p.optString("inName", "Custom Mic") : "Default Mic";
                String volS = (vObj != null)
                        ? (vObj.optBoolean("muted", false) ? "Muted" : (vObj.optInt("volumePct", 100) + "%"))
                        : "100%";
                desc = "Vol: " + volS + "  •  Out: " + outN + "  •  Mic: " + inN;
                int sr = p != null ? p.optInt("sampleRate", 0) : 0;
                if (sr > 0) desc += "  •  " + (sr / 1000f) + " kHz";
            } else {
                desc = app.pkg + "  •  Follows Default Profile";
            }
            info.addView(makeText(desc, 11.5f, false, hasCustom ? cText : cTextSub));
            row.addView(info);

            TextView badge = makeChip(hasCustom ? "Custom" : "Edit", hasCustom ? cAccent : cCard, hasCustom ? cOnAccent : cTextSub);
            row.addView(badge);

            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showPerAppDialog(app, perApp.optJSONObject(app.pkg));
                }
            });
            container.addView(row);
        }

        if (shown == 0) {
            TextView empty = makeText("No matching apps found.", 13f, false, cTextSub);
            empty.setPadding(dp(8), dp(16), dp(8), dp(8));
            container.addView(empty);
        }
    }

    private void showPerAppDialog(final AppItem app, final JSONObject existing) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(14), dp(20), dp(6));

        // Output choices
        final List<DeviceItem> outChoices = new ArrayList<DeviceItem>();
        outChoices.add(new DeviceItem(0, 0, "Follow Global Default", "", ""));
        outChoices.addAll(mOutputs);
        String[] outNames = new String[outChoices.size()];
        int outSel = 0;
        int curOutType = existing != null ? existing.optInt("outType", 0) : 0;
        String curOutAddr = existing != null ? existing.optString("outAddr", "") : "";
        for (int i = 0; i < outChoices.size(); i++) {
            outNames[i] = outChoices.get(i).name;
            if (outChoices.get(i).type == curOutType && (curOutAddr.isEmpty() || curOutAddr.equalsIgnoreCase(outChoices.get(i).address))) {
                outSel = i;
            }
        }

        // Input choices
        final List<DeviceItem> inChoices = new ArrayList<DeviceItem>();
        inChoices.add(new DeviceItem(0, 0, "Follow Global Default", "", ""));
        inChoices.addAll(mInputs);
        String[] inNames = new String[inChoices.size()];
        int inSel = 0;
        int curInType = existing != null ? existing.optInt("inType", 0) : 0;
        String curInAddr = existing != null ? existing.optString("inAddr", "") : "";
        for (int i = 0; i < inChoices.size(); i++) {
            inNames[i] = inChoices.get(i).name;
            if (inChoices.get(i).type == curInType && (curInAddr.isEmpty() || curInAddr.equalsIgnoreCase(inChoices.get(i).address))) {
                inSel = i;
            }
        }

        // Codec / Sample Rate override
        final String[] fmtLabels = new String[]{
                "Follow Default", "aptX Lossless (44.1 kHz)", "aptX Adaptive (96 kHz)",
                "LDAC", "44.1 kHz", "48 kHz", "96 kHz"
        };
        final int[] fmtCodec = new int[]{-1, 100, 101, 4, -1, -1, -1};
        final int[] fmtSr    = new int[]{0, 44100, 96000, 0, 44100, 48000, 96000};
        int fmtSel = 0;
        if (existing != null) {
            int ec = existing.optInt("btCodec", -1);
            int es = existing.optInt("sampleRate", 0);
            for (int i = 1; i < fmtLabels.length; i++) {
                if ((fmtCodec[i] >= 0 && fmtCodec[i] == ec) || (fmtCodec[i] < 0 && ec < 0 && fmtSr[i] == es)) {
                    fmtSel = i;
                    break;
                }
            }
        }

        final Spinner spOut = makeStyledSpinner(outNames, outSel);
        final Spinner spIn  = makeStyledSpinner(inNames, inSel);
        final Spinner spFmt = makeStyledSpinner(fmtLabels, fmtSel);

        JSONObject vols = mConfig.optJSONObject("appVolumes");
        JSONObject vObj = vols != null ? vols.optJSONObject(app.pkg) : null;
        final int[] appVol = new int[]{vObj != null ? vObj.optInt("volumePct", 100) : 100};
        final boolean[] appMuted = new boolean[]{vObj != null && vObj.optBoolean("muted", false)};

        final TextView tvVolLbl = makeText("App Volume: " + (appMuted[0] ? "Muted" : (appVol[0] + "%")), 12f, true, cTextSub);
        tvVolLbl.setPadding(0, dp(8), 0, dp(2));
        final SeekBar sbVol = new SeekBar(this);
        sbVol.setMax(100);
        sbVol.setProgress(appMuted[0] ? 0 : appVol[0]);
        final CheckBox cbMute = new CheckBox(this);
        cbMute.setText("Mute this app");
        cbMute.setTextColor(cText);
        cbMute.setChecked(appMuted[0]);
        sbVol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                appVol[0] = p;
                appMuted[0] = (p == 0);
                cbMute.setChecked(appMuted[0]);
                tvVolLbl.setText("App Volume: " + (appMuted[0] ? "Muted" : (p + "%")));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        cbMute.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                appMuted[0] = checked;
                if (!checked && appVol[0] == 0) appVol[0] = 80;
                sbVol.setProgress(checked ? 0 : appVol[0]);
                tvVolLbl.setText("App Volume: " + (checked ? "Muted" : (appVol[0] + "%")));
            }
        });

        body.addView(makeText("Output Device (Simultaneous Per-App Routing)", 12f, true, cTextSub));
        body.addView(spOut);
        body.addView(makeText("Microphone Input Device", 12f, true, cTextSub));
        body.addView(spIn);
        body.addView(makeText("Codec / Sample Rate Override", 12f, true, cTextSub));
        body.addView(spFmt);
        body.addView(tvVolLbl);
        body.addView(sbVol);
        body.addView(cbMute);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(app.label + " — Audio Profile")
                .setView(body)
                .setPositiveButton("Save Profile", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        try {
                            DeviceItem od = outChoices.get(spOut.getSelectedItemPosition());
                            DeviceItem id = inChoices.get(spIn.getSelectedItemPosition());
                            int fi = spFmt.getSelectedItemPosition();
                            JSONObject req = new JSONObject();
                            req.put("pkg", app.pkg);
                            req.put("volumePct", appVol[0]);
                            req.put("muted", appMuted[0]);
                            if (od.type == 0 && id.type == 0 && fi == 0 && appVol[0] == 100 && !appMuted[0]) {
                                req.put("remove", true);
                            } else {
                                req.put("outType", od.type);
                                req.put("outAddr", od.address);
                                req.put("outName", od.name);
                                req.put("inType", id.type);
                                req.put("inAddr", id.address);
                                req.put("inName", id.name);
                                req.put("btCodec", fmtCodec[fi]);
                                req.put("sampleRate", fmtSr[fi]);
                            }
                            postDaemon("/set_app_profile", req, "Saved audio profile for " + app.label);
                        } catch (Throwable ignored) {}
                    }
                })
                .setNegativeButton("Cancel", null);

        if (existing != null) {
            b.setNeutralButton("Reset to Default", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    try {
                        JSONObject req = new JSONObject();
                        req.put("pkg", app.pkg);
                        req.put("remove", true);
                        postDaemon("/set_app_profile", req, "Cleared custom profile for " + app.label);
                    } catch (Throwable ignored) {}
                }
            });
        }
        b.show();
    }

    // =========================================================================
    // WINDOWS-STYLE MIC TEST ENGINE (LIVE METER, WAVEFORM, SIDETONE, REC+PLAY)
    // =========================================================================

    private void startMicEngine(final boolean record4SecTest, final int prefMicType, final String prefMicAddr) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            Toast.makeText(this, "Grant Microphone permission to run Mic Test", Toast.LENGTH_SHORT).show();
            return;
        }
        stopMicEngine();
        mMicRunning = true;
        mRecordingTest = record4SecTest;
        if (mBtnLiveMonitor != null) mBtnLiveMonitor.setText(record4SecTest ? "Stop Test" : "Stop Monitor");
        if (mMicResultView != null && record4SecTest) {
            mMicResultView.setText("Recording 4-second mic test... Speak normally!");
        }

        mMicThread = new Thread(new Runnable() {
            @Override
            public void run() {
                AudioRecord rec = null;
                AudioTrack sidetone = null;
                AcousticEchoCanceler aec = null;
                NoiseSuppressor ns = null;
                AutomaticGainControl agc = null;
                try {
                    int sr = mMicSampleRate;
                    int chMask = (mMicChannels == 2) ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                    int minBuf = AudioRecord.getMinBufferSize(sr, chMask, AudioFormat.ENCODING_PCM_16BIT);
                    if (minBuf <= 0) {
                        sr = 48000;
                        chMask = AudioFormat.CHANNEL_IN_MONO;
                        minBuf = Math.max(3840, AudioRecord.getMinBufferSize(sr, chMask, AudioFormat.ENCODING_PCM_16BIT));
                    }
                    int bufSize = Math.max(minBuf * 2, 4096);

                    rec = new AudioRecord.Builder()
                            .setAudioSource(mMicSource)
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(sr)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(chMask)
                                    .build())
                            .setBufferSizeInBytes(bufSize)
                            .build();

                    // Route explicitly to selected input mic device!
                    if (prefMicType > 0) {
                        AudioDeviceInfo prefDev = findLocalDevice(AudioManager.GET_DEVICES_INPUTS, prefMicType, prefMicAddr);
                        if (prefDev != null) rec.setPreferredDevice(prefDev);
                    }

                    // Attach real Android AudioEffects (AEC, NS, AGC)
                    int sessionId = rec.getAudioSessionId();
                    try {
                        if (AcousticEchoCanceler.isAvailable()) {
                            aec = AcousticEchoCanceler.create(sessionId);
                            if (aec != null) aec.setEnabled(mMicAec);
                        }
                        if (NoiseSuppressor.isAvailable()) {
                            ns = NoiseSuppressor.create(sessionId);
                            if (ns != null) ns.setEnabled(mMicNs);
                        }
                        if (AutomaticGainControl.isAvailable()) {
                            agc = AutomaticGainControl.create(sessionId);
                            if (agc != null) agc.setEnabled(mMicAgc);
                        }
                    } catch (Throwable ignored) {}

                    rec.startRecording();

                    final int actualSr = rec.getSampleRate();
                    final int actualCh = rec.getChannelCount();
                    final int outChMask = (actualCh == 2) ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
                    int outMin = Math.max(2048, AudioTrack.getMinBufferSize(actualSr, outChMask, AudioFormat.ENCODING_PCM_16BIT));
                    sidetone = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(actualSr)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(outChMask)
                                    .build())
                            .setBufferSizeInBytes(outMin * 2)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build();

                    // Route sidetone to selected output device if configured
                    JSONObject defOut = mConfig.optJSONObject("defaultOutput");
                    if (defOut != null && defOut.optInt("type", 0) > 0) {
                        AudioDeviceInfo outDev = findLocalDevice(AudioManager.GET_DEVICES_OUTPUTS,
                                defOut.optInt("type", 0), defOut.optString("address", ""));
                        if (outDev != null) sidetone.setPreferredDevice(outDev);
                    }

                    short[] chunk = new short[1024];
                    ByteArrayOutputStream recBytes = record4SecTest ? new ByteArrayOutputStream() : null;
                    long startMs = System.currentTimeMillis();
                    float sessionPeakDb = -60f;
                    float noiseFloorDb = -60f;
                    boolean firstFloor = true;
                    boolean sidetonePlaying = false;

                    while (mMicRunning) {
                        int n = rec.read(chunk, 0, chunk.length);
                        if (n <= 0) continue;

                        float gainMul = (float) Math.pow(10.0, mMicGainDb / 20.0);
                        double sumSq = 0;
                        int peakAbs = 0;
                        for (int i = 0; i < n; i++) {
                            int v = Math.round(chunk[i] * gainMul);
                            if (v > 32767) v = 32767;
                            if (v < -32768) v = -32768;
                            chunk[i] = (short) v;
                            int a = Math.abs(v);
                            if (a > peakAbs) peakAbs = a;
                            sumSq += (double) v * (double) v;
                        }

                        double rms = Math.sqrt(sumSq / n);
                        final float rmsDb = rms > 1.0 ? (float) (20.0 * Math.log10(rms / 32767.0)) : -60f;
                        final float peakDb = peakAbs > 1 ? (float) (20.0 * Math.log10(peakAbs / 32767.0)) : -60f;
                        if (peakDb > sessionPeakDb) sessionPeakDb = peakDb;
                        if (firstFloor) { noiseFloorDb = rmsDb; firstFloor = false; }
                        else if (rmsDb < noiseFloorDb) noiseFloorDb = noiseFloorDb * 0.92f + rmsDb * 0.08f;

                        // Live Sidetone ("Listen to this device")
                        if (mListenEnabled && !record4SecTest) {
                            if (!sidetonePlaying) { sidetone.play(); sidetonePlaying = true; }
                            sidetone.write(chunk, 0, n);
                        } else if (sidetonePlaying) {
                            sidetone.pause();
                            sidetone.flush();
                            sidetonePlaying = false;
                        }

                        // Record 4s clip
                        if (record4SecTest && recBytes != null) {
                            for (int i = 0; i < n; i++) {
                                recBytes.write(chunk[i] & 0xFF);
                                recBytes.write((chunk[i] >> 8) & 0xFF);
                            }
                        }

                        // Push visual frame to UI
                        AudioDeviceInfo routed = rec.getRoutedDevice();
                        final String routedName = routed != null
                                ? (routed.getProductName() + " (type " + routed.getType() + ")") : "Unknown";
                        final float fFloor = noiseFloorDb;
                        final float fSessPeak = sessionPeakDb;
                        final short[] waveCopy = new short[128];
                        int step = Math.max(1, n / waveCopy.length);
                        for (int i = 0; i < waveCopy.length; i++) {
                            waveCopy[i] = chunk[Math.min(n - 1, i * step)];
                        }
                        final long elapsed = System.currentTimeMillis() - startMs;

                        mMain.post(new Runnable() {
                            @Override public void run() {
                                if (mMeterView != null) mMeterView.update(rmsDb, peakDb);
                                if (mWaveView != null) mWaveView.update(waveCopy);
                                if (mMicTelemetryView != null) {
                                    String extra = record4SecTest
                                            ? String.format(Locale.US, " | REC %.1fs/4.0s", Math.min(4.0f, elapsed / 1000f))
                                            : "";
                                    mMicTelemetryView.setText(String.format(Locale.US,
                                            "Routed: %s\nFormat: %d Hz • %s • 16-bit%s\nRMS: %.1f dBFS  |  Peak: %.1f dBFS  |  Floor: %.1f dBFS",
                                            routedName, actualSr, actualCh == 2 ? "Stereo" : "Mono", extra,
                                            rmsDb, fSessPeak, fFloor));
                                }
                            }
                        });

                        if (record4SecTest && elapsed >= 4000) {
                            break;
                        }
                    }

                    if (record4SecTest && recBytes != null && recBytes.size() > 0) {
                        byte[] raw = recBytes.toByteArray();
                        short[] clip = new short[raw.length / 2];
                        for (int i = 0; i < clip.length; i++) {
                            clip[i] = (short) ((raw[i * 2] & 0xFF) | (raw[i * 2 + 1] << 8));
                        }
                        mLastTestClip = clip;
                        mLastTestSampleRate = actualSr;
                        mLastTestChannels = actualCh;
                        mLastTestPeakDb = sessionPeakDb;
                        mLastTestMaxPct = Math.max(0f, Math.min(100f, ((sessionPeakDb + 60f) / 60f) * 100f));
                        mMain.post(new Runnable() {
                            @Override public void run() {
                                if (mMicResultView != null) {
                                    mMicResultView.setText(String.format(Locale.US,
                                            "Test complete: Highest %.0f%% of max volume (Peak %.1f dBFS) — Playing back...",
                                            mLastTestMaxPct, mLastTestPeakDb));
                                }
                            }
                        });
                    }
                } catch (final Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Mic error: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                } finally {
                    try { if (aec != null) aec.release(); } catch (Throwable ignored) {}
                    try { if (ns != null) ns.release(); } catch (Throwable ignored) {}
                    try { if (agc != null) agc.release(); } catch (Throwable ignored) {}
                    try { if (rec != null) { rec.stop(); rec.release(); } } catch (Throwable ignored) {}
                    try { if (sidetone != null) { sidetone.stop(); sidetone.release(); } } catch (Throwable ignored) {}
                    boolean shouldReplay = record4SecTest && mLastTestClip != null && mMicRunning;
                    mMicRunning = false;
                    mRecordingTest = false;
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            if (mBtnLiveMonitor != null) mBtnLiveMonitor.setText("Live Monitor");
                        }
                    });
                    if (shouldReplay) {
                        replayLastMicClip();
                    }
                }
            }
        }, "MuyuMicTest");
        mMicThread.start();
    }

    private void stopMicEngine() {
        mMicRunning = false;
        mRecordingTest = false;
        if (mBtnLiveMonitor != null) mBtnLiveMonitor.setText("Live Monitor");
    }

    private void replayLastMicClip() {
        final short[] clip = mLastTestClip;
        if (clip == null || clip.length == 0) {
            Toast.makeText(this, "No recorded test clip yet — tap 'Start 4s Test' first", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                AudioTrack track = null;
                try {
                    int chMask = (mLastTestChannels == 2) ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
                    int buf = Math.max(4096, AudioTrack.getMinBufferSize(mLastTestSampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT));
                    track = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(mLastTestSampleRate)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(chMask)
                                    .build())
                            .setBufferSizeInBytes(buf)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build();
                    JSONObject defOut = mConfig.optJSONObject("defaultOutput");
                    if (defOut != null && defOut.optInt("type", 0) > 0) {
                        AudioDeviceInfo outDev = findLocalDevice(AudioManager.GET_DEVICES_OUTPUTS,
                                defOut.optInt("type", 0), defOut.optString("address", ""));
                        if (outDev != null) track.setPreferredDevice(outDev);
                    }
                    track.play();
                    track.write(clip, 0, clip.length);
                    track.stop();
                } catch (Throwable ignored) {
                } finally {
                    try { if (track != null) track.release(); } catch (Throwable ignored) {}
                }
            }
        }, "MuyuMicReplay").start();
    }

    private void playStereoSpeakerTest(final int outType, final String outAddr) {
        Toast.makeText(this, "Playing Left → Right stereo test chime...", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                AudioTrack track = null;
                try {
                    int sr = 48000;
                    int framesPerCh = sr / 2; // 0.5s left, 0.5s right
                    short[] pcm = new short[framesPerCh * 2 * 2]; // stereo interleaved
                    for (int i = 0; i < framesPerCh; i++) {
                        double env = Math.sin(Math.PI * i / framesPerCh);
                        short sL = (short) (Math.sin(2.0 * Math.PI * 523.25 * i / sr) * 14000 * env);
                        pcm[i * 2] = sL;
                        pcm[i * 2 + 1] = 0;
                    }
                    int off = framesPerCh * 2;
                    for (int i = 0; i < framesPerCh; i++) {
                        double env = Math.sin(Math.PI * i / framesPerCh);
                        short sR = (short) (Math.sin(2.0 * Math.PI * 659.25 * i / sr) * 14000 * env);
                        pcm[off + i * 2] = 0;
                        pcm[off + i * 2 + 1] = sR;
                    }
                    track = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(sr)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                    .build())
                            .setBufferSizeInBytes(pcm.length * 2)
                            .setTransferMode(AudioTrack.MODE_STATIC)
                            .build();
                    if (outType > 0) {
                        AudioDeviceInfo dev = findLocalDevice(AudioManager.GET_DEVICES_OUTPUTS, outType, outAddr);
                        if (dev != null) track.setPreferredDevice(dev);
                    }
                    track.write(pcm, 0, pcm.length);
                    track.play();
                    Thread.sleep(1150);
                    track.stop();
                } catch (Throwable ignored) {
                } finally {
                    try { if (track != null) track.release(); } catch (Throwable ignored) {}
                }
            }
        }, "MuyuSpeakerTest").start();
    }

    // =========================================================================
    // DAEMON HTTP IPC CLIENT
    // =========================================================================

    private void fetchDaemonStatus() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject res = httpJson("GET", "/status", null);
                    if (res != null && res.optBoolean("ok", false)) {
                        mDaemonOk = true;
                        mActiveStatus = res.optString("activeStatus", "Default Profile");
                        mMultiAudioFocus = res.optBoolean("multiAudioFocus", false);
                        mAutoBitPerfect = res.optBoolean("autoBitPerfect", true);
                        mLowLatencyMode = res.optString("lowLatencyMode", "auto_game");
                        mGameModeEngaged = res.optBoolean("gameModeEngaged", false);
                        mStatusBarRateNotif = res.optBoolean("statusBarRateNotif", true);
                        mDynamicPolicyStatus = res.optString("dynamicPolicyStatus", "Idle");
                        mConfig = res.optJSONObject("config") != null ? res.optJSONObject("config") : new JSONObject();
                        mTelemetry = res.optJSONObject("telemetry") != null ? res.optJSONObject("telemetry") : new JSONObject();
                        mMixerApps = res.optJSONArray("apps") != null ? res.optJSONArray("apps") : new JSONArray();
                        mActivePlaybackDevices = res.optJSONArray("activePlaybackDevices") != null
                                ? res.optJSONArray("activePlaybackDevices") : new JSONArray();
                        mBtCodecInfo = res.optJSONObject("btCodecInfo") != null ? res.optJSONObject("btCodecInfo") : new JSONObject();
                        parseDevices(res.optJSONArray("outputs"), mOutputs);
                        parseDevices(res.optJSONArray("inputs"), mInputs);
                        if (mStatusBarRateNotif && mTelemetry.optBoolean("isPlaying", false)) {
                            mMain.post(new Runnable() {
                                @Override public void run() { syncTelemetryService(true); }
                            });
                        } else if (!mStatusBarRateNotif) {
                            mMain.post(new Runnable() {
                                @Override public void run() { syncTelemetryService(false); }
                            });
                        }
                    } else {
                        mDaemonOk = false;
                        populateLocalDevicesFallback();
                    }
                } catch (Throwable t) {
                    mDaemonOk = false;
                    populateLocalDevicesFallback();
                }
                mMain.post(new Runnable() {
                    @Override public void run() {
                        updateHeaderSummaries();
                        renderActiveTab();
                    }
                });
            }
        }).start();
    }

    private void postDaemon(final String path, final JSONObject payload, final String okToast) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject res = httpJson("POST", path, payload);
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            if (res != null && res.optBoolean("ok", false)) {
                                Toast.makeText(MainActivity.this, okToast, Toast.LENGTH_SHORT).show();
                            } else {
                                Toast.makeText(MainActivity.this, "Daemon not reachable (reboot after install)", Toast.LENGTH_SHORT).show();
                            }
                            fetchDaemonStatus();
                        }
                    });
                } catch (Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Error: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }

    private JSONObject httpJson(String method, String path, JSONObject body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(DAEMON_URL + path).openConnection();
        conn.setConnectTimeout(1500);
        conn.setReadTimeout(2500);
        conn.setRequestMethod(method);
        if (body != null) {
            conn.setDoOutput(true);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        conn.disconnect();
        return new JSONObject(sb.toString());
    }

    private void parseDevices(JSONArray arr, List<DeviceItem> dest) {
        dest.clear();
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            DeviceItem d = new DeviceItem(
                    o.optInt("id", 0),
                    o.optInt("type", 0),
                    o.optString("name", "Audio Device"),
                    o.optString("typeLabel", ""),
                    o.optString("address", ""));
            d.bitPerfectSupported = o.optBoolean("bitPerfectSupported", false);
            JSONArray srs = o.optJSONArray("sampleRates");
            if (srs != null) for (int k = 0; k < srs.length(); k++) d.sampleRates.add(srs.optInt(k));
            dest.add(d);
        }
    }

    private void populateLocalDevicesFallback() {
        mOutputs.clear();
        mInputs.clear();
        if (mAudio == null) return;
        for (AudioDeviceInfo d : mAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY || d.getType() == 25) continue;
            mOutputs.add(new DeviceItem(d.getId(), d.getType(), String.valueOf(d.getProductName()), "Type " + d.getType(), d.getAddress()));
        }
        for (AudioDeviceInfo d : mAudio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY || d.getType() == 25) continue;
            mInputs.add(new DeviceItem(d.getId(), d.getType(), String.valueOf(d.getProductName()), "Type " + d.getType(), d.getAddress()));
        }
    }

    private void updateHeaderSummaries() {
        if (mStatusPill != null) {
            mStatusPill.setText(mDaemonOk ? ("● " + mActiveStatus) : "● Daemon Offline");
            mStatusPill.setBackground(makeRoundedBg(mDaemonOk ? cAccentSoft : cCardAlt, dp(16), 0, 0));
            mStatusPill.setTextColor(mDaemonOk ? cText : cRed);
        }
        JSONObject defOut = mConfig.optJSONObject("defaultOutput");
        JSONObject defIn = mConfig.optJSONObject("defaultInput");
        if (mSummaryOut != null) {
            String outStr = defOut != null ? defOut.optString("name", "System Default (Auto)") : "System Default (Auto)";
            if (mBtCodecInfo.has("codecName") && (defOut == null || defOut.optInt("type", 0) == 0 || defOut.optInt("type", 0) == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)) {
                outStr += " • " + mBtCodecInfo.optString("codecName");
            }
            mSummaryOut.setText(outStr);
        }
        if (mSummaryIn != null) {
            String inStr = defIn != null ? defIn.optString("name", "System Default (Auto)") : "System Default (Auto)";
            int sr = defIn != null ? defIn.optInt("sampleRate", 48000) : 48000;
            inStr += " • " + (sr / 1000f) + " kHz";
            mSummaryIn.setText(inStr);
        }
    }

    private void loadInstalledAppsAsync() {
        new Thread(new Runnable() {
            @Override public void run() {
                PackageManager pm = getPackageManager();
                Intent intent = new Intent(Intent.ACTION_MAIN, null);
                intent.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> ris = pm.queryIntentActivities(intent, 0);
                List<AppItem> items = new ArrayList<AppItem>();
                for (ResolveInfo ri : ris) {
                    if (ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (getPackageName().equals(pkg)) continue;
                    boolean dup = false;
                    for (AppItem x : items) if (x.pkg.equals(pkg)) { dup = true; break; }
                    if (dup) continue;
                    String label = String.valueOf(ri.loadLabel(pm));
                    Drawable icon = ri.loadIcon(pm);
                    items.add(new AppItem(pkg, label, icon));
                }
                mAllApps.clear();
                mAllApps.addAll(items);
                mMain.post(new Runnable() {
                    @Override public void run() {
                        if (mTabIndex == 2) renderActiveTab();
                    }
                });
            }
        }).start();
    }

    private AudioDeviceInfo findLocalDevice(int flags, int type, String addr) {
        if (mAudio == null) return null;
        boolean hasAddr = addr != null && !addr.isEmpty();
        AudioDeviceInfo fb = null;
        for (AudioDeviceInfo d : mAudio.getDevices(flags)) {
            if (d.getType() == type) {
                String dAddr = d.getAddress() != null ? d.getAddress() : "";
                if (hasAddr && addr.equalsIgnoreCase(dAddr)) return d;
                if (!hasAddr && fb == null) fb = d;
                else if (flags != AudioManager.GET_DEVICES_INPUTS && fb == null) fb = d;
            }
        }
        return fb;
    }

    // =========================================================================
    // CUSTOM 60FPS CANVAS WIDGETS: WINDOWS-STYLE dBFS VU METER & WAVEFORM
    // =========================================================================

    private final class MicMeterView extends View {
        private float mRmsNorm = 0f;
        private float mPeakHoldNorm = 0f;
        private long mPeakHoldTs = 0L;
        private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pTick = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        MicMeterView(Context ctx) {
            super(ctx);
            pTxt.setTextSize(sp(9.5f));
            pTxt.setTypeface(Typeface.MONOSPACE);
        }

        void update(float rmsDb, float peakDb) {
            float rn = Math.max(0f, Math.min(1f, (rmsDb + 60f) / 60f));
            float pn = Math.max(0f, Math.min(1f, (peakDb + 60f) / 60f));
            mRmsNorm = mRmsNorm * 0.45f + rn * 0.55f;
            long now = System.currentTimeMillis();
            if (pn >= mPeakHoldNorm || now - mPeakHoldTs > 950) {
                mPeakHoldNorm = pn;
                mPeakHoldTs = now;
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float barH = dp(16);
            float rad = barH / 2f;

            pBg.setColor(cCardAlt);
            r.set(0, 0, w, barH);
            c.drawRoundRect(r, rad, rad, pBg);

            if (mRmsNorm > 0.005f) {
                float fw = Math.max(barH, w * mRmsNorm);
                pFill.setShader(new LinearGradient(0, 0, w, 0,
                        new int[]{cGood, cAccent, cWarn, cRed},
                        new float[]{0f, 0.55f, 0.82f, 0.98f}, Shader.TileMode.CLAMP));
                r.set(0, 0, Math.min(w, fw), barH);
                c.drawRoundRect(r, rad, rad, pFill);
                pFill.setShader(null);
            }

            // Peak-hold marker tick
            if (mPeakHoldNorm > 0.01f) {
                float px = Math.max(dp(2), Math.min(w - dp(3), w * mPeakHoldNorm));
                pTick.setColor(mPeakHoldNorm > 0.92f ? cRed : cText);
                r.set(px - dp(1.5f), 0, px + dp(1.5f), barH);
                c.drawRoundRect(r, dp(1.5f), dp(1.5f), pTick);
            }

            // dBFS Scale ticks (-60, -40, -20, -6, 0 dB)
            pTxt.setColor(cTextSub);
            String[] marks = new String[]{"-60", "-40", "-20", "-6", "0 dB"};
            float[] pos = new float[]{0f, 0.333f, 0.666f, 0.90f, 1f};
            for (int i = 0; i < marks.length; i++) {
                float x = w * pos[i];
                if (i == 0) pTxt.setTextAlign(Paint.Align.LEFT);
                else if (i == marks.length - 1) pTxt.setTextAlign(Paint.Align.RIGHT);
                else pTxt.setTextAlign(Paint.Align.CENTER);
                c.drawText(marks[i], x, barH + dp(14), pTxt);
            }
        }
    }

    private final class WaveformView extends View {
        private short[] mSamples = new short[128];
        private final Paint pBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pGrid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint pWave = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF r = new RectF();

        WaveformView(Context ctx) {
            super(ctx);
            pWave.setStyle(Paint.Style.STROKE);
            pWave.setStrokeWidth(dp(2));
            pWave.setStrokeCap(Paint.Cap.ROUND);
            pWave.setStrokeJoin(Paint.Join.ROUND);
            pGrid.setStrokeWidth(dp(1));
        }

        void update(short[] samples) {
            mSamples = samples;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth();
            float h = getHeight();
            float mid = h / 2f;

            pBg.setColor(cCardAlt);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, dp(12), dp(12), pBg);

            pGrid.setColor(cBorder);
            c.drawLine(dp(8), mid, w - dp(8), mid, pGrid);

            if (mSamples == null || mSamples.length < 2) return;
            pWave.setColor(cAccent);
            mPath.reset();
            float dx = (w - dp(16)) / (float) (mSamples.length - 1);
            for (int i = 0; i < mSamples.length; i++) {
                float x = dp(8) + i * dx;
                float norm = Math.max(-1f, Math.min(1f, mSamples[i] / 24000f));
                float y = mid - norm * (mid - dp(8));
                if (i == 0) mPath.moveTo(x, y);
                else mPath.lineTo(x, y);
            }
            c.drawPath(mPath, pWave);
        }
    }

    // =========================================================================
    // UI COMPONENT FACTORIES
    // =========================================================================

    private LinearLayout makeCard(int bgColor) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRoundedBg(bgColor, dp(22), cBorder, dp(1)));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        return card;
    }

    private View makeSectionHeader(String title, String sub) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, dp(8));
        box.addView(makeText(title, 16f, true, cText));
        if (sub != null && !sub.isEmpty()) {
            TextView s = makeText(sub, 12f, false, cTextSub);
            s.setPadding(0, dp(2), 0, 0);
            box.addView(s);
        }
        return box;
    }

    private View makeDeviceRow(String name, String subtitle, boolean selected, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(makeRoundedBg(selected ? cAccentSoft : cCardAlt, dp(16),
                selected ? cAccent : 0, selected ? dp(1.5f) : 0));
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        row.setLayoutParams(lp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(makeText(name, 14f, true, cText));
        texts.addView(makeText(subtitle, 11.5f, false, selected ? cText : cTextSub));
        row.addView(texts);

        TextView dot = makeChip(selected ? "Active ✓" : "Select",
                selected ? cAccent : cCard, selected ? cOnAccent : cTextSub);
        row.addView(dot);
        row.setOnClickListener(onClick);
        return row;
    }

    private View makeLabeledRow(String label, View control) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView tv = makeText(label, 13.5f, false, cText);
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);
        row.addView(control);
        return row;
    }

    private View makeSwitchRow(String title, String sub, Switch sw) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.setPadding(0, 0, dp(10), 0);
        box.addView(makeText(title, 13.5f, true, cText));
        box.addView(makeText(sub, 11.5f, false, cTextSub));
        row.addView(box);
        row.addView(sw);
        return row;
    }

    private Spinner makeStyledSpinner(String[] items, int selectedIdx) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int p, View cv, ViewGroup parent) {
                TextView tv = (TextView) super.getView(p, cv, parent);
                tv.setTextColor(cText);
                tv.setTextSize(13f);
                return tv;
            }
            @Override public View getDropDownView(int p, View cv, ViewGroup parent) {
                TextView tv = (TextView) super.getDropDownView(p, cv, parent);
                tv.setTextColor(cText);
                tv.setBackgroundColor(cCard);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                return tv;
            }
        };
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setSelection(Math.max(0, Math.min(items.length - 1, selectedIdx)));
        sp.setBackground(makeRoundedBg(cCardAlt, dp(12), cBorder, dp(1)));
        sp.setPadding(dp(10), dp(6), dp(10), dp(6));
        return sp;
    }

    private TextView makePrimaryButton(String label, int bg, int fg) {
        TextView btn = makeText(label, 13.5f, true, fg);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(makeRoundedBg(bg, dp(22), 0, 0));
        btn.setPadding(dp(14), dp(12), dp(14), dp(12));
        return btn;
    }

    private TextView makeChip(String label, int bg, int fg) {
        TextView tv = makeText(label, 11.5f, true, fg);
        tv.setBackground(makeRoundedBg(bg, dp(16), 0, 0));
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        return tv;
    }

    private TextView makeText(String s, float spSize, boolean bold, int color) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, spSize);
        tv.setTypeface(Typeface.create("sans-serif-medium", bold ? Typeface.BOLD : Typeface.NORMAL));
        tv.setTextColor(color);
        return tv;
    }

    private GradientDrawable makeRoundedBg(int fillColor, float radiusPx, int strokeColor, int strokeWidthPx) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0 && strokeColor != 0) {
            gd.setStroke(strokeWidthPx, strokeColor);
        }
        return gd;
    }

    private void addMarginTop(View v, int topPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, topPx, 0, 0);
        v.setLayoutParams(lp);
    }

    private int dp(float d) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, d, getResources().getDisplayMetrics()));
    }

    private float sp(float s) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, s, getResources().getDisplayMetrics());
    }

    private static int indexOf(int[] arr, int val) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == val) return i;
        return 0;
    }

    private static int sysColor(Resources res, String name, int fallback) {
        try {
            int id = res.getIdentifier(name, "color", "android");
            if (id != 0) return res.getColor(id, null);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int withAlpha(int c, int a) {
        return (c & 0x00FFFFFF) | ((a & 0xFF) << 24);
    }

    private boolean isPackageInstalled(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String formatBtRateMaskSummary(int mask) {
        if (mask <= 0) return "";
        StringBuilder sb = new StringBuilder();
        int[] bits = new int[]{1, 2, 4, 8, 16, 32};
        String[] lbls = new String[]{"44.1", "48", "88.2", "96", "176.4", "192"};
        for (int i = 0; i < bits.length; i++) {
            if ((mask & bits[i]) != 0) {
                if (sb.length() > 0) sb.append("/");
                sb.append(lbls[i]);
            }
        }
        if (sb.length() > 0) sb.append(" kHz");
        return sb.toString();
    }

    private static int blend(int a, int b, float ratio) {
        int r = Math.round(Color.red(a) * (1f - ratio) + Color.red(b) * ratio);
        int g = Math.round(Color.green(a) * (1f - ratio) + Color.green(b) * ratio);
        int bl = Math.round(Color.blue(a) * (1f - ratio) + Color.blue(b) * ratio);
        return Color.rgb(r, g, bl);
    }

    /**
     * High-craft thick expressive pill slider (Material 3 / iPadOS-inspired) with
     * Monet gradient fill, glass top specular highlight, subtle edge border,
     * embedded capsule thumb handle, and smooth tactile scrubbing.
     */
    private static final class ThickPillSlider extends View {
        interface OnValueChangeListener {
            void onValueChanged(int value, boolean fromUser);
        }

        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mTrackRect = new RectF();
        private final RectF mFillRect = new RectF();
        private final RectF mThumbRect = new RectF();
        private final Path mClipPath = new Path();
        private final float mDensity;
        private final float mBaseTrackH;
        private final int mAccent;
        private final int mAccentHi;
        private final int mTrackBg;

        private int mMax = 100;
        private int mProgress = 0;
        private float mVisualFrac = 0f;
        private boolean mDragging = false;
        private OnValueChangeListener mListener;

        ThickPillSlider(Context ctx, int accentColor, int trackBgColor, int trackHeightPx) {
            super(ctx);
            mDensity = ctx.getResources().getDisplayMetrics().density;
            mBaseTrackH = Math.max(12f * mDensity, trackHeightPx);
            mAccent = accentColor;
            mAccentHi = blend(accentColor, Color.WHITE, 0.30f);
            mTrackBg = trackBgColor;

            mTrackPaint.setStyle(Paint.Style.FILL);
            mTrackPaint.setColor(blend(trackBgColor, Color.BLACK, 0.14f));
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(Math.max(1f, 0.9f * mDensity));
            mBorderPaint.setColor(withAlpha(Color.WHITE, 26));
            mFillPaint.setStyle(Paint.Style.FILL);
            mGlossPaint.setStyle(Paint.Style.FILL);
            mThumbPaint.setStyle(Paint.Style.FILL);
            mThumbPaint.setColor(withAlpha(Color.WHITE, 232));
        }

        void setMax(int max) {
            mMax = Math.max(1, max);
            mVisualFrac = Math.max(0f, Math.min(1f, mProgress / (float) mMax));
            invalidate();
        }

        void setProgress(int p) {
            mProgress = Math.max(0, Math.min(mMax, p));
            mVisualFrac = mProgress / (float) mMax;
            invalidate();
        }

        void setOnValueChangeListener(OnValueChangeListener l) {
            mListener = l;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!isEnabled()) return false;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mDragging = true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                updateFromTouchX(ev.getX());
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (mDragging) {
                    updateFromTouchX(ev.getX());
                    return true;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (mDragging) {
                    updateFromTouchX(ev.getX());
                    mDragging = false;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    return true;
                }
            }
            return super.onTouchEvent(ev);
        }

        private void updateFromTouchX(float x) {
            float pad = 2f * mDensity;
            float w = Math.max(1f, getWidth() - pad * 2f);
            float frac = Math.max(0f, Math.min(1f, (x - pad) / w));
            mVisualFrac = frac;
            int next = Math.round(frac * mMax);
            if (next != mProgress) {
                boolean hitEdge = (next == 0 || next == mMax);
                mProgress = next;
                if (hitEdge) {
                    try { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) {}
                }
                if (mListener != null) mListener.onValueChanged(mProgress, true);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 4 || h <= 4) return;

            float padX = 2f * mDensity;
            float th = mBaseTrackH + (mDragging ? 2.5f * mDensity : 0f);
            th = Math.min(th, h - 4f * mDensity);
            float top = (h - th) * 0.5f;
            float r = th * 0.5f;

            mTrackRect.set(padX, top, w - padX, top + th);
            c.drawRoundRect(mTrackRect, r, r, mTrackPaint);

            float trackW = mTrackRect.width();
            float fillW = trackW * mVisualFrac;
            if (fillW > 1f) {
                c.save();
                mClipPath.reset();
                mClipPath.addRoundRect(mTrackRect, r, r, Path.Direction.CW);
                c.clipPath(mClipPath);

                float visW = Math.max(th, fillW);
                float left = mTrackRect.left + fillW - visW;
                mFillRect.set(left, top, mTrackRect.left + fillW, top + th);
                mFillPaint.setShader(new LinearGradient(
                        mTrackRect.left, top, mTrackRect.left + Math.max(th, fillW), top + th,
                        mAccent, mAccentHi, Shader.TileMode.CLAMP));
                c.drawRoundRect(mFillRect, r, r, mFillPaint);

                // Subtle upper glass sheen along filled bar
                mGlossPaint.setShader(new LinearGradient(
                        0f, top, 0f, top + th * 0.52f,
                        withAlpha(Color.WHITE, mDragging ? 76 : 52),
                        Color.TRANSPARENT, Shader.TileMode.CLAMP));
                c.drawRect(mTrackRect.left, top, mTrackRect.left + fillW, top + th * 0.52f, mGlossPaint);

                // Crisp embedded vertical capsule handle near fill tip
                if (fillW >= th * 0.72f) {
                    float handleW = (mDragging ? 3.8f : 3.0f) * mDensity;
                    float handleH = th * 0.54f;
                    float hx = mTrackRect.left + fillW - Math.max(handleW * 2.0f, th * 0.34f);
                    float hy = top + (th - handleH) * 0.5f;
                    mThumbRect.set(hx - handleW * 0.5f, hy, hx + handleW * 0.5f, hy + handleH);
                    c.drawRoundRect(mThumbRect, handleW * 0.5f, handleW * 0.5f, mThumbPaint);
                }
                c.restore();
            }

            c.drawRoundRect(mTrackRect, r, r, mBorderPaint);
        }
    }
}

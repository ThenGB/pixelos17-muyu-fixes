package com.muyu.focuspen;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dedicated Material You Xiaomi Focus Pen Settings & Control Center.
 * Native Adaptive 144 Hz VRR • Smart Charging • HyperOS Button Defaults & Partial Screenshot • BLE Firmware OTA Check.
 */
public final class MainActivity extends Activity {
    private static final String BASE_URL = "http://127.0.0.1:47624";

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private boolean mResumed = false;
    private boolean mDark = false;
    private int cBg, cCard, cCardAlt, cBorder, cAccent, cAccentSoft, cOnAccent, cText, cTextSub, cGood, cWarn;

    private JSONObject mStatus = new JSONObject();
    private JSONObject mConfig = new JSONObject();
    private LinearLayout mBody;
    private TextView mHeroTitle, mHeroSub, mHeroBadge;
    private TextView mFwStatusText;
    private View mBatteryFill;
    private boolean mUpdatingUi = false;
    private String mLastOtaSummary = "Tap 'Check Firmware & OTA' to inspect live BLE firmware version";
    private boolean mCheckingFw = false;

    private static final String[] ACTION_VALS = new String[]{
            "partial_screenshot", "screenshot", "quick_note", "shutter_or_pulse",
            "smart_focus", "clear_ink", "clear_or_spotlight", "toggle_mode",
            "set_highlighter", "shutter", "page_up", "page_down", "pulse", "back", "home", "none"
    };
    private static final String[] ACTION_LABELS = new String[]{
            "Partial Screenshot (HyperOS Crop)",
            "Full Screenshot",
            "Quick Note / Writing Canvas",
            "Camera Shutter / Laser Pulse (Stable)",
            "Camera Shutter / Cycle Mode",
            "Clear On-Screen Ink",
            "Clear Ink / Toggle Spotlight",
            "Cycle Laser / Spotlight / Highlighter",
            "Switch to Highlighter Ink",
            "Remote Camera Shutter",
            "Previous Slide / Switch Color",
            "Next Slide / Switch Brush",
            "Laser Ring Pulse",
            "Back",
            "Home",
            "Disabled"
    };

    private static final String[] LASER_COLORS = new String[]{
            "#FF3B30", "#38BDF8", "#34D399", "#FBBF24", "#C084FC"
    };
    private static final String[] LASER_NAMES = new String[]{
            "HyperOS Red", "Sky Cyan", "Emerald", "Amber", "Violet"
    };

    private final Runnable mPollTask = new Runnable() {
        @Override public void run() {
            if (!mResumed) return;
            fetchStatus(false);
            mMain.postDelayed(this, 2500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        refreshPalette();
        buildShell();
        applySystemBars();
        fetchStatus(true);
        // Trigger initial passive BLE GATT firmware & battery check
        mMain.postDelayed(new Runnable() {
            @Override public void run() {
                if (mResumed && !mCheckingFw) runFirmwareCheck(false);
            }
        }, 700L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        fetchStatus(true);
        mMain.removeCallbacks(mPollTask);
        mMain.postDelayed(mPollTask, 2500L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        mResumed = false;
        mMain.removeCallbacks(mPollTask);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshPalette();
        buildShell();
        applySystemBars();
        renderControls();
    }

    private void refreshPalette() {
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

        if (mDark) {
            cBg = n1000; cCard = n900; cCardAlt = n800;
            cBorder = withAlpha(a200, 48);
            cAccent = a200; cAccentSoft = withAlpha(a700, 120); cOnAccent = a900;
            cText = n50; cTextSub = n2_200;
            cGood = 0xFF34D399; cWarn = 0xFFFBBF24;
        } else {
            cBg = n100; cCard = n50; cCardAlt = 0xFFE9EDF5;
            cBorder = withAlpha(a600, 40);
            cAccent = a600; cAccentSoft = a100; cOnAccent = Color.WHITE;
            cText = n900; cTextSub = n2_600;
            cGood = 0xFF0F8A5F; cWarn = 0xFFD97706;
        }
    }

    private void applySystemBars() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.setStatusBarColor(cBg);
            w.setNavigationBarColor(cBg);
            View decor = w.peekDecorView();
            if (decor != null) {
                WindowInsetsController wic = decor.getWindowInsetsController();
                if (wic != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    wic.setSystemBarsAppearance(mDark ? 0 : mask, mask);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void buildShell() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(cBg);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER_HORIZONTAL);
        center.setPadding(dp(18), dp(42), dp(18), dp(42));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int maxW = Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(680));
        col.setLayoutParams(new LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Top Bar
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(2), 0, dp(2), dp(14));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titleBox.addView(makeText("Xiaomi Focus Pen", 23f, true, cText));
        titleBox.addView(makeText("Adaptive 144 Hz • Smart Charging • HyperOS Controls", 12.5f, false, cTextSub));
        top.addView(titleBox);

        mHeroBadge = makeChip("Connecting...", cCardAlt, cTextSub);
        top.addView(mHeroBadge);
        col.addView(top);

        // Hero Live Pen Card
        LinearLayout hero = makeCard(cCard);
        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        hRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout hTxt = new LinearLayout(this);
        hTxt.setOrientation(LinearLayout.VERTICAL);
        hTxt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mHeroTitle = makeText("Xiaomi Focus Pen", 16f, true, cText);
        mHeroSub = makeText("Reading live hardware sensors...", 12.5f, false, cTextSub);
        mHeroSub.setPadding(0, dp(3), 0, 0);
        hTxt.addView(mHeroTitle);
        hTxt.addView(mHeroSub);
        hRow.addView(hTxt);
        hero.addView(hRow);

        FrameLayout batTrack = new FrameLayout(this);
        batTrack.setBackground(makeRounded(cCardAlt, dp(8), 0, 0));
        LinearLayout.LayoutParams btLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10));
        btLp.topMargin = dp(12);
        batTrack.setLayoutParams(btLp);

        mBatteryFill = new View(this);
        mBatteryFill.setBackground(makeRounded(cGood, dp(8), 0, 0));
        batTrack.addView(mBatteryFill, new FrameLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.MATCH_PARENT));
        hero.addView(batTrack);

        col.addView(hero);

        mBody = new LinearLayout(this);
        mBody.setOrientation(LinearLayout.VERTICAL);
        col.addView(mBody);

        center.addView(col);
        scroll.addView(center);
        root.addView(scroll);
        setContentView(root);
    }

    private void updateHero() {
        boolean ok = mStatus.optBoolean("ok", false);
        if (!ok) {
            if (mHeroBadge != null) mHeroBadge.setText("● Daemon Offline");
            if (mHeroSub != null) mHeroSub.setText("Reboot after KernelSU install to activate MuyuFocusPen daemon");
            return;
        }
        boolean docked = mStatus.optBoolean("docked", false);
        boolean charging = mStatus.optBoolean("charging", false);
        boolean smartPaused = mStatus.optBoolean("smartChargePaused", false);
        boolean bt = mStatus.optBoolean("btConnected", false);
        int soc = mStatus.optInt("soc", -1);
        int placeErr = mStatus.optInt("placeErr", 0);
        String mac = mStatus.optString("mac", "");
        String fw = mStatus.optString("fwVersion", "");
        String mode = mConfig.optString("holdMode", "laser");
        String modeLbl = "laser".equals(mode) ? "Laser Pointer"
                : ("spotlight".equals(mode) ? "Spotlight"
                   : ("highlighter".equals(mode) ? "Highlighter" : "Air Mouse"));

        String pct = (soc >= 0 && soc <= 100) ? (soc + "%") : "--%";
        if (mHeroBadge != null) {
            if (placeErr == 1) {
                mHeroBadge.setText("⚠ Align Pen");
                mHeroBadge.setBackground(makeRounded(withAlpha(cWarn, 44), dp(999), dp(1), cWarn));
                mHeroBadge.setTextColor(cWarn);
            } else if (smartPaused) {
                mHeroBadge.setText("🛡 Paused " + pct);
                mHeroBadge.setBackground(makeRounded(cAccentSoft, dp(999), dp(1), cAccent));
                mHeroBadge.setTextColor(cAccent);
            } else if (charging) {
                mHeroBadge.setText("⚡ Charging " + pct);
                mHeroBadge.setBackground(makeRounded(withAlpha(cGood, 42), dp(999), dp(1), cGood));
                mHeroBadge.setTextColor(cGood);
            } else if (docked) {
                mHeroBadge.setText("● Docked " + pct);
                mHeroBadge.setBackground(makeRounded(cAccentSoft, dp(999), dp(1), cAccent));
                mHeroBadge.setTextColor(cAccent);
            } else {
                mHeroBadge.setText("✎ Ready " + pct);
                mHeroBadge.setBackground(makeRounded(cAccentSoft, dp(999), dp(1), cAccent));
                mHeroBadge.setTextColor(cAccent);
            }
        }
        if (mHeroTitle != null) {
            mHeroTitle.setText("Xiaomi Focus Pen  •  " + pct);
        }
        if (mHeroSub != null) {
            StringBuilder sb = new StringBuilder();
            sb.append(bt ? "Bluetooth Connected" : "Bluetooth Idle");
            sb.append(" • ").append(modeLbl);
            sb.append(" • 144 Hz Adaptive");
            if (!fw.isEmpty()) sb.append(" • FW ").append(fw);
            else if (!mac.isEmpty()) sb.append(" • ").append(mac.toUpperCase(Locale.US));
            mHeroSub.setText(sb.toString());
        }
        if (mBatteryFill != null) {
            final float frac = (soc >= 0 && soc <= 100) ? (soc / 100f) : 0.05f;
            final int colBar = placeErr == 1 ? cWarn : (smartPaused ? cAccent : (charging ? cGood : cAccent));
            mBatteryFill.setBackground(makeRounded(colBar, dp(8), 0, 0));
            mBatteryFill.post(new Runnable() {
                @Override public void run() {
                    View p = (View) mBatteryFill.getParent();
                    if (p != null && p.getWidth() > 0) {
                        ViewGroup.LayoutParams lp = mBatteryFill.getLayoutParams();
                        lp.width = Math.max(dp(12), Math.round(p.getWidth() * frac));
                        mBatteryFill.setLayoutParams(lp);
                    }
                }
            });
        }
    }

    private void renderControls() {
        if (mBody == null) return;
        mUpdatingUi = true;
        mBody.removeAllViews();

        // 1. Smart Charging Protection Card (Prevent Overcharge!)
        LinearLayout chgCard = makeCard(cCard);
        chgCard.addView(makeSectionTitle("Smart Charging Protection"));
        boolean smartChg = mConfig.optBoolean("smartCharging", true);
        int stopPct = mConfig.optInt("chargeStopPct", 80);
        int startPct = mConfig.optInt("chargeStartPct", 50);
        boolean pausedNow = mStatus.optBoolean("smartChargePaused", false);

        chgCard.addView(makeSwitchRow(
                "Smart Pen Charging",
                pausedNow
                        ? ("Active • Charging paused at " + mStatus.optInt("soc", stopPct) + "% (resumes ≤ " + startPct + "%)")
                        : "Stop charging at upper threshold and only resume below lower threshold",
                smartChg,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (mUpdatingUi) return;
                        postConfig("smartCharging", checked, true);
                    }
                }));

        chgCard.addView(makeStepSliderRow(
                "Stop Charging At (Max Threshold)", stopPct, 60, 95, 5, "%",
                new IntChangeListener() {
                    @Override public void onChanged(int val) {
                        int curStart = mConfig.optInt("chargeStartPct", 50);
                        try {
                            JSONObject req = new JSONObject();
                            req.put("chargeStopPct", val);
                            if (curStart >= val) req.put("chargeStartPct", Math.max(20, val - 10));
                            postConfigObj(req, true);
                        } catch (Throwable ignored) {}
                    }
                }));

        chgCard.addView(makeStepSliderRow(
                "Start Charging Below (Resume Threshold)", startPct, 20, Math.max(25, stopPct - 5), 5, "%",
                new IntChangeListener() {
                    @Override public void onChanged(int val) {
                        postConfig("chargeStartPct", val, false);
                    }
                }));
        mBody.addView(chgCard);

        // 2. Focus Button Hold Behavior (Laser / Spotlight / Highlighter / Air Mouse)
        LinearLayout modeCard = makeCard(cCard);
        modeCard.addView(makeSectionTitle("Focus / Spotlight Button (Press & Hold)"));
        modeCard.addView(makeText("HyperOS default: Virtual Laser Pointer, Spotlight Projector & Highlighter Ink.", 12f, false, cTextSub));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrLp.topMargin = dp(10);
        modeRow.setLayoutParams(mrLp);

        String curMode = mConfig.optString("holdMode", "laser");
        modeRow.addView(makeModePill("Laser", "laser", curMode));
        modeRow.addView(makeModePill("Spotlight", "spotlight", curMode));
        modeRow.addView(makeModePill("Highlight", "highlighter", curMode));
        modeRow.addView(makeModePill("Mouse", "mouse", curMode));
        modeCard.addView(modeRow);

        // Laser / Ink Color Swatches
        LinearLayout colLabel = new LinearLayout(this);
        colLabel.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clLp.topMargin = dp(14);
        colLabel.setLayoutParams(clLp);
        colLabel.addView(makeText("Beam & Ink Color", 13.5f, true, cText));
        modeCard.addView(colLabel);

        LinearLayout swatchRow = new LinearLayout(this);
        swatchRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(8);
        swatchRow.setLayoutParams(srLp);
        String curHex = mConfig.optString("laserColor", "#FF3B30");
        for (int i = 0; i < LASER_COLORS.length; i++) {
            final String hex = LASER_COLORS[i];
            boolean sel = hex.equalsIgnoreCase(curHex);
            TextView sw = new TextView(this);
            sw.setText(sel ? "✓" : "");
            sw.setGravity(Gravity.CENTER);
            sw.setTextColor(Color.WHITE);
            sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            sw.setTypeface(Typeface.DEFAULT_BOLD);
            int c = Color.parseColor(hex);
            sw.setBackground(makeRounded(c, dp(999), sel ? dp(3) : dp(1), sel ? cText : withAlpha(Color.WHITE, 90)));
            LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(dp(38), dp(38));
            swLp.rightMargin = dp(10);
            sw.setLayoutParams(swLp);
            sw.setContentDescription(LASER_NAMES[i]);
            sw.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    postConfig("laserColor", hex, true);
                }
            });
            swatchRow.addView(sw);
        }
        modeCard.addView(swatchRow);

        // Sliders: Speed, Size, Spotlight Radius
        modeCard.addView(makeSliderRow("Pointer Sensitivity", mConfig.optDouble("pointerSpeed", 1.35), 0.5, 2.5, 100, "x",
                new FloatChangeListener() {
                    @Override public void onChanged(double val) { postConfig("pointerSpeed", val, false); }
                }));
        modeCard.addView(makeSliderRow("Dot / Ink Size", mConfig.optDouble("pointerSize", 1.0), 0.6, 1.8, 100, "x",
                new FloatChangeListener() {
                    @Override public void onChanged(double val) { postConfig("pointerSize", val, false); }
                }));
        modeCard.addView(makeSliderRow("Spotlight Beam Radius", mConfig.optInt("spotlightRadius", 135), 80, 220, 1, " dp",
                new FloatChangeListener() {
                    @Override public void onChanged(double val) { postConfig("spotlightRadius", (int) Math.round(val), false); }
                }));

        // Live Preview Row
        LinearLayout prevRow = new LinearLayout(this);
        prevRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = dp(12);
        prevRow.setLayoutParams(prLp);
        prevRow.addView(makePreviewBtn("Pen OSD", "attach"));
        prevRow.addView(makePreviewBtn("Laser", "laser"));
        prevRow.addView(makePreviewBtn("Spotlight", "spotlight"));
        prevRow.addView(makePreviewBtn("Crop Shot", "partial_screenshot"));
        modeCard.addView(prevRow);
        mBody.addView(modeCard);

        // 3. Customizable 3-Button Mapping Card (Official HyperOS Defaults!)
        LinearLayout btnCard = makeCard(cCard);
        LinearLayout btnHdr = new LinearLayout(this);
        btnHdr.setOrientation(LinearLayout.HORIZONTAL);
        btnHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView bt = makeSectionTitle("Button Actions (HyperOS Defaults)");
        bt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnHdr.addView(bt);

        TextView resetBtn = makeChip("Reset Defaults", cCardAlt, cAccent);
        resetBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                resetToHyperOsDefaults();
            }
        });
        btnHdr.addView(resetBtn);
        btnCard.addView(btnHdr);

        btnCard.addView(makeActionSpinner("Focus Button — Short Press", "focusShort", mConfig.optString("focusShort", "shutter_or_pulse")));
        btnCard.addView(makeActionSpinner("Focus Button — Double Press", "focusDouble", mConfig.optString("focusDouble", "clear_ink")));
        btnCard.addView(makeActionSpinner("Secondary (Upper) — Hold", "upperLong", mConfig.optString("upperLong", "partial_screenshot")));
        btnCard.addView(makeActionSpinner("Secondary (Upper) — Short Press", "upperShort", mConfig.optString("upperShort", "page_up")));
        btnCard.addView(makeActionSpinner("Primary (Lower) — Hold", "lowerLong", mConfig.optString("lowerLong", "quick_note")));
        btnCard.addView(makeActionSpinner("Primary (Lower) — Short Press", "lowerShort", mConfig.optString("lowerShort", "page_down")));
        btnCard.addView(makeQuickNoteAppSpinner(mConfig.optString("quickNotePkg", "")));
        mBody.addView(btnCard);

        // 4. Display, OSD & Status Bar Integration
        LinearLayout sysCard = makeCard(cCard);
        sysCard.addView(makeSectionTitle("System UI & OSD Integration"));
        sysCard.addView(makeText("Adaptive 144 Hz VRR is always active — works seamlessly at 60 / 90 / 120 / 144 Hz with zero lock.", 12f, false, cTextSub));
        sysCard.addView(makeSwitchRow(
                "Xiaomi Focus Pen OSD",
                "Show Material You pill on attach, charging, smart charge pause, and detach",
                mConfig.optBoolean("showPenOsd", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (mUpdatingUi) return;
                        postConfig("showPenOsd", checked, false);
                    }
                }));
        sysCard.addView(makeSwitchRow(
                "Hide Status Bar Battery Notification",
                "Silence noisy 100% status bar icon (battery moves to OSD, QS Tile & Sidebar)",
                mConfig.optBoolean("hideStatusBarNotif", true),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (mUpdatingUi) return;
                        postConfig("hideStatusBarNotif", checked, false);
                    }
                }));
        mBody.addView(sysCard);

        // 5. Xiaomi Focus Pen Firmware & Official OTA Update Card
        LinearLayout fwCard = makeCard(cCard);
        fwCard.addView(makeSectionTitle("Xiaomi Firmware & OTA Update"));
        String fwVer = mStatus.optString("fwVersion", "");
        String hwVer = mStatus.optString("hwVersion", "");
        String mac = mStatus.optString("mac", "");
        String infoLine = "Installed FW: " + (fwVer.isEmpty() ? "Tap Check below" : fwVer)
                + (hwVer.isEmpty() ? "" : "  •  HW: " + hwVer)
                + (mac.isEmpty() ? "" : "  •  MAC: " + mac.toUpperCase(Locale.US));
        fwCard.addView(makeText(infoLine, 12.5f, true, cText));

        mFwStatusText = makeText(mLastOtaSummary, 12f, false, cTextSub);
        mFwStatusText.setPadding(0, dp(4), 0, dp(10));
        fwCard.addView(mFwStatusText);

        LinearLayout fwBtnRow = new LinearLayout(this);
        fwBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView checkBtn = new TextView(this);
        checkBtn.setText(mCheckingFw ? "Inspecting BLE GATT..." : "Check Firmware & Xiaomi OTA");
        checkBtn.setGravity(Gravity.CENTER);
        checkBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        checkBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        checkBtn.setPadding(dp(16), dp(11), dp(16), dp(11));
        checkBtn.setTextColor(cOnAccent);
        checkBtn.setBackground(makeRounded(cAccent, dp(999), 0, 0));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        checkBtn.setLayoutParams(cbLp);
        checkBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                runFirmwareCheck(true);
            }
        });
        fwBtnRow.addView(checkBtn);
        fwCard.addView(fwBtnRow);

        fwCard.addView(makeSwitchRow(
                "DFU Update Power Mode",
                "Temporarily bypass Smart Charging limit so wireless power stays steady during firmware updates",
                mStatus.optBoolean("dfuPowerBoost", false),
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                        if (mUpdatingUi) return;
                        setDfuPowerBoost(checked);
                    }
                }));
        mBody.addView(fwCard);

        mUpdatingUi = false;
    }

    private void runFirmwareCheck(final boolean showToast) {
        if (mCheckingFw) return;
        mCheckingFw = true;
        if (mFwStatusText != null) mFwStatusText.setText("Reading Xiaomi Focus Pen BLE GATT & checking Xiaomi OTA...");
        PenFirmwareManager mgr = new PenFirmwareManager(this);
        mgr.inspectAndCheckOta(mStatus.optString("mac", ""), new PenFirmwareManager.Callback() {
            @Override
            public void onComplete(PenFirmwareManager.PenFwInfo info) {
                mCheckingFw = false;
                if (info.ok) {
                    mLastOtaSummary = info.otaStatus
                            + (info.bleBattery >= 0 ? ("  •  BLE Battery: " + info.bleBattery + "%") : "");
                    if (showToast) {
                        Toast.makeText(MainActivity.this, "Focus Pen GATT checked: " +
                                (info.fwVersion.isEmpty() ? "OK" : "FW " + info.fwVersion), Toast.LENGTH_SHORT).show();
                    }
                    fetchStatus(true);
                } else {
                    mLastOtaSummary = "BLE check: " + (info.error.isEmpty() ? "Pen sleeping — attach or press button" : info.error);
                    if (mFwStatusText != null) mFwStatusText.setText(mLastOtaSummary);
                    if (showToast) Toast.makeText(MainActivity.this, mLastOtaSummary, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    private void setDfuPowerBoost(final boolean enable) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("enable", enable);
                    final JSONObject res = httpJson("POST", "/dfu_power", req);
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            if (res != null && res.optBoolean("ok", false)) {
                                mStatus = res;
                                updateHero();
                            }
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }).start();
    }

    private void resetToHyperOsDefaults() {
        new Thread(new Runnable() {
            @Override public void run() {
                final JSONObject res = httpJson("POST", "/reset_defaults", new JSONObject());
                mMain.post(new Runnable() {
                    @Override public void run() {
                        if (res != null && res.optBoolean("ok", false)) {
                            mStatus = res;
                            JSONObject cfg = res.optJSONObject("config");
                            if (cfg != null) mConfig = cfg;
                            updateHero();
                            renderControls();
                            Toast.makeText(MainActivity.this, "Restored official Xiaomi HyperOS defaults", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        }).start();
    }

    private View makeModePill(String label, final String modeVal, String curMode) {
        boolean sel = modeVal.equals(curMode);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
        tv.setTypeface(Typeface.create("sans-serif-medium", sel ? Typeface.BOLD : Typeface.NORMAL));
        tv.setPadding(dp(8), dp(10), dp(8), dp(10));
        tv.setTextColor(sel ? cOnAccent : cText);
        tv.setBackground(makeRounded(sel ? cAccent : cCardAlt, dp(14), sel ? 0 : dp(1), cBorder));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                postConfig("holdMode", modeVal, true);
            }
        });
        return tv;
    }

    private View makePreviewBtn(String label, final String kind) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setPadding(dp(6), dp(9), dp(6), dp(9));
        tv.setTextColor(cAccent);
        tv.setBackground(makeRounded(cAccentSoft, dp(999), dp(1), cBorder));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if ("partial_screenshot".equals(kind)) {
                    triggerPartialScreenshot();
                } else {
                    triggerPreview(kind);
                }
            }
        });
        return tv;
    }

    private interface FloatChangeListener { void onChanged(double val); }
    private interface IntChangeListener { void onChanged(int val); }

    private View makeStepSliderRow(String title, int cur, final int min, final int max, final int step,
                                   final String suffix, final IntChangeListener onChange) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, dp(2));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        TextView t = makeText(title, 13.5f, true, cText);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView vTxt = makeText(cur + suffix, 13f, true, cAccent);
        hdr.addView(t);
        hdr.addView(vTxt);
        box.addView(hdr);

        final int steps = Math.max(1, (max - min) / step);
        SeekBar sb = new SeekBar(this);
        sb.setMax(steps);
        int clamped = Math.max(min, Math.min(max, cur));
        sb.setProgress(Math.round((clamped - min) / (float) step));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                int v = min + progress * step;
                vTxt.setText(v + suffix);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                if (mUpdatingUi) return;
                int v = min + s.getProgress() * step;
                onChange.onChanged(v);
            }
        });
        box.addView(sb);
        return box;
    }

    private View makeSliderRow(String title, double cur, final double min, final double max, final int scale,
                               final String suffix, final FloatChangeListener onChange) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, dp(2));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        TextView t = makeText(title, 13.5f, true, cText);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView vTxt = makeText(formatVal(cur, scale, suffix), 13f, true, cAccent);
        hdr.addView(t);
        hdr.addView(vTxt);
        box.addView(hdr);

        SeekBar sb = new SeekBar(this);
        int maxInt = (int) Math.round((max - min) * scale);
        sb.setMax(Math.max(1, maxInt));
        int curInt = (int) Math.round((cur - min) * scale);
        sb.setProgress(Math.max(0, Math.min(maxInt, curInt)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                double v = min + ((double) progress / scale);
                vTxt.setText(formatVal(v, scale, suffix));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                if (mUpdatingUi) return;
                double v = min + ((double) s.getProgress() / scale);
                onChange.onChanged(v);
            }
        });
        box.addView(sb);
        return box;
    }

    private static String formatVal(double v, int scale, String suffix) {
        if (scale == 1) return ((int) Math.round(v)) + suffix;
        return String.format(Locale.US, "%.2f%s", v, suffix);
    }

    private View makeSwitchRow(String title, String sub, boolean checked, CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(6));

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        txt.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        txt.setPadding(0, 0, dp(12), 0);
        txt.addView(makeText(title, 14f, true, cText));
        txt.addView(makeText(sub, 12f, false, cTextSub));
        row.addView(txt);

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener(l);
        row.addView(sw);
        return row;
    }

    private View makeActionSpinner(String label, final String cfgKey, String curVal) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(8), 0, dp(4));
        row.addView(makeText(label, 13f, true, cText));

        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, ACTION_LABELS) {
            @Override public View getView(int pos, View cv, ViewGroup p) {
                TextView tv = (TextView) super.getView(pos, cv, p);
                tv.setTextColor(cText);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
            @Override public View getDropDownView(int pos, View cv, ViewGroup p) {
                TextView tv = (TextView) super.getDropDownView(pos, cv, p);
                tv.setTextColor(cText);
                tv.setBackgroundColor(cCard);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                return tv;
            }
        };
        sp.setAdapter(ad);
        sp.setBackground(makeRounded(cCardAlt, dp(12), dp(1), cBorder));
        int idx = 0;
        for (int i = 0; i < ACTION_VALS.length; i++) {
            if (ACTION_VALS[i].equals(curVal)) { idx = i; break; }
        }
        sp.setSelection(idx, false);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (first || mUpdatingUi) { first = false; return; }
                postConfig(cfgKey, ACTION_VALS[pos], false);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        sp.setLayoutParams(lp);
        row.addView(sp);
        return row;
    }

    private View makeQuickNoteAppSpinner(String curPkg) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(10), 0, dp(4));
        row.addView(makeText("Quick Note Target App", 13f, true, cText));

        final List<String> pkgs = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        pkgs.add("");
        labels.add("Auto-detect (System Notes / Google Keep)");

        try {
            PackageManager pm = getPackageManager();
            Intent it = new Intent(Intent.ACTION_MAIN);
            it.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(it, 0);
            for (ResolveInfo ri : apps) {
                String p = ri.activityInfo.packageName;
                String lbl = ri.loadLabel(pm).toString();
                String low = (p + " " + lbl).toLowerCase(Locale.US);
                if (low.contains("note") || low.contains("keep") || low.contains("canvas")
                        || low.contains("draw") || low.contains("sketch") || low.contains("paint")
                        || low.contains("obsidian") || low.contains("notion") || low.contains("memo")
                        || p.equals(curPkg)) {
                    if (!pkgs.contains(p)) {
                        pkgs.add(p);
                        labels.add(lbl + " (" + p + ")");
                    }
                }
            }
        } catch (Throwable ignored) {}

        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, labels) {
            @Override public View getView(int pos, View cv, ViewGroup p) {
                TextView tv = (TextView) super.getView(pos, cv, p);
                tv.setTextColor(cText);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                tv.setPadding(dp(12), dp(10), dp(12), dp(10));
                return tv;
            }
            @Override public View getDropDownView(int pos, View cv, ViewGroup p) {
                TextView tv = (TextView) super.getDropDownView(pos, cv, p);
                tv.setTextColor(cText);
                tv.setBackgroundColor(cCard);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                return tv;
            }
        };
        sp.setAdapter(ad);
        sp.setBackground(makeRounded(cCardAlt, dp(12), dp(1), cBorder));
        int idx = Math.max(0, pkgs.indexOf(curPkg));
        sp.setSelection(idx, false);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            private boolean first = true;
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (first || mUpdatingUi) { first = false; return; }
                postConfig("quickNotePkg", pkgs.get(pos), false);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        sp.setLayoutParams(lp);
        row.addView(sp);
        return row;
    }

    private void fetchStatus(final boolean rebuildControls) {
        new Thread(new Runnable() {
            @Override public void run() {
                final JSONObject st = httpJson("GET", "/status", null);
                mMain.post(new Runnable() {
                    @Override public void run() {
                        if (st != null && st.optBoolean("ok", false)) {
                            mStatus = st;
                            JSONObject cfg = st.optJSONObject("config");
                            if (cfg != null) mConfig = cfg;
                        } else {
                            mStatus = new JSONObject();
                        }
                        updateHero();
                        if (rebuildControls || (mBody != null && mBody.getChildCount() == 0)) {
                            renderControls();
                        }
                    }
                });
            }
        }).start();
    }

    private void postConfig(final String key, final Object val, final boolean rebuild) {
        try {
            JSONObject req = new JSONObject();
            req.put(key, val);
            postConfigObj(req, rebuild);
        } catch (Throwable ignored) {}
    }

    private void postConfigObj(final JSONObject req, final boolean rebuild) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final JSONObject res = httpJson("POST", "/config", req);
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            if (res != null && res.optBoolean("ok", false)) {
                                mStatus = res;
                                JSONObject cfg = res.optJSONObject("config");
                                if (cfg != null) mConfig = cfg;
                                updateHero();
                                if (rebuild) renderControls();
                            }
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }).start();
    }

    private void triggerPartialScreenshot() {
        new Thread(new Runnable() {
            @Override public void run() {
                httpJson("POST", "/partial_screenshot", new JSONObject());
            }
        }).start();
    }

    private void triggerPreview(final String kind) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("kind", kind);
                    httpJson("POST", "/preview", req);
                } catch (Throwable ignored) {}
            }
        }).start();
    }

    private static JSONObject httpJson(String method, String path, JSONObject body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE_URL + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(1500);
            c.setReadTimeout(2500);
            if (body != null) {
                c.setDoOutput(true);
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = c.getOutputStream()) { os.write(b); }
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return new JSONObject(sb.toString());
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private LinearLayout makeCard(int bg) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        l.setBackground(makeRounded(bg, dp(22), dp(1), cBorder));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        l.setLayoutParams(lp);
        return l;
    }

    private TextView makeSectionTitle(String txt) {
        TextView tv = makeText(txt, 15f, true, cText);
        tv.setPadding(0, 0, 0, dp(4));
        return tv;
    }

    private TextView makeText(String txt, float sp, boolean bold, int color) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        tv.setTextColor(color);
        return tv;
    }

    private TextView makeChip(String txt, int bg, int fg) {
        TextView tv = makeText(txt, 12f, true, fg);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        tv.setBackground(makeRounded(bg, dp(999), dp(1), cBorder));
        return tv;
    }

    private GradientDrawable makeRounded(int fill, int rPx, int strokeW, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(rPx);
        if (strokeW > 0) d.setStroke(strokeW, strokeCol);
        return d;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static int sysColor(Resources res, String name, int fallback) {
        try {
            int id = res.getIdentifier(name, "color", "android");
            if (id != 0) return res.getColor(id, null);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int withAlpha(int col, int alpha) {
        return (col & 0x00FFFFFF) | ((Math.max(0, Math.min(255, alpha))) << 24);
    }
}

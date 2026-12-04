package com.muyu.epsonl121;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Material You Control Center & Maintenance Utility for Native Epson L120 / L121 Android Driver.
 * Provides 100% of Epson L120/L121 Maintenance routines, EcoTank Monitor, Driver Preferences,
 * Color Correction, Print History, and Direct PDF/Photo Printing — zero third-party apps needed.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PICK_DOC = 4121;

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mIo = Executors.newSingleThreadExecutor();

    private DriverPrefs mPrefs;
    private EpsonUsbTransport.PrinterUsbInfo mUsbInfo;
    private int mActiveTab = 0; // 0 = Maintenance, 1 = Driver Options, 2 = Jobs & Direct Print
    private boolean mBusy = false;
    private String mBusyMessage = "";

    private LinearLayout mContentHost;
    private TextView mTvConnTitle;
    private TextView mTvConnSub;
    private TextView mTvConnBadge;
    private TextView mBtnGrantUsb;
    private TextView mTvBusyBanner;
    private TextView[] mTabBtns = new TextView[3];
    private BroadcastReceiver mUsbReceiver;

    // Monet-like theme palette
    private int cBg, cCard, cRow, cTxt, cSub, cAcc, cAccSoft, cOnAcc, cBorder;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPrefs = DriverPrefs.load(this);
        initPalette();
        buildShellUi();
        registerUsbReceiver();
        probeUsbAsync(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        mPrefs = DriverPrefs.load(this);
        probeUsbAsync(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mUsbReceiver != null) {
            try { unregisterReceiver(mUsbReceiver); } catch (Throwable ignored) {}
            mUsbReceiver = null;
        }
    }

    private void initPalette() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        cBg = dark ? 0xFF0D0F12 : 0xFFF3F6FB;
        cCard = dark ? 0xFF171A20 : 0xFFFFFFFF;
        cRow = dark ? 0xFF21252D : 0xFFEFF3FA;
        cTxt = dark ? 0xFFF3F5F8 : 0xFF121417;
        cSub = dark ? 0xFFA2ABB8 : 0xFF5A6472;
        cAcc = sysColor("system_accent1_200", dark ? 0xFFA8C7FA : 0xFF1B6EF3);
        if (!dark) cAcc = sysColor("system_accent1_600", 0xFF1B6EF3);
        cAccSoft = dark ? 0xFF24344D : 0xFFDCE8FC;
        cOnAcc = dark ? 0xFF062E6F : Color.WHITE;
        cBorder = dark ? 0x33FFFFFF : 0x1A000000;
    }

    private int sysColor(String name, int fallback) {
        try {
            int id = getResources().getIdentifier(name, "color", "android");
            if (id != 0) return getResources().getColor(id, null);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private void registerUsbReceiver() {
        mUsbReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String act = intent.getAction();
                if (EpsonUsbTransport.ACTION_USB_PERMISSION.equals(act)) {
                    boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    Toast.makeText(MainActivity.this,
                            granted ? "USB permission granted for Epson L120/L121" : "USB permission denied",
                            Toast.LENGTH_SHORT).show();
                }
                probeUsbAsync(true);
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(EpsonUsbTransport.ACTION_USB_PERMISSION);
        EpsonUsbTransport.registerUsbReceiverCompat(this, mUsbReceiver, f);
    }

    private void buildShellUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(cBg);
        sv.setFitsSystemWindows(true);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setGravity(Gravity.CENTER_HORIZONTAL);
        outer.setPadding(dp(18), dp(22), dp(18), dp(36));
        sv.addView(outer);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int maxW = Math.min(getResources().getDisplayMetrics().widthPixels - dp(36), dp(780));
        outer.addView(col, new LinearLayout.LayoutParams(maxW, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Header Row
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView tvApp = new TextView(this);
        tvApp.setText("Epson L120 / L121 Native Driver");
        tvApp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f);
        tvApp.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvApp.setTextColor(cTxt);
        titleCol.addView(tvApp);

        TextView tvSub = new TextView(this);
        tvSub.setText("Native Android PrintService • Direct USB OTG ESC/P2 • Full Maintenance");
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvSub.setTextColor(cSub);
        titleCol.addView(tvSub);
        hdr.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mTvConnBadge = new TextView(this);
        mTvConnBadge.setText("Checking USB...");
        mTvConnBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mTvConnBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mTvConnBadge.setPadding(dp(12), dp(6), dp(12), dp(6));
        hdr.addView(mTvConnBadge);
        col.addView(hdr);

        // Printer Status Card
        LinearLayout statusCard = makeCard();
        ((LinearLayout.LayoutParams) statusCard.getLayoutParams()).topMargin = dp(14);
        col.addView(statusCard);

        mTvConnTitle = new TextView(this);
        mTvConnTitle.setText("Scanning USB OTG...");
        mTvConnTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        mTvConnTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mTvConnTitle.setTextColor(cTxt);
        statusCard.addView(mTvConnTitle);

        mTvConnSub = new TextView(this);
        mTvConnSub.setText("Plug in Epson L120 / L121 via USB-C OTG adapter");
        mTvConnSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mTvConnSub.setTextColor(cSub);
        mTvConnSub.setPadding(0, dp(3), 0, dp(10));
        statusCard.addView(mTvConnSub);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView btnQuery = makePillBtn("Query Status", cAccSoft, cTxt);
        btnQuery.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { probeUsbAsync(true); }
        });
        btnRow.addView(btnQuery);

        mBtnGrantUsb = makePillBtn("Grant USB Permission", cAcc, cOnAcc);
        ((LinearLayout.LayoutParams) mBtnGrantUsb.getLayoutParams()).leftMargin = dp(8);
        mBtnGrantUsb.setVisibility(View.GONE);
        mBtnGrantUsb.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                UsbDevice d = EpsonUsbTransport.findEpsonPrinter(MainActivity.this);
                if (d != null) EpsonUsbTransport.requestPermission(MainActivity.this, d);
                else Toast.makeText(MainActivity.this, "No Epson USB printer detected", Toast.LENGTH_SHORT).show();
            }
        });
        btnRow.addView(mBtnGrantUsb);

        TextView btnAndroidPrint = makePillBtn("Android Print Settings", cRow, cTxt);
        ((LinearLayout.LayoutParams) btnAndroidPrint.getLayoutParams()).leftMargin = dp(8);
        btnAndroidPrint.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_PRINT_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Open Settings → Connected devices → Printing", Toast.LENGTH_SHORT).show();
                }
            }
        });
        btnRow.addView(btnAndroidPrint);
        statusCard.addView(btnRow);

        // Busy status banner (hidden unless executing command/print)
        mTvBusyBanner = new TextView(this);
        mTvBusyBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mTvBusyBanner.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        mTvBusyBanner.setTextColor(cOnAcc);
        mTvBusyBanner.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(cAcc);
        bBg.setCornerRadius(dp(14));
        mTvBusyBanner.setBackground(bBg);
        mTvBusyBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams busyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        busyLp.topMargin = dp(10);
        col.addView(mTvBusyBanner, busyLp);

        // 3-Tab Segmented Bar
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable tabBg = new GradientDrawable();
        tabBg.setColor(cCard);
        tabBg.setCornerRadius(dp(22));
        tabBg.setStroke(dp(1), cBorder);
        tabs.setBackground(tabBg);
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = dp(14);
        col.addView(tabs, tLp);

        String[] tabNames = new String[]{"Maintenance & Utility", "Print Preferences", "Direct Print & Jobs"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(tabNames[i]);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(8), dp(11), dp(8), dp(11));
            tv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    mActiveTab = idx;
                    styleTabs();
                    rebuildTabContent();
                }
            });
            mTabBtns[i] = tv;
            tabs.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }

        mContentHost = new LinearLayout(this);
        mContentHost.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chLp.topMargin = dp(14);
        col.addView(mContentHost, chLp);

        styleTabs();
        rebuildTabContent();
        setContentView(sv);
    }

    private void styleTabs() {
        for (int i = 0; i < 3; i++) {
            boolean sel = (i == mActiveTab);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(sel ? cAcc : Color.TRANSPARENT);
            gd.setCornerRadius(dp(18));
            mTabBtns[i].setBackground(gd);
            mTabBtns[i].setTextColor(sel ? cOnAcc : cSub);
        }
    }

    private void setBusy(final boolean busy, final String msg) {
        mMain.post(new Runnable() {
            @Override
            public void run() {
                mBusy = busy;
                mBusyMessage = msg != null ? msg : "";
                if (busy) {
                    mTvBusyBanner.setText("⏳ " + mBusyMessage);
                    mTvBusyBanner.setVisibility(View.VISIBLE);
                } else {
                    mTvBusyBanner.setVisibility(View.GONE);
                }
            }
        });
    }

    private void probeUsbAsync(final boolean queryRemote) {
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                final EpsonUsbTransport.PrinterUsbInfo info =
                        EpsonUsbTransport.probePrinter(MainActivity.this, queryRemote);
                mUsbInfo = info;
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        updateConnectionHeader(info);
                    }
                });
            }
        });
    }

    private void updateConnectionHeader(EpsonUsbTransport.PrinterUsbInfo info) {
        if (info == null || info.device == null) {
            mTvConnTitle.setText("Epson L120 / L121 Not Connected");
            mTvConnSub.setText("Connect printer via USB-C OTG • Native PrintService is registered & ready");
            mBtnGrantUsb.setVisibility(View.GONE);
            styleBadge(mTvConnBadge, "○ USB Disconnected", cRow, cSub);
            return;
        }
        String ids = String.format(Locale.US, "VID:%04X PID:%04X", info.vid, info.pid);
        mTvConnTitle.setText(info.displayName + "  (" + ids + ")");
        String detail = info.statusSummary;
        if (info.ieee1284Id != null && !info.ieee1284Id.isEmpty()) {
            detail += "\nIEEE-1284: " + info.ieee1284Id;
        }
        mTvConnSub.setText(detail);
        mBtnGrantUsb.setVisibility(info.hasPermission ? View.GONE : View.VISIBLE);
        if (info.hasPermission && !info.paperOut && info.noError) {
            styleBadge(mTvConnBadge, "● Ready (USB OTG)", 0xFF1B3B2B, 0xFF34D399);
        } else if (!info.hasPermission) {
            styleBadge(mTvConnBadge, "● Needs Permission", 0xFF3D2E14, 0xFFFBBF24);
        } else {
            styleBadge(mTvConnBadge, "● Check Printer", 0xFF3D1A1E, 0xFFF87171);
        }
    }

    private void rebuildTabContent() {
        mContentHost.removeAllViews();
        if (mActiveTab == 0) buildMaintenanceTab();
        else if (mActiveTab == 1) buildPreferencesTab();
        else buildJobsTab();
    }

    // =========================================================================
    // TAB 1: FULL EPSON L120 / L121 MAINTENANCE & ECOTANK MONITOR
    // =========================================================================

    private void buildMaintenanceTab() {
        // 1. EcoTank Ink Monitor Card
        LinearLayout tankCard = makeCard();
        mContentHost.addView(tankCard);

        LinearLayout tankHdr = new LinearLayout(this);
        tankHdr.setOrientation(LinearLayout.HORIZONTAL);
        tankHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView tvT = makeSectionTitle("EcoTank Ink Status & Counter");
        tankHdr.addView(tvT, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView tvPages = new TextView(this);
        tvPages.setText("Total Printed: " + mPrefs.totalPages + " pages");
        tvPages.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvPages.setTextColor(cAcc);
        tvPages.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tankHdr.addView(tvPages);
        tankCard.addView(tankHdr);

        TextView tvTankNote = new TextView(this);
        tvTankNote.setText("L120/L121 uses chip-less EcoTank bottles (664 Black / Cyan / Magenta / Yellow). Track levels or reset after refilling:");
        tvTankNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvTankNote.setTextColor(cSub);
        tvTankNote.setPadding(0, dp(3), 0, dp(10));
        tankCard.addView(tvTankNote);

        LinearLayout bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        bars.addView(makeInkTankTile("Black (664)", 0xFF22252A, mPrefs.inkK), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bars.addView(makeInkTankTile("Cyan (664)", 0xFF06B6D4, mPrefs.inkC), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bars.addView(makeInkTankTile("Magenta", 0xFFEC4899, mPrefs.inkM), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bars.addView(makeInkTankTile("Yellow", 0xFFEAB308, mPrefs.inkY), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tankCard.addView(bars);

        TextView btnRefill = makePillBtn("Mark Tanks Refilled (100%)", cRow, cTxt);
        ((LinearLayout.LayoutParams) btnRefill.getLayoutParams()).topMargin = dp(10);
        btnRefill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mPrefs.resetEcoTankRefill();
                mPrefs.save(MainActivity.this);
                Toast.makeText(MainActivity.this, "EcoTank levels reset to 100%", Toast.LENGTH_SHORT).show();
                rebuildTabContent();
            }
        });
        tankCard.addView(btnRefill);

        // 2. Hardware Printhead Maintenance Card
        LinearLayout mCard = makeCard();
        ((LinearLayout.LayoutParams) mCard.getLayoutParams()).topMargin = dp(12);
        mContentHost.addView(mCard);

        mCard.addView(makeSectionTitle("Printhead Maintenance (Hardware ESC/P2 REMOTE1)"));
        TextView mDesc = new TextView(this);
        mDesc.setText("All official Epson L120/L121 hardware service commands sent directly via USB OTG");
        mDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mDesc.setTextColor(cSub);
        mDesc.setPadding(0, dp(2), 0, dp(8));
        mCard.addView(mDesc);

        addMaintenanceRow(mCard, "Nozzle Check",
                "Prints authentic firmware nozzle check pattern to inspect clogged K/C/M/Y nozzles",
                "Run Check", false, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        sendRawCommandAsync("Nozzle Check", EpsonMaintenanceProtocol.buildNozzleCheck());
                    }
                });

        addMaintenanceRow(mCard, "Head Cleaning (Standard)",
                "Cleans all printhead nozzles (Black + Cyan + Magenta + Yellow) — takes ~90 seconds",
                "Clean Head", false, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        showHeadCleaningPicker();
                    }
                });

        addMaintenanceRow(mCard, "Power Ink Flushing",
                "Heavy high-pressure flush to remove air bubbles from EcoTank tubes (uses more ink; wait 12h between flushes)",
                "Power Flush", true, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        confirmPowerFlush();
                    }
                });

        addMaintenanceRow(mCard, "Print Head Alignment (4-Pass Wizard)",
                "Prints L120/L121 4-pass × 15-block alignment sheet, applies DA calibration & saves SV to printer EEPROM",
                "Align Head", false, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openAlignmentWizard();
                    }
                });

        addMaintenanceRow(mCard, "Print Full-Color CMYK Driver Test Page",
                "Tests native ESC/P2 raster output, variable droplets, gradients, and K/C/M/Y head offset registration",
                "Print Test", false, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        printTestPageAsync();
                    }
                });

        addMaintenanceRow(mCard, "Paper Eject / Form Feed",
                "Feeds & ejects paper currently loaded in the printer path",
                "Eject Sheet", false, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        sendRawCommandAsync("Paper Eject", EpsonMaintenanceProtocol.buildPaperEject());
                    }
                });

        addMaintenanceRow(mCard, "USB Soft Reset & Cancel Active Job",
                "Sends USB Printer Class SOFT_RESET + ESC/P2 abort to clear stuck print queue",
                "Soft Reset", true, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        softResetAsync();
                    }
                });
    }

    private View makeInkTankTile(String label, int color, int pct) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cRow);
        bg.setCornerRadius(dp(14));
        box.setBackground(bg);
        box.setPadding(dp(8), dp(10), dp(8), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(4), 0, dp(4), 0);
        box.setLayoutParams(lp);

        View dot = new View(this);
        GradientDrawable dBg = new GradientDrawable();
        dBg.setShape(GradientDrawable.OVAL);
        dBg.setColor(color);
        dBg.setStroke(dp(1.5f), 0x55FFFFFF);
        dot.setBackground(dBg);
        box.addView(dot, new LinearLayout.LayoutParams(dp(22), dp(22)));

        TextView tvPct = new TextView(this);
        tvPct.setText(pct + "%");
        tvPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tvPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvPct.setTextColor(cTxt);
        tvPct.setPadding(0, dp(5), 0, dp(1));
        box.addView(tvPct);

        TextView tvName = new TextView(this);
        tvName.setText(label);
        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tvName.setTextColor(cSub);
        tvName.setSingleLine(true);
        box.addView(tvName);
        return box;
    }

    private void addMaintenanceRow(LinearLayout parent, String title, String desc,
                                   String btnLabel, boolean warn, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable rBg = new GradientDrawable();
        rBg.setColor(cRow);
        rBg.setCornerRadius(dp(16));
        row.setBackground(rBg);
        row.setPadding(dp(14), dp(11), dp(12), dp(11));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(8);
        row.setLayoutParams(rLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tvT = new TextView(this);
        tvT.setText(title);
        tvT.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tvT.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tvT.setTextColor(cTxt);
        col.addView(tvT);

        TextView tvD = new TextView(this);
        tvD.setText(desc);
        tvD.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tvD.setTextColor(cSub);
        col.addView(tvD);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btn = makePillBtn(btnLabel, warn ? 0xFF4A2024 : cAcc, warn ? 0xFFFCA5A5 : cOnAcc);
        ((LinearLayout.LayoutParams) btn.getLayoutParams()).leftMargin = dp(10);
        btn.setOnClickListener(onClick);
        row.addView(btn);
        parent.addView(row);
    }

    private void showHeadCleaningPicker() {
        String[] opts = new String[]{
                "Standard Cleaning — All Colors (Recommended)",
                "Black Nozzles Only (CH 01)",
                "Color Nozzles Only (CH 02)",
                "Deep Cleaning — Intensive (CH 03)"
        };
        final int[] codes = new int[]{
                EpsonMaintenanceProtocol.CLEAN_STANDARD_ALL,
                EpsonMaintenanceProtocol.CLEAN_BLACK_ONLY,
                EpsonMaintenanceProtocol.CLEAN_COLOR_ONLY,
                EpsonMaintenanceProtocol.CLEAN_DEEP_ALL
        };
        new AlertDialog.Builder(this)
                .setTitle("Select Head Cleaning Mode")
                .setItems(opts, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        sendRawCommandAsync("Head Cleaning", EpsonMaintenanceProtocol.buildHeadCleaning(codes[which]));
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmPowerFlush() {
        new AlertDialog.Builder(this)
                .setTitle("Power Ink Flushing (EcoTank L120/L121)")
                .setMessage("Power Ink Flushing consumes significant ink to purge air bubbles from the ink delivery tubes. Ensure all 4 EcoTank bottles are at least 1/3 full. Proceed?")
                .setPositiveButton("Start Power Flush", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        sendRawCommandAsync("Power Ink Flushing",
                                EpsonMaintenanceProtocol.buildHeadCleaning(EpsonMaintenanceProtocol.CLEAN_POWER_FLUSH));
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openAlignmentWizard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(8));

        TextView info = new TextView(this);
        info.setText("Step 1: Load A4 plain paper & tap 'Print Pattern Sheet'.\nStep 2: Pick the cleanest, least-striped block (#1–#15) for each of the 4 passes, then tap 'Apply & Save EEPROM'.");
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        info.setPadding(0, 0, 0, dp(10));
        box.addView(info);

        String[] choices = new String[15];
        for (int i = 0; i < 15; i++) choices[i] = "Pattern #" + (i + 1) + (i == 7 ? " (Center)" : "");
        final Spinner[] spinners = new Spinner[4];
        for (int p = 0; p < 4; p++) {
            LinearLayout r = new LinearLayout(this);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            TextView tv = new TextView(this);
            tv.setText("Pass #" + (p + 1) + ":");
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            r.addView(tv, new LinearLayout.LayoutParams(dp(74), ViewGroup.LayoutParams.WRAP_CONTENT));
            Spinner sp = new Spinner(this);
            sp.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, choices));
            sp.setSelection(7);
            spinners[p] = sp;
            r.addView(sp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            box.addView(r);
        }

        new AlertDialog.Builder(this)
                .setTitle("Print Head Alignment (L120/L121)")
                .setView(box)
                .setNeutralButton("1. Print Pattern Sheet", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        sendRawCommandAsync("Alignment Pattern Sheet", EpsonMaintenanceProtocol.buildAlignmentPattern());
                    }
                })
                .setPositiveButton("2. Apply & Save EEPROM", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        int[] vals = new int[4];
                        for (int i = 0; i < 4; i++) vals[i] = spinners[i].getSelectedItemPosition() + 1;
                        sendRawCommandAsync("Save Printhead Alignment (DA+SV)",
                                EpsonMaintenanceProtocol.buildAlignmentApplyAndSave(vals, true));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    // =========================================================================
    // TAB 2: DRIVER PREFERENCES & COLOR CORRECTION
    // =========================================================================

    private void buildPreferencesTab() {
        LinearLayout card = makeCard();
        mContentHost.addView(card);
        card.addView(makeSectionTitle("Default Print Settings (Main Tab)"));

        addSpinnerRow(card, "Paper Size", DriverPrefs.PAPER_LABELS, mPrefs.paperIndex, new OnIdx() {
            @Override public void onIdx(int i) { mPrefs.paperIndex = i; mPrefs.save(MainActivity.this); }
        });
        addSpinnerRow(card, "Paper / Media Type (Epson Feed Profile)", DriverPrefs.MEDIA_LABELS, mPrefs.mediaIndex, new OnIdx() {
            @Override public void onIdx(int i) { mPrefs.mediaIndex = i; mPrefs.save(MainActivity.this); }
        });
        addSpinnerRow(card, "Print Quality / Resolution", DriverPrefs.QUALITY_LABELS, mPrefs.quality, new OnIdx() {
            @Override public void onIdx(int i) { mPrefs.quality = i; mPrefs.save(MainActivity.this); }
        });

        addSwitchRow(card, "Grayscale (Black Ink Only)", "Uses 180-nozzle fast black head only",
                mPrefs.grayscale, new OnBool() { @Override public void onBool(boolean b) { mPrefs.grayscale = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "High Speed (Bidirectional Printing)", "Prints in both carriage directions for faster output",
                mPrefs.highSpeedBidir, new OnBool() { @Override public void onBool(boolean b) { mPrefs.highSpeedBidir = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "Quiet Mode", "Reduces carriage noise & switches to unidirectional feed",
                mPrefs.quietMode, new OnBool() { @Override public void onBool(boolean b) { mPrefs.quietMode = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "Borderless Printing", "Expands margins edge-to-edge (Photo / Flyer)",
                mPrefs.borderless, new OnBool() { @Override public void onBool(boolean b) { mPrefs.borderless = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "Mirror Image (Flip Horizontal)", "Ideal for heat-transfer / sublimation paper",
                mPrefs.mirrorImage, new OnBool() { @Override public void onBool(boolean b) { mPrefs.mirrorImage = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "Reverse Page Order", "Prints last page first so multi-page stacks come out in order",
                mPrefs.reverseOrder, new OnBool() { @Override public void onBool(boolean b) { mPrefs.reverseOrder = b; mPrefs.save(MainActivity.this); } });
        addSwitchRow(card, "Fit to Printable Area", "Automatically scales pages to prevent clipping",
                mPrefs.fitToPage, new OnBool() { @Override public void onBool(boolean b) { mPrefs.fitToPage = b; mPrefs.save(MainActivity.this); } });

        // Color Correction Card
        LinearLayout ccCard = makeCard();
        ((LinearLayout.LayoutParams) ccCard.getLayoutParams()).topMargin = dp(12);
        mContentHost.addView(ccCard);

        LinearLayout ccHdr = new LinearLayout(this);
        ccHdr.setOrientation(LinearLayout.HORIZONTAL);
        ccHdr.setGravity(Gravity.CENTER_VERTICAL);
        ccHdr.addView(makeSectionTitle("Color Correction (More Options)"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btnReset = makePillBtn("Reset", cRow, cTxt);
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                mPrefs.resetColorAdjustments();
                mPrefs.save(MainActivity.this);
                rebuildTabContent();
            }
        });
        ccHdr.addView(btnReset);
        ccCard.addView(ccHdr);

        addColorSlider(ccCard, "Ink Density (Ketebalan Tinta %)", mPrefs.inkDensity, 40, new OnIdx() { @Override public void onIdx(int v) { mPrefs.inkDensity = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Brightness", mPrefs.brightness, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.brightness = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Contrast", mPrefs.contrast, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.contrast = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Saturation", mPrefs.saturation, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.saturation = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Cyan Balance", mPrefs.cyanAdj, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.cyanAdj = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Magenta Balance", mPrefs.magentaAdj, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.magentaAdj = v; mPrefs.save(MainActivity.this); } });
        addColorSlider(ccCard, "Yellow Balance", mPrefs.yellowAdj, 25, new OnIdx() { @Override public void onIdx(int v) { mPrefs.yellowAdj = v; mPrefs.save(MainActivity.this); } });
    }

    // =========================================================================
    // TAB 3: DIRECT PDF / PHOTO PRINT & PRINT HISTORY
    // =========================================================================

    private void buildJobsTab() {
        LinearLayout directCard = makeCard();
        mContentHost.addView(directCard);
        directCard.addView(makeSectionTitle("Direct USB Print (PDF / Photo)"));
        TextView dSub = new TextView(this);
        dSub.setText("You can print natively from ANY Android app (Chrome, Docs, Gallery, Word → Print → Epson L120 / L121), or pick a PDF/Image here to print immediately:");
        dSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        dSub.setTextColor(cSub);
        dSub.setPadding(0, dp(3), 0, dp(10));
        directCard.addView(dSub);

        TextView btnPick = makePillBtn("Pick PDF or Photo & Print Now", cAcc, cOnAcc);
        btnPick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "image/*"});
                startActivityForResult(i, REQ_PICK_DOC);
            }
        });
        directCard.addView(btnPick);

        // History Card
        LinearLayout hCard = makeCard();
        ((LinearLayout.LayoutParams) hCard.getLayoutParams()).topMargin = dp(12);
        mContentHost.addView(hCard);

        LinearLayout hHdr = new LinearLayout(this);
        hHdr.setOrientation(LinearLayout.HORIZONTAL);
        hHdr.setGravity(Gravity.CENTER_VERTICAL);
        hHdr.addView(makeSectionTitle("Print Job History"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btnClr = makePillBtn("Clear", cRow, cTxt);
        btnClr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                DriverPrefs.clearJobHistory(MainActivity.this);
                rebuildTabContent();
            }
        });
        hHdr.addView(btnClr);
        hCard.addView(hHdr);

        JSONArray arr = DriverPrefs.loadJobHistory(this);
        if (arr.length() == 0) {
            TextView tvE = new TextView(this);
            tvE.setText("No print jobs recorded yet.");
            tvE.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tvE.setTextColor(cSub);
            tvE.setPadding(0, dp(10), 0, dp(4));
            hCard.addView(tvE);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(cRow);
            rBg.setCornerRadius(dp(14));
            row.setBackground(rBg);
            row.setPadding(dp(12), dp(9), dp(12), dp(9));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = dp(7);
            row.setLayoutParams(rLp);

            boolean ok = o.optBoolean("ok", false);
            TextView t1 = new TextView(this);
            t1.setText((ok ? "✓ " : "✕ ") + o.optString("name", "Document") + "  •  " + o.optString("time", ""));
            t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            t1.setTextColor(ok ? cTxt : 0xFFF87171);
            row.addView(t1);

            long kb = o.optLong("bytes", 0L) / 1024L;
            TextView t2 = new TextView(this);
            t2.setText(o.optInt("pages", 0) + " page(s) • " + o.optString("summary", "")
                    + " • " + kb + " KB • " + o.optString("note", ""));
            t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            t2.setTextColor(cSub);
            row.addView(t2);
            hCard.addView(row);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_DOC && resultCode == RESULT_OK && data != null && data.getData() != null) {
            printDocumentUriAsync(data.getData());
        }
    }

    // =========================================================================
    // ASYNC USB HARDWARE EXECUTION
    // =========================================================================

    private void sendRawCommandAsync(final String label, final byte[] payload) {
        if (mBusy) {
            Toast.makeText(this, "Printer busy: " + mBusyMessage, Toast.LENGTH_SHORT).show();
            return;
        }
        setBusy(true, "Sending " + label + " to Epson L120/L121...");
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                try (EpsonUsbTransport.Session usb = EpsonUsbTransport.openSession(MainActivity.this)) {
                    usb.writeAll(payload, null);
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, label + " sent successfully!", Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, label + " failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    setBusy(false, "");
                }
            }
        });
    }

    private void softResetAsync() {
        setBusy(true, "Sending USB Soft Reset...");
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                try (EpsonUsbTransport.Session usb = EpsonUsbTransport.openSession(MainActivity.this)) {
                    usb.softReset();
                    usb.writeAll(EpsonMaintenanceProtocol.buildJobAbort(), null);
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "USB Soft Reset & Job Abort completed", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final Throwable t) {
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Reset failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    setBusy(false, "");
                }
            }
        });
    }

    private void printTestPageAsync() {
        if (mBusy) return;
        setBusy(true, "Rendering & printing CMYK Driver Test Page...");
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                final DriverPrefs p = DriverPrefs.load(MainActivity.this);
                int pw = DriverPrefs.PAPER_W_MILS[p.paperIndex];
                int ph = DriverPrefs.PAPER_H_MILS[p.paperIndex];
                int marginPts = p.borderless ? 0 : 9;
                // Render test page at crisp 360 DPI; streaming engine handles up to 1440x720 with <9 MB RAM
                int bmpW = Math.max(8, ((pw * 72 / 1000) - 2 * marginPts) * 360 / 72);
                int bmpH = Math.max(8, ((ph * 72 / 1000) - 2 * marginPts) * 360 / 72);
                Bitmap bmp = null;
                try (final EpsonUsbTransport.Session usb = EpsonUsbTransport.openSession(MainActivity.this)) {
                    bmp = EpsonMaintenanceProtocol.renderDriverTestPage(bmpW, bmpH, p);
                    Escp2L120Engine.OutputSink sink = new Escp2L120Engine.OutputSink() {
                        @Override public void write(byte[] d, int o, int l) throws IOException {
                            usb.write(d, o, l, null);
                        }
                    };
                    Escp2L120Engine.startJob(sink, p);
                    Escp2L120Engine.printPage(bmp, pw, ph, false, p, sink, new AtomicBoolean(false), null);
                    Escp2L120Engine.endJob(sink);
                    p.recordPrintedPages(1);
                    p.save(MainActivity.this);
                    DriverPrefs.recordJobHistory(MainActivity.this, "CMYK Driver Test Page", 1,
                            DriverPrefs.MEDIA_LABELS[p.mediaIndex], usb.getBytesSent(), true, "Completed");
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Test page printed!", Toast.LENGTH_LONG).show();
                            rebuildTabContent();
                        }
                    });
                } catch (final Throwable t) {
                    DriverPrefs.recordJobHistory(MainActivity.this, "CMYK Driver Test Page", 0,
                            DriverPrefs.MEDIA_LABELS[p.mediaIndex], 0L, false, t.getMessage());
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Test page failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    if (bmp != null) bmp.recycle();
                    setBusy(false, "");
                }
            }
        });
    }

    private void printDocumentUriAsync(final Uri uri) {
        if (mBusy) return;
        setBusy(true, "Preparing document for Epson L120/L121...");
        mIo.execute(new Runnable() {
            @Override
            public void run() {
                final DriverPrefs p = DriverPrefs.load(MainActivity.this);
                int pw = DriverPrefs.PAPER_W_MILS[p.paperIndex];
                int ph = DriverPrefs.PAPER_H_MILS[p.paperIndex];
                String mime = getContentResolver().getType(uri);
                int pages = 0;
                File tmpPdf = null;

                try (final EpsonUsbTransport.Session usb = EpsonUsbTransport.openSession(MainActivity.this)) {
                    Escp2L120Engine.OutputSink sink = new Escp2L120Engine.OutputSink() {
                        @Override public void write(byte[] d, int o, int l) throws IOException {
                            usb.write(d, o, l, null);
                        }
                    };
                    Escp2L120Engine.startJob(sink, p);

                    if (mime != null && mime.contains("pdf")) {
                        // Copy content URI to a seekable local temp file so PdfRenderer works on ALL providers (Drive, ZArchiver, etc.)
                        tmpPdf = File.createTempFile("epson_direct_", ".pdf", getCacheDir());
                        InputStream pdfIn = getContentResolver().openInputStream(uri);
                        if (pdfIn == null) throw new IOException("Cannot open PDF");
                        FileOutputStream pdfOut = new FileOutputStream(tmpPdf);
                        try {
                            byte[] buf = new byte[32768];
                            int n;
                            while ((n = pdfIn.read(buf)) > 0) pdfOut.write(buf, 0, n);
                            pdfOut.flush();
                        } finally {
                            try { pdfOut.close(); } catch (Throwable ignored) {}
                            try { pdfIn.close(); } catch (Throwable ignored) {}
                        }
                        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(tmpPdf, ParcelFileDescriptor.MODE_READ_ONLY);
                        PdfRenderer renderer = new PdfRenderer(pfd);
                        try {
                            int cnt = renderer.getPageCount();
                            for (int i = 0; i < cnt; i++) {
                                final int pn = i + 1;
                                setBusy(true, "Printing PDF page " + pn + " of " + cnt + "...");
                                PdfRenderer.Page pg = renderer.openPage(p.reverseOrder ? (cnt - 1 - i) : i);
                                Bitmap bmp = null;
                                boolean rot = false;
                                try {
                                    rot = (pg.getWidth() > pg.getHeight());
                                    bmp = Escp2L120Engine.renderPdfPageSafe(pg, pw, ph, p);
                                } finally {
                                    pg.close();
                                }
                                try {
                                    Escp2L120Engine.printPage(bmp, pw, ph, rot, p, sink, null, null);
                                    pages++;
                                } finally {
                                    if (bmp != null) bmp.recycle();
                                }
                            }
                        } finally {
                            renderer.close();
                            pfd.close();
                        }
                    } else {
                        // Safe bounds-checked decode so giant 50MP camera JPEGs never OOM
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        InputStream probeIs = getContentResolver().openInputStream(uri);
                        if (probeIs == null) throw new IOException("Cannot open image");
                        BitmapFactory.decodeStream(probeIs, null, bounds);
                        probeIs.close();
                        int sample = 1;
                        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
                        while (maxDim / sample > 4500) sample *= 2;
                        BitmapFactory.Options decOpts = new BitmapFactory.Options();
                        decOpts.inSampleSize = sample;
                        InputStream is = getContentResolver().openInputStream(uri);
                        if (is == null) throw new IOException("Cannot open image");
                        Bitmap bmp = BitmapFactory.decodeStream(is, null, decOpts);
                        is.close();
                        if (bmp == null) throw new IOException("Unsupported image format");
                        try {
                            setBusy(true, "Printing photo over USB OTG...");
                            Escp2L120Engine.printPage(bmp, pw, ph, bmp.getWidth() > bmp.getHeight(), p, sink, null, null);
                            pages = 1;
                        } finally {
                            bmp.recycle();
                        }
                    }

                    Escp2L120Engine.endJob(sink);
                    p.recordPrintedPages(pages);
                    p.save(MainActivity.this);
                    DriverPrefs.recordJobHistory(MainActivity.this, "Direct USB Print", pages,
                            DriverPrefs.MEDIA_LABELS[p.mediaIndex], usb.getBytesSent(), true, "Completed");
                    final int printed = pages;
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Printed " + printed + " page(s)!", Toast.LENGTH_LONG).show();
                            rebuildTabContent();
                        }
                    });
                } catch (final Throwable t) {
                    DriverPrefs.recordJobHistory(MainActivity.this, "Direct USB Print", pages,
                            DriverPrefs.MEDIA_LABELS[p.mediaIndex], 0L, false, t.getMessage());
                    mMain.post(new Runnable() {
                        @Override public void run() {
                            Toast.makeText(MainActivity.this, "Print failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    });
                } finally {
                    if (tmpPdf != null) try { tmpPdf.delete(); } catch (Throwable ignored) {}
                    setBusy(false, "");
                }
            }
        });
    }

    // =========================================================================
    // UI HELPERS
    // =========================================================================

    private interface OnIdx { void onIdx(int idx); }
    private interface OnBool { void onBool(boolean val); }

    private LinearLayout makeCard() {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(cCard);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), cBorder);
        ll.setBackground(bg);
        ll.setPadding(dp(16), dp(14), dp(16), dp(14));
        ll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return ll;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(cTxt);
        return tv;
    }

    private TextView makePillBtn(String text, int bgColor, int fgColor) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(fgColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(dp(18));
        tv.setBackground(gd);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private void styleBadge(TextView tv, String text, int bg, int fg) {
        tv.setText(text);
        tv.setTextColor(fg);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(dp(16));
        tv.setBackground(gd);
    }

    private void addSpinnerRow(LinearLayout parent, String label, String[] items, int sel, final OnIdx cb) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setTextColor(cSub);
        tv.setPadding(0, dp(10), 0, dp(2));
        parent.addView(tv);

        Spinner sp = new Spinner(this);
        sp.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items));
        sp.setSelection(sel);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { cb.onIdx(pos); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        parent.addView(sp);
    }

    private void addSwitchRow(LinearLayout parent, String title, String sub, boolean init, final OnBool cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t1 = new TextView(this);
        t1.setText(title);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t1.setTextColor(cTxt);
        col.addView(t1);
        TextView t2 = new TextView(this);
        t2.setText(sub);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        t2.setTextColor(cSub);
        col.addView(t2);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(init);
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean isChecked) { cb.onBool(isChecked); }
        });
        row.addView(sw);
        parent.addView(row);
    }

    private void addColorSlider(LinearLayout parent, String label, int initVal, final int halfRange, final OnIdx cb) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setPadding(0, dp(8), 0, 0);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTextColor(cTxt);
        top.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView vTv = new TextView(this);
        vTv.setText((initVal > 0 ? "+" : "") + initVal);
        vTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        vTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        vTv.setTextColor(cAcc);
        top.addView(vTv);
        parent.addView(top);

        SeekBar sb = new SeekBar(this);
        sb.setMax(halfRange * 2);
        sb.setProgress(Math.max(0, Math.min(halfRange * 2, initVal + halfRange)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = p - halfRange;
                vTv.setText((v > 0 ? "+" : "") + v);
                if (fromUser) cb.onIdx(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        parent.addView(sb);
    }

    private int dp(float d) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, d, getResources().getDisplayMetrics()));
    }
}

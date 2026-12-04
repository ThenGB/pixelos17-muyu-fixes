package com.muyu.epsonl121;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintJobInfo;
import android.printservice.PrintService;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Native Android Print Dialog "More Options" Activity (ACTION_ADVANCED_PRINT_OPTIONS).
 * Lets the user configure Epson L120/L121 Media Type, Quality, High Speed, Quiet Mode,
 * Borderless, Mirror Image, Reverse Order, and Color Correction directly inside Android's Print UI!
 */
public final class PrintOptionsActivity extends Activity {
    private DriverPrefs mPrefs;
    private PrintJobInfo mIncomingJob;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPrefs = DriverPrefs.load(this);
        mIncomingJob = getIntent() != null
                ? getIntent().getParcelableExtra(PrintService.EXTRA_PRINT_JOB_INFO)
                : null;
        buildUi();
    }

    private void buildUi() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int cBg = dark ? 0xFF0E1013 : 0xFFF4F6FA;
        int cCard = dark ? 0xFF1A1D23 : 0xFFFFFFFF;
        int cTxt = dark ? 0xFFF3F5F8 : 0xFF121417;
        int cSub = dark ? 0xFFA7B0BC : 0xFF5A6370;
        int cAcc = dark ? 0xFFA8C7FA : 0xFF1B6EF3;
        int cOnAcc = dark ? 0xFF062E6F : Color.WHITE;

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(cBg);
        sv.setFitsSystemWindows(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(28));
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("Epson L120 / L121 Print Options");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setTextColor(cTxt);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Native driver settings applied directly to this Android print job");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sub.setTextColor(cSub);
        sub.setPadding(0, dp(3), 0, dp(14));
        root.addView(sub);

        LinearLayout card = makeCard(cCard);
        root.addView(card);

        addSpinner(card, "Media Type (Feed Profile)", DriverPrefs.MEDIA_LABELS, mPrefs.mediaIndex, cTxt,
                new OnPick() { @Override public void onPick(int i) { mPrefs.mediaIndex = i; } });
        addSpinner(card, "Print Quality / DPI", DriverPrefs.QUALITY_LABELS, mPrefs.quality, cTxt,
                new OnPick() { @Override public void onPick(int i) { mPrefs.quality = i; } });

        addSwitch(card, "Grayscale (Black Ink Only)", mPrefs.grayscale, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.grayscale = on; } });
        addSwitch(card, "High Speed (Bidirectional)", mPrefs.highSpeedBidir, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.highSpeedBidir = on; } });
        addSwitch(card, "Quiet Mode (Lower Noise)", mPrefs.quietMode, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.quietMode = on; } });
        addSwitch(card, "Borderless Printing", mPrefs.borderless, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.borderless = on; } });
        addSwitch(card, "Mirror Image (Flip Horizontal)", mPrefs.mirrorImage, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.mirrorImage = on; } });
        addSwitch(card, "Reverse Page Order", mPrefs.reverseOrder, cTxt,
                new OnToggle() { @Override public void onToggle(boolean on) { mPrefs.reverseOrder = on; } });

        LinearLayout colorCard = makeCard(cCard);
        ((LinearLayout.LayoutParams) colorCard.getLayoutParams()).topMargin = dp(12);
        root.addView(colorCard);

        TextView cTitle = new TextView(this);
        cTitle.setText("Color Correction");
        cTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        cTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        cTitle.setTextColor(cTxt);
        cTitle.setPadding(0, 0, 0, dp(6));
        colorCard.addView(cTitle);

        addAdjSlider(colorCard, "Ink Density (Ketebalan Tinta %)", mPrefs.inkDensity, 40, cTxt, cAcc, new OnPick() { @Override public void onPick(int v) { mPrefs.inkDensity = v; } });
        addAdjSlider(colorCard, "Brightness", mPrefs.brightness, 25, cTxt, cAcc, new OnPick() { @Override public void onPick(int v) { mPrefs.brightness = v; } });
        addAdjSlider(colorCard, "Contrast", mPrefs.contrast, 25, cTxt, cAcc, new OnPick() { @Override public void onPick(int v) { mPrefs.contrast = v; } });
        addAdjSlider(colorCard, "Saturation", mPrefs.saturation, 25, cTxt, cAcc, new OnPick() { @Override public void onPick(int v) { mPrefs.saturation = v; } });

        TextView btnApply = new TextView(this);
        btnApply.setText("Apply to Print Job");
        btnApply.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        btnApply.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        btnApply.setTextColor(cOnAcc);
        btnApply.setGravity(Gravity.CENTER);
        btnApply.setPadding(dp(20), dp(14), dp(20), dp(14));
        GradientDrawable bBg = new GradientDrawable();
        bBg.setColor(cAcc);
        bBg.setCornerRadius(dp(22));
        btnApply.setBackground(bBg);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(16);
        btnApply.setLayoutParams(bLp);
        btnApply.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mPrefs.save(PrintOptionsActivity.this);
                Intent result = new Intent();
                if (mIncomingJob != null) {
                    PrintJobInfo.Builder jb = new PrintJobInfo.Builder(mIncomingJob);
                    PrintAttributes oldAttrs = mIncomingJob.getAttributes();
                    PrintAttributes.Builder ab = new PrintAttributes.Builder();
                    if (oldAttrs != null && oldAttrs.getMediaSize() != null) {
                        ab.setMediaSize(oldAttrs.getMediaSize());
                    }
                    if (oldAttrs != null && oldAttrs.getMinMargins() != null) {
                        ab.setMinMargins(oldAttrs.getMinMargins());
                    }
                    ab.setColorMode(mPrefs.grayscale
                            ? PrintAttributes.COLOR_MODE_MONOCHROME
                            : PrintAttributes.COLOR_MODE_COLOR);
                    ab.setResolution(resolutionForQuality(mPrefs.quality));
                    jb.setAttributes(ab.build());
                    jb.putAdvancedOption("muyu_opts_applied", 1);
                    jb.putAdvancedOption("muyu_quality", mPrefs.quality);
                    jb.putAdvancedOption("muyu_media", mPrefs.mediaIndex);
                    jb.putAdvancedOption("muyu_grayscale", mPrefs.grayscale ? 1 : 0);
                    jb.putAdvancedOption("muyu_density", mPrefs.inkDensity);
                    result.putExtra(PrintService.EXTRA_PRINT_JOB_INFO, jb.build());
                }
                setResult(RESULT_OK, result);
                Toast.makeText(PrintOptionsActivity.this, "Epson L121 print options applied", Toast.LENGTH_SHORT).show();
                finish();
            }
        });
        root.addView(btnApply);

        setContentView(sv);
    }

    private static PrintAttributes.Resolution resolutionForQuality(int quality) {
        switch (quality) {
            case DriverPrefs.QUAL_DRAFT:
                return new PrintAttributes.Resolution("draft_360x180", "Draft (360×180 dpi)", 360, 180);
            case DriverPrefs.QUAL_HIGH:
                return new PrintAttributes.Resolution("high_720x360", "High (720×360 dpi)", 720, 360);
            case DriverPrefs.QUAL_PHOTO:
                return new PrintAttributes.Resolution("photo_720x720", "Photo (720×720 dpi)", 720, 720);
            case DriverPrefs.QUAL_BEST_PHOTO:
                return new PrintAttributes.Resolution("best_1440x720", "Best Photo (1440×720 dpi)", 1440, 720);
            default:
                return new PrintAttributes.Resolution("std_360x360", "Standard (360×360 dpi)", 360, 360);
        }
    }

    private interface OnPick { void onPick(int val); }
    private interface OnToggle { void onToggle(boolean on); }

    private LinearLayout makeCard(int color) {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(20));
        ll.setBackground(bg);
        ll.setPadding(dp(16), dp(14), dp(16), dp(14));
        ll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return ll;
    }

    private void addSpinner(LinearLayout parent, String label, String[] items, int sel, int cTxt, final OnPick cb) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(cTxt);
        tv.setPadding(0, dp(6), 0, dp(2));
        parent.addView(tv);

        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, items);
        sp.setAdapter(ad);
        sp.setSelection(sel);
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { cb.onPick(pos); }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        parent.addView(sp);
    }

    private void addSwitch(LinearLayout parent, String label, boolean init, int cTxt, final OnToggle cb) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(7), 0, dp(7));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTextColor(cTxt);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(init);
        sw.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) { cb.onToggle(checked); }
        });
        row.addView(sw);
        parent.addView(row);
    }

    private void addAdjSlider(LinearLayout parent, final String label, int initVal, final int halfRange, int cTxt, int cAcc, final OnPick cb) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(cTxt);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        top.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView valTv = new TextView(this);
        valTv.setText((initVal > 0 ? "+" : "") + initVal);
        valTv.setTextColor(cAcc);
        valTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        top.addView(valTv);
        parent.addView(top);

        SeekBar sb = new SeekBar(this);
        sb.setMax(halfRange * 2);
        sb.setProgress(Math.max(0, Math.min(halfRange * 2, initVal + halfRange)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = p - halfRange;
                valTv.setText((v > 0 ? "+" : "") + v);
                if (fromUser) cb.onPick(v);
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

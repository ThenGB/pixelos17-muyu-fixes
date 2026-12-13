package com.muyu.wps;

import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.HashSet;
import java.lang.reflect.Constructor;
import android.os.Build;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loaded into com.google.android.apps.nexuslauncher via Zygisk.
 * Splits running WPS Office desktop windows into separate Taskbar icons by document type
 * (Writer / Spreadsheets / Presentation / PDF / Home), stacks multiple documents of the
 * same type under one icon with a stack badge, and provides a long-press floating picker
 * so the user can focus or directly maximize any window in the stack.
 */
public final class MuyuWpsLauncherHelper {
    private static final String TAG = "MuyuWpsLauncher";
    private static final String WPS_PACKAGE = "com.xiaomi.wpslauncher";
    private static final AtomicBoolean sStarted = new AtomicBoolean(false);

    private static final class WpsTaskEntry {
        final int taskId;
        final String docType;
        final String title;
        final Object groupTask;

        WpsTaskEntry(int taskId, String docType, String title, Object groupTask) {
            this.taskId = taskId;
            this.docType = docType;
            this.title = title;
            this.groupTask = groupTask;
        }
    }

    private static volatile PopupWindow sActivePicker;
    private static volatile String sLastSignature = "";
    private static volatile int sCycleIndex = 0;
    private static final ConcurrentHashMap<Integer, String[]> sLiveTaskMeta = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Bitmap> sIconBitmapCache = new ConcurrentHashMap<>();
    private static volatile int sObservedTaskbarHash = 0;
    private static volatile Handler sMainHandler;
    private static volatile boolean sPendingHierarchySync = false;
    private static volatile boolean sSuspendedAutohide = false;
    private static final int TAG_MUYU_DECOR_SIG = 0x57505344;

    private MuyuWpsLauncherHelper() {}

    public static boolean install() {
        if (!sStarted.compareAndSet(false, true)) return true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            final Application app = (Application) atCls.getMethod("currentApplication").invoke(null);
            if (app == null) {
                sStarted.set(false);
                return false;
            }
            final Handler main = new Handler(Looper.getMainLooper());
            sMainHandler = main;
            Runnable poller = new Runnable() {
                @Override
                public void run() {
                    try {
                        syncTaskbar(app);
                    } catch (Throwable e) { if (!sLoggedProbe) { sLoggedProbe = true; Log.w(TAG, "syncTaskbar err: " + e); } }
                    main.postDelayed(this, 450L);
                }
            };
            try {
                IntentFilter filter = new IntentFilter(WpsDocIcons.ACTION_DOC_TYPE_CHANGED);
                BroadcastReceiver rx = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) return;
                        int tid = intent.getIntExtra(WpsDocIcons.EXTRA_TASK_ID, -1);
                        String dt = intent.getStringExtra(WpsDocIcons.EXTRA_DOC_TYPE);
                        String title = intent.getStringExtra(WpsDocIcons.EXTRA_TITLE);
                        if (tid > 0 && dt != null && !dt.isEmpty()) {
                            String cleanTitle = (title != null && !title.isEmpty())
                                    ? title : WpsDocIcons.displayGroupName(dt);
                            String[] prev = sLiveTaskMeta.put(tid, new String[]{dt, cleanTitle});
                            if (prev == null || !dt.equals(prev[0]) || !cleanTitle.equals(prev[1])) {
                                Log.i(TAG, "Received live docType for task " + tid + ": [" + dt + "] " + cleanTitle);
                                main.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        try { syncTaskbar(app); } catch (Throwable ignored) {}
                                    }
                                });
                            }
                        }
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    Context.class.getMethod("registerReceiver", BroadcastReceiver.class, IntentFilter.class, int.class)
                            .invoke(app, rx, filter, 2);
                } else {
                    app.registerReceiver(rx, filter);
                }
            } catch (Throwable e) {
                Log.w(TAG, "Failed to register docType receiver", e);
            }
            main.postDelayed(poller, 1200L);
            Log.i(TAG, "Installed WPS multi-instance Desktop Taskbar helper");
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Failed to install MuyuWpsLauncherHelper", e);
            sStarted.set(false);
            return false;
        }
    }

    private static volatile boolean sLoggedProbe = false;

    private static void syncTaskbar(Application app) throws Exception {
        View taskbarView = findTaskbarView();
        if (taskbarView == null || !taskbarView.isAttachedToWindow()) return;
        attachHierarchyObserverIfNeeded(app, taskbarView);

        Object activityCtx = getFieldOrByType(taskbarView, "mActivityContext", "TaskbarActivityContext");
        if (activityCtx == null) {
            if (!sLoggedProbe) { sLoggedProbe = true; Log.w(TAG, "Probe: mActivityContext null on " + taskbarView.getClass().getName()); }
            return;
        }
        Object controllers = getFieldOrByType(activityCtx, "mControllers", "TaskbarControllers");
        if (controllers == null) {
            if (!sLoggedProbe) { sLoggedProbe = true; Log.w(TAG, "Probe: mControllers null on " + activityCtx.getClass().getName()); }
            return;
        }
        Object recentCtrl = getFieldOrByType(controllers, "taskbarRecentAppsController", "TaskbarRecentAppsController");
        Object viewCtrl = getFieldOrByType(controllers, "taskbarViewController", "TaskbarViewController");
        if (recentCtrl == null || viewCtrl == null) {
            if (!sLoggedProbe) { sLoggedProbe = true; Log.w(TAG, "Probe: recentCtrl=" + recentCtrl + " viewCtrl=" + viewCtrl); }
            return;
        }

        @SuppressWarnings("unchecked")
        List<Object> running = (List<Object>) getField(recentCtrl, "taskbarRunningTasks");
        if (running == null) {
            running = (List<Object>) invokeNoArgRet(recentCtrl, "getTaskbarRunningTasks");
        }
        if (!sLoggedProbe && running != null && !running.isEmpty()) {
            sLoggedProbe = true;
            Object first = running.get(0);
            StringBuilder fs = new StringBuilder();
            for (Field f : first.getClass().getDeclaredFields()) {
                fs.append(f.getName()).append(':').append(f.getType().getSimpleName()).append(',');
            }
            Log.i(TAG, "Probe: running=" + running.size() + " first=" + first.getClass().getName() + " fields=[" + fs + "]");
        }
        if (running == null || running.isEmpty()) {
            if (!sLastSignature.isEmpty()) {
                sLastSignature = "";
            }
            return;
        }

        // Collect all running WPS tasks (from taskbarRunningTasks + any extra tasks in DesktopTask/allRecentTasks)
        List<WpsTaskEntry> allWps = collectAllRunningWpsEntries(recentCtrl, running);
        // Sort by taskId ascending (creation order) so taskbar docType icons stay in stable
        // slots and never swap positions when switching focus to Chrome or between WPS windows.
        java.util.Collections.sort(allWps, new java.util.Comparator<WpsTaskEntry>() {
            @Override
            public int compare(WpsTaskEntry a, WpsTaskEntry b) {
                return Integer.compare(a.taskId, b.taskId);
            }
        });
        Map<String, List<WpsTaskEntry>> groups = new LinkedHashMap<>();
        StringBuilder sig = new StringBuilder();
        for (int i = 0; i < allWps.size(); i++) {
            WpsTaskEntry entry = allWps.get(i);
            List<WpsTaskEntry> list = groups.get(entry.docType);
            if (list == null) {
                list = new ArrayList<>();
                groups.put(entry.docType, list);
            }
            list.add(entry);
            sig.append(entry.taskId).append(':').append(entry.docType).append(':').append(entry.title).append('|');
        }

        // Prune closed WPS taskIds from sLiveTaskMeta so stale metadata never accumulates
        if (allWps.isEmpty()) {
            if (!sLiveTaskMeta.isEmpty()) sLiveTaskMeta.clear();
            if (sSuspendedAutohide) {
                setTaskbarAutohideSuspended(controllers, false);
            }
            sLastSignature = "";
            return;
        } else if (sLiveTaskMeta.size() > allWps.size()) {
            Set<Integer> liveIds = new HashSet<>();
            for (int i = 0; i < allWps.size(); i++) liveIds.add(allWps.get(i).taskId);
            sLiveTaskMeta.keySet().retainAll(liveIds);
        }

        if (groups.isEmpty()) {
            sLastSignature = "";
            return;
        }

        // Keep Desktop Taskbar persistently visible (never auto-stashed) while any WPS Desktop window is running
        ensureTaskbarUnstashed(controllers);

        // Only separate into per-doc-type running icons when 2+ WPS windows are open
        // OR when a specific document type (Writer/Sheet/Slide/PDF) is open.
        boolean hasDocType = groups.size() > 1 || allWps.size() > 1 || !groups.containsKey(WpsDocIcons.TYPE_HOME);
        if (!hasDocType) {
            sLastSignature = "";
            return;
        }

        // Ensure TaskbarRecentAppsController.shownTasks contains 1 representative GroupTask per docType group
        @SuppressWarnings("unchecked")
        List<Object> shownTasks = (List<Object>) getField(recentCtrl, "shownTasks");
        List<Object> desiredShown = new ArrayList<>();
        if (shownTasks != null) {
            for (int i = 0; i < shownTasks.size(); i++) {
                Object gt = shownTasks.get(i);
                if (extractWpsEntry(gt) == null) {
                    desiredShown.add(gt);
                }
            }
        }
        for (List<WpsTaskEntry> group : groups.values()) {
            desiredShown.add(group.get(0).groupTask);
        }

        if (sActivePicker != null && sActivePicker.isShowing()) {
            return;
        }
        String newSig = sig.toString();
        boolean needsCommit = !newSig.equals(sLastSignature)
                || (shownTasks != null && !sameTaskIdList(shownTasks, desiredShown));
        if (needsCommit) {
            setField(recentCtrl, "shownTasks", desiredShown);
            boolean committedDirect = commitShownTasksDirectly(viewCtrl, recentCtrl, desiredShown);
            if (!committedDirect) {
                invokeNoArg(viewCtrl, "commitRunningAppsToUI");
            }
            sLastSignature = newSig;
            Log.i(TAG, "Updated Taskbar WPS groups (" + groups.size() + " types, direct="
                    + committedDirect + "): " + newSig);
        }

        // Decorate each WPS BubbleTextView with its per-doc-type icon, stack badge, and click/long-press handlers
        decorateTaskbarIcons(taskbarView, groups);
    }

    private static volatile long sLastUnstashLogMs = 0L;

    private static void setTaskbarAutohideSuspended(Object controllers, boolean suspend) {
        try {
            Object autoCtrl = getFieldOrByType(controllers, "taskbarAutohideSuspendController",
                    "TaskbarAutohideSuspendController");
            if (autoCtrl != null) {
                for (Method m : autoCtrl.getClass().getDeclaredMethods()) {
                    if ("updateFlag".equals(m.getName()) && m.getParameterTypes().length == 2
                            && m.getParameterTypes()[0] == int.class && m.getParameterTypes()[1] == boolean.class) {
                        m.setAccessible(true);
                        Field ff = findField(autoCtrl.getClass(), "FLAG_AUTOHIDE_SUSPEND_IN_LAUNCHER");
                        int flagVal = (ff != null && ff.get(null) instanceof Number)
                                ? ((Number) ff.get(null)).intValue() : 16;
                        m.invoke(autoCtrl, flagVal, suspend);
                        sSuspendedAutohide = suspend;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureTaskbarUnstashed(Object controllers) {
        try {
            Object stashCtrl = getFieldOrByType(controllers, "taskbarStashController", "TaskbarStashController");
            if (stashCtrl == null) return;
            Object imeObj = getField(stashCtrl, "mIsImeVisible");
            if (Boolean.TRUE.equals(imeObj)) return;

            // Suspend transient auto-hide while WPS Desktop Mode is active
            setTaskbarAutohideSuspended(controllers, true);

            Object stashedObj = getField(stashCtrl, "mIsStashed");
            if (!Boolean.TRUE.equals(stashedObj)) return;

            Class<?> cls = stashCtrl.getClass();
            boolean calledTransient = false;
            boolean updatedFlags = false;
            boolean calledApply = false;

            // 1. Try updateAndAnimateTransientTaskbar(false[, false]) via getDeclaredMethods
            for (Class<?> c = cls; c != null && c != Object.class && !calledTransient; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if ("updateAndAnimateTransientTaskbar".equals(m.getName())) {
                        Class<?>[] pt = m.getParameterTypes();
                        m.setAccessible(true);
                        if (pt.length == 1 && pt[0] == boolean.class) {
                            m.invoke(stashCtrl, false);
                            calledTransient = true;
                            break;
                        } else if (pt.length == 2 && pt[0] == boolean.class && pt[1] == boolean.class) {
                            m.invoke(stashCtrl, false, false);
                            calledTransient = true;
                            break;
                        }
                    }
                }
            }

            // 2. Clear FLAG_STASHED_IN_APP_AUTO / FLAG_STASHED_IN_OVERVIEW_FOR_TRANSLUCENT_APP via getDeclaredMethods
            for (String flagName : new String[]{
                    "FLAG_STASHED_IN_APP_AUTO",
                    "FLAG_STASHED_IN_OVERVIEW_FOR_TRANSLUCENT_APP",
                    "FLAG_STASHED_IN_APP_MANUAL"}) {
                Field f = findField(cls, flagName);
                if (f == null) continue;
                Object fVal = f.get(null);
                if (!(fVal instanceof Number)) continue;
                long flagLong = ((Number) fVal).longValue();
                for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                    boolean found = false;
                    for (Method m : c.getDeclaredMethods()) {
                        if ("updateStateForFlag".equals(m.getName()) && m.getParameterTypes().length == 2
                                && m.getParameterTypes()[1] == boolean.class) {
                            m.setAccessible(true);
                            Class<?> p0 = m.getParameterTypes()[0];
                            if (p0 == long.class) {
                                m.invoke(stashCtrl, flagLong, false);
                                updatedFlags = true;
                                found = true;
                                break;
                            } else if (p0 == int.class) {
                                m.invoke(stashCtrl, (int) flagLong, false);
                                updatedFlags = true;
                                found = true;
                                break;
                            }
                        }
                    }
                    if (found) break;
                }
            }

            if (updatedFlags) {
                for (Class<?> c = cls; c != null && c != Object.class && !calledApply; c = c.getSuperclass()) {
                    for (Method m : c.getDeclaredMethods()) {
                        if ("applyState".equals(m.getName())) {
                            Class<?>[] pt = m.getParameterTypes();
                            m.setAccessible(true);
                            if (pt.length == 0) {
                                m.invoke(stashCtrl);
                                calledApply = true;
                                break;
                            } else if (pt.length == 1 && pt[0] == long.class) {
                                m.invoke(stashCtrl, 200L);
                                calledApply = true;
                                break;
                            }
                        }
                    }
                }
            }

            long now = android.os.SystemClock.uptimeMillis();
            if (now - sLastUnstashLogMs > 4000L) {
                sLastUnstashLogMs = now;
                Log.i(TAG, "Unstashed Desktop Taskbar (transient=" + calledTransient
                        + " flags=" + updatedFlags + " apply=" + calledApply + ")");
            }
        } catch (Throwable e) {
            Log.w(TAG, "ensureTaskbarUnstashed failed: " + e);
        }
    }

    private static void decorateTaskbarIcons(View taskbarView, Map<String, List<WpsTaskEntry>> groups) {
        if (!(taskbarView instanceof ViewGroup)) return;
        ViewGroup vg = (ViewGroup) taskbarView;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child == null) continue;
            Object tag = child.getTag();
            WpsTaskEntry tagEntry = extractWpsEntry(tag);
            if (tagEntry == null) continue;
            final List<WpsTaskEntry> group = groups.get(tagEntry.docType);
            if (group == null || group.isEmpty()) continue;

            applyDocIconToView(child, tagEntry.docType, group.size());
            StringBuilder gsig = new StringBuilder(tagEntry.docType);
            for (int j = 0; j < group.size(); j++) {
                WpsTaskEntry ge = group.get(j);
                gsig.append(':').append(ge.taskId).append(':').append(ge.title);
            }
            String groupSig = gsig.toString();
            if (groupSig.equals(child.getTag(TAG_MUYU_DECOR_SIG))) {
                continue;
            }
            child.setTag(TAG_MUYU_DECOR_SIG, groupSig);
            final String docType = tagEntry.docType;
            final List<WpsTaskEntry> snapshot = new ArrayList<>(group);

            child.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (snapshot.size() == 1) {
                        sendWindowAction(v.getContext(), snapshot.get(0).taskId, "focus");
                    } else {
                        int idx = (sCycleIndex++ & 0x7fffffff) % snapshot.size();
                        sendWindowAction(v.getContext(), snapshot.get(idx).taskId, "focus");
                    }
                }
            });
            child.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showStackPickerPopup(v, docType, snapshot);
                    return true;
                }
            });
        }
    }

    private static void attachHierarchyObserverIfNeeded(final Application app, View taskbarView) {
        if (!(taskbarView instanceof ViewGroup)) return;
        int hash = System.identityHashCode(taskbarView);
        if (hash == sObservedTaskbarHash) return;
        sObservedTaskbarHash = hash;
        ((ViewGroup) taskbarView).setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            private void triggerSoon() {
                if (sPendingHierarchySync || sMainHandler == null) return;
                if (sActivePicker != null && sActivePicker.isShowing()) return;
                sPendingHierarchySync = true;
                sMainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        sPendingHierarchySync = false;
                        try { syncTaskbar(app); } catch (Throwable ignored) {}
                    }
                });
            }
            @Override
            public void onChildViewAdded(View parent, View child) { triggerSoon(); }
            @Override
            public void onChildViewRemoved(View parent, View child) { triggerSoon(); }
        });
    }

    private static Bitmap getCachedIconBitmap(String docType, int size, int stackCount) {
        String key = docType + ":" + size + ":" + stackCount;
        Bitmap cached = sIconBitmapCache.get(key);
        if (cached != null && !cached.isRecycled()) return cached;
        if (sIconBitmapCache.size() > 32) sIconBitmapCache.clear();
        Bitmap created = WpsDocIcons.createIconBitmap(docType, size, stackCount);
        sIconBitmapCache.put(key, created);
        return created;
    }

    private static void applyDocIconToView(View view, String docType, int stackCount) {
        try {
            int size = Math.max(96, Math.min(144, view.getWidth() > 0 ? view.getWidth() - 16 : 122));
            Bitmap bmp = getCachedIconBitmap(docType, size, stackCount);
            if (view instanceof TextView) {
                TextView tv = (TextView) view;
                android.graphics.drawable.Drawable[] cds = tv.getCompoundDrawables();
                if (cds != null && cds.length > 1 && cds[1] instanceof BitmapDrawable
                        && ((BitmapDrawable) cds[1]).getBitmap() == bmp) {
                    return;
                }
                BitmapDrawable drawable = new BitmapDrawable(view.getResources(), bmp);
                drawable.setBounds(0, 0, size, size);
                tv.setCompoundDrawables(null, drawable, null, null);
                Field mIcon = findField(view.getClass(), "mIcon");
                if (mIcon != null) {
                    mIcon.set(view, drawable);
                }
                view.invalidate();
            } else if (view instanceof ImageView) {
                ImageView iv = (ImageView) view;
                android.graphics.drawable.Drawable cur = iv.getDrawable();
                if (cur instanceof BitmapDrawable && ((BitmapDrawable) cur).getBitmap() == bmp) {
                    return;
                }
                BitmapDrawable drawable = new BitmapDrawable(view.getResources(), bmp);
                drawable.setBounds(0, 0, size, size);
                iv.setImageDrawable(drawable);
            }
        } catch (Throwable ignored) {}
    }

    private static void showStackPickerPopup(final View anchor, String docType, final List<WpsTaskEntry> entries) {
        try {
            if (sActivePicker != null && sActivePicker.isShowing()) {
                sActivePicker.dismiss();
            }
            Context ctx = anchor.getContext();
            float dp = ctx.getResources().getDisplayMetrics().density;

            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            int padH = Math.round(14 * dp);
            int padV = Math.round(12 * dp);
            card.setPadding(padH, padV, padH, padV);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xF51E222A);
            bg.setCornerRadius(20 * dp);
            bg.setStroke(Math.max(1, Math.round(1 * dp)), 0x33FFFFFF);
            card.setBackground(bg);

            TextView header = new TextView(ctx);
            header.setText(WpsDocIcons.displayGroupName(docType) + " (" + entries.size() + ")");
            header.setTextColor(0xFFB0BEC5);
            header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            header.setTypeface(Typeface.DEFAULT_BOLD);
            header.setPadding(Math.round(4 * dp), 0, Math.round(4 * dp), Math.round(8 * dp));
            card.addView(header);

            final PopupWindow popup = new PopupWindow(
                    card,
                    Math.round(320 * dp),
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    true);
            popup.setOutsideTouchable(true);
            popup.setElevation(14 * dp);

            for (int i = 0; i < entries.size(); i++) {
                final WpsTaskEntry item = entries.get(i);
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(Math.round(8 * dp), Math.round(8 * dp), Math.round(8 * dp), Math.round(8 * dp));
                GradientDrawable rowBg = new GradientDrawable();
                rowBg.setColor(0x18FFFFFF);
                rowBg.setCornerRadius(12 * dp);
                row.setBackground(rowBg);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = Math.round(6 * dp);
                row.setLayoutParams(rlp);

                ImageView icon = new ImageView(ctx);
                icon.setImageBitmap(WpsDocIcons.createIconBitmap(item.docType, Math.round(32 * dp), 1));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        Math.round(28 * dp), Math.round(28 * dp));
                ilp.rightMargin = Math.round(10 * dp);
                row.addView(icon, ilp);

                TextView titleTv = new TextView(ctx);
                titleTv.setText(item.title);
                titleTv.setTextColor(Color.WHITE);
                titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                tlp.rightMargin = Math.round(8 * dp);
                row.addView(titleTv, tlp);

                TextView maxBtn = new TextView(ctx);
                maxBtn.setText("Maximize");
                maxBtn.setTextColor(Color.WHITE);
                maxBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                maxBtn.setTypeface(Typeface.DEFAULT_BOLD);
                maxBtn.setPadding(Math.round(10 * dp), Math.round(5 * dp), Math.round(10 * dp), Math.round(5 * dp));
                GradientDrawable btnBg = new GradientDrawable();
                btnBg.setColor(WpsDocIcons.primaryColor(item.docType));
                btnBg.setCornerRadius(10 * dp);
                maxBtn.setBackground(btnBg);
                maxBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        popup.dismiss();
                        sendWindowAction(v.getContext(), item.taskId, "maximize");
                    }
                });
                row.addView(maxBtn);

                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        popup.dismiss();
                        sendWindowAction(v.getContext(), item.taskId, "focus");
                    }
                });
                card.addView(row);
            }

            card.measure(
                    View.MeasureSpec.makeMeasureSpec(Math.round(320 * dp), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int popH = card.getMeasuredHeight();
            int[] loc = new int[2];
            anchor.getLocationOnScreen(loc);
            int popW = Math.round(320 * dp);
            int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
            int maxX = Math.max(Math.round(16 * dp), screenW - popW - Math.round(16 * dp));
            int x = Math.max(Math.round(16 * dp), Math.min(maxX, loc[0] + (anchor.getWidth() - popW) / 2));
            int y = Math.max(Math.round(80 * dp), loc[1] - popH - Math.round(12 * dp));
            popup.setOnDismissListener(new PopupWindow.OnDismissListener() {
                @Override
                public void onDismiss() {
                    if (sActivePicker == popup) {
                        sActivePicker = null;
                    }
                }
            });
            sActivePicker = popup;
            popup.showAtLocation(anchor, Gravity.TOP | Gravity.START, x, y);
        } catch (Throwable e) {
            Log.w(TAG, "showStackPickerPopup failed", e);
        }
    }

    private static void sendWindowAction(Context ctx, int taskId, String action) {
        try {
            Intent intent = new Intent(WpsDocIcons.ACTION_TASKBAR_WINDOW_ACTION);
            intent.setPackage("com.android.systemui");
            intent.putExtra(WpsDocIcons.EXTRA_TASK_ID, taskId);
            intent.putExtra(WpsDocIcons.EXTRA_ACTION, action);
            ctx.sendBroadcast(intent);
        } catch (Throwable e) {
            Log.w(TAG, "sendWindowAction failed", e);
        }
    }

    private static boolean commitShownTasksDirectly(Object viewCtrl, Object recentCtrl, List<Object> desiredShown) {
        try {
            Object modelCallbacks = getField(viewCtrl, "mModelCallbacks");
            if (modelCallbacks == null) return false;
            Method targetMethod = null;
            for (Class<?> c = modelCallbacks.getClass(); c != null && c != Object.class && targetMethod == null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if ("commitHotseatItemUpdates".equals(m.getName()) && m.getParameterTypes().length == 4) {
                        m.setAccessible(true);
                        targetMethod = m;
                        break;
                    }
                }
            }
            if (targetMethod == null) return false;
            Class<?> itemArrayType = targetMethod.getParameterTypes()[0];
            Class<?> itemComponentType = itemArrayType.getComponentType();
            @SuppressWarnings("unchecked")
            List<Object> hotseatList = (List<Object>) getField(recentCtrl, "shownHotseatItems");
            int count = hotseatList != null ? hotseatList.size() : 0;
            Object hotseatArr = Array.newInstance(itemComponentType, count);
            for (int i = 0; i < count; i++) {
                Array.set(hotseatArr, i, hotseatList.get(i));
            }
            targetMethod.invoke(modelCallbacks, hotseatArr, desiredShown, Collections.emptyList(), Boolean.FALSE);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "commitShownTasksDirectly failed: " + e);
            return false;
        }
    }

    private static List<WpsTaskEntry> collectAllRunningWpsEntries(Object recentCtrl, List<Object> running) {
        List<WpsTaskEntry> result = new ArrayList<>();
        Set<Integer> seenIds = new HashSet<>();
        Class<?> singleTaskCls = null;

        if (running != null) {
            for (int i = 0; i < running.size(); i++) {
                Object gt = running.get(i);
                if (gt == null) continue;
                if (singleTaskCls == null && gt.getClass().getSimpleName().contains("SingleTask")) {
                    singleTaskCls = gt.getClass();
                }
                Object tasksObj = invokeNoArgRet(gt, "getTasks");
                if (tasksObj instanceof List && ((List<?>) tasksObj).size() > 1) {
                    List<?> inner = (List<?>) tasksObj;
                    for (int j = 0; j < inner.size(); j++) {
                        Object t = inner.get(j);
                        Object wrapped = wrapAsSingleTask(t, singleTaskCls);
                        WpsTaskEntry e = extractWpsEntry(wrapped != null ? wrapped : gt);
                        if (e != null && seenIds.add(e.taskId)) {
                            result.add(e);
                        }
                    }
                } else {
                    WpsTaskEntry e = extractWpsEntry(gt);
                    if (e != null && seenIds.add(e.taskId)) {
                        result.add(e);
                    }
                }
            }
        }

        // Also check allRecentTasks for any DesktopTask containing additional running WPS tasks
        try {
            Set<Integer> runningIds = new HashSet<>();
            Object rIdsObj = invokeNoArgRet(recentCtrl, "getRunningTaskIds");
            boolean hasRunningIds = (rIdsObj instanceof Iterable);
            if (hasRunningIds) {
                for (Object idObj : (Iterable<?>) rIdsObj) {
                    if (idObj instanceof Number) runningIds.add(((Number) idObj).intValue());
                }
            }
            @SuppressWarnings("unchecked")
            List<Object> allRecent = (List<Object>) getField(recentCtrl, "allRecentTasks");
            if (allRecent != null) {
                for (int i = 0; i < allRecent.size(); i++) {
                    Object gt = allRecent.get(i);
                    if (gt == null) continue;
                    if (singleTaskCls == null && gt.getClass().getSimpleName().contains("SingleTask")) {
                        singleTaskCls = gt.getClass();
                    }
                    Object tasksObj = invokeNoArgRet(gt, "getTasks");
                    if (tasksObj instanceof List) {
                        List<?> inner = (List<?>) tasksObj;
                        for (int j = 0; j < inner.size(); j++) {
                            Object t = inner.get(j);
                            WpsTaskEntry probe = extractWpsEntry(t);
                            if (probe == null || seenIds.contains(probe.taskId)) continue;
                            if (hasRunningIds && !runningIds.contains(probe.taskId)) continue;
                            Object wrapped = wrapAsSingleTask(t, singleTaskCls);
                            if (wrapped != null) {
                                WpsTaskEntry e = new WpsTaskEntry(probe.taskId, probe.docType, probe.title, wrapped);
                                seenIds.add(e.taskId);
                                result.add(e);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (result.isEmpty()) {
            sLiveTaskMeta.clear();
        } else if (sLiveTaskMeta.size() > result.size()) {
            sLiveTaskMeta.keySet().retainAll(seenIds);
        }
        return result;
    }

    private static Object wrapAsSingleTask(Object taskObj, Class<?> singleTaskCls) {
        if (taskObj == null) return null;
        try {
            Class<?> cls = singleTaskCls;
            if (cls == null) {
                cls = Class.forName("com.android.quickstep.util.SingleTask");
            }
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 1 && pt[0].isAssignableFrom(taskObj.getClass())) {
                    ctor.setAccessible(true);
                    return ctor.newInstance(taskObj);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object unwrapTaskObject(Object obj) {
        if (obj == null) return null;
        String cn = obj.getClass().getName();
        if (cn.endsWith(".Task") || getField(obj, "key") != null) return obj;
        Object task = getField(obj, "task");
        if (task != null) return task;
        task = getField(obj, "task1");
        if (task != null) return task;
        Object res = invokeNoArgRet(obj, "getTask");
        if (res != null) return res;
        Object tasks = invokeNoArgRet(obj, "getTasks");
        if (tasks instanceof List && !((List<?>) tasks).isEmpty()) {
            return ((List<?>) tasks).get(0);
        }
        // GroupTaskInfo / RecentTaskInfo wrapper on BubbleTextView tag
        Object gt = getField(obj, "groupTask");
        if (gt != null && gt != obj) return unwrapTaskObject(gt);
        return null;
    }

    private static WpsTaskEntry extractWpsEntry(Object groupTask) {
        if (groupTask == null) return null;
        try {
            Object task = unwrapTaskObject(groupTask);
            if (task == null) return null;
            Object key = getField(task, "key");
            if (key == null) return null;
            String pkg = null;
            Object baseIntent = getField(key, "baseIntent");
            if (baseIntent instanceof Intent) {
                Intent bi = (Intent) baseIntent;
                if (bi.getComponent() != null) pkg = bi.getComponent().getPackageName();
                else pkg = bi.getPackage();
            }
            if (pkg == null) {
                Object cn = invokeNoArgRet(key, "getComponent");
                if (cn instanceof android.content.ComponentName) {
                    pkg = ((android.content.ComponentName) cn).getPackageName();
                }
            }
            if (!WPS_PACKAGE.equals(pkg)) return null;
            int taskId = ((Number) getField(key, "id")).intValue();
            String[] liveMeta = sLiveTaskMeta.get(taskId);
            if (liveMeta != null && liveMeta.length >= 2) {
                return new WpsTaskEntry(taskId, liveMeta[0], liveMeta[1], groupTask);
            }
            String label = null;
            Object td = getField(task, "taskDescription");
            if (td instanceof ActivityManager.TaskDescription) {
                label = ((ActivityManager.TaskDescription) td).getLabel();
            }
            if (TextUtils.isEmpty(label)) {
                Object titleObj = getField(task, "title");
                if (titleObj instanceof CharSequence) label = titleObj.toString();
            }
            if (TextUtils.isEmpty(label)) {
                Object tdObj = getField(task, "titleDescription");
                if (tdObj instanceof CharSequence) label = tdObj.toString();
            }
            String clean = WpsDocIcons.cleanTitle(label);
            String docType = WpsDocIcons.classifyDocType(clean);
            return new WpsTaskEntry(taskId, docType, clean, groupTask);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int extractTaskId(Object groupTask) {
        if (groupTask == null) return -1;
        try {
            Object task = unwrapTaskObject(groupTask);
            if (task == null) return -1;
            Object key = getField(task, "key");
            if (key == null) return -1;
            Object idObj = getField(key, "id");
            if (idObj instanceof Number) return ((Number) idObj).intValue();
        } catch (Throwable ignored) {}
        return -1;
    }

    private static boolean sameTaskIdList(List<Object> a, List<Object> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            Object oa = a.get(i);
            Object ob = b.get(i);
            if (oa == ob) continue;
            int idA = extractTaskId(oa);
            int idB = extractTaskId(ob);
            if (idA <= 0 || idA != idB) return false;
        }
        return true;
    }

    private static View findTaskbarView() {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wmg = wmgCls.getMethod("getInstance").invoke(null);
            @SuppressWarnings("unchecked")
            List<View> views = (List<View>) getField(wmg, "mViews");
            if (views == null) return null;
            for (int i = 0; i < views.size(); i++) {
                View found = findViewByClassName(views.get(i), "com.android.launcher3.taskbar.TaskbarView");
                if (found != null) return found;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static View findViewByClassName(View v, String className) {
        if (v == null) return null;
        if (className.equals(v.getClass().getName())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View res = findViewByClassName(vg.getChildAt(i), className);
                if (res != null) return res;
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
        }
        return null;
    }

    private static Object getField(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = findField(target.getClass(), name);
            return f != null ? f.get(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setField(Object target, String name, Object value) {
        if (target == null) return;
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) f.set(target, value);
        } catch (Throwable ignored) {}
    }

    private static Method findMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    private static Object getFieldOrByType(Object target, String name, String simpleTypeSuffix) {
        Object val = getField(target, name);
        if (val != null) return val;
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().getName().endsWith(simpleTypeSuffix)) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(target);
                        if (v != null) return v;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static Object invokeNoArgRet(Object target, String name) {
        if (target == null) return null;
        try {
            Method m = findMethod(target.getClass(), name);
            return m != null ? m.invoke(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void invokeNoArg(Object target, String name) {
        if (target == null) return;
        try {
            Method m = findMethod(target.getClass(), name);
            if (m != null) m.invoke(target);
        } catch (Throwable ignored) {}
    }
}

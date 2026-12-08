package com.muyu.xiaomiaccount.settings;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Android Settings Integration for Xiaomi Account (HyperOS-style).
 * Injects a dedicated "Xiaomi Account" tab at the top of Settings (TopLevelSettings)
 * and inside Passwords & accounts (AccountDashboardFragment), showing live login status
 * from Android AccountManager ("com.xiaomi") and launching the official Xiaomi Account
 * login / account management UI.
 */
public final class XiaomiAccountSettingsHook {
    private static final String TAG = "MuyuXiaomiAccountUI";
    private static final String PKG_ACCOUNT = "com.xiaomi.account";
    private static final String ACCOUNT_TYPE = "com.xiaomi";
    private static final String KEY_TOP = "muyu_xiaomi_account_top";
    private static final String KEY_CAT = "muyu_xiaomi_account_category";
    private static final String KEY_ACC = "muyu_xiaomi_account_entry";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Set<Activity> sResumed =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static volatile Drawable sCachedIcon = null;

    private static final Runnable sPoll = new Runnable() {
        @Override
        public void run() {
            try {
                refreshVisibleFragments();
            } catch (Throwable ignored) {}
            if (!sResumed.isEmpty()) {
                sMain.postDelayed(this, 1800L);
            }
        }
    };

    public static void install(final Application app) {
        if (app == null) return;
        if (!sInstalled.compareAndSet(false, true)) return;
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                        @Override public void onActivityCreated(Activity a, Bundle b) {}
                        @Override public void onActivityStarted(Activity a) {}
                        @Override
                        public void onActivityResumed(Activity a) {
                            sResumed.add(a);
                            refreshVisibleFragments();
                            sMain.removeCallbacks(sPoll);
                            sMain.postDelayed(sPoll, 450L);
                        }
                        @Override
                        public void onActivityPaused(Activity a) {
                            sResumed.remove(a);
                            if (sResumed.isEmpty()) sMain.removeCallbacks(sPoll);
                        }
                        @Override public void onActivityStopped(Activity a) {}
                        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                        @Override public void onActivityDestroyed(Activity a) { sResumed.remove(a); }
                    });
                    collectExistingResumed();
                    if (!sResumed.isEmpty()) sMain.postDelayed(sPoll, 350L);
                    Log.i(TAG, "XiaomiAccountSettingsHook installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "Install failed", t);
                }
            }
        });
    }

    private static void refreshVisibleFragments() {
        for (Activity act : new ArrayList<>(sResumed)) {
            if (act == null || act.isFinishing() || act.isDestroyed()) continue;
            try {
                List<Object> frags = collectFragments(act);
                for (Object frag : frags) {
                    if (frag == null) continue;
                    Boolean added = (Boolean) callNoArg(frag, "isAdded");
                    Boolean vis = (Boolean) callNoArg(frag, "isVisible");
                    if (added == null || !added || vis == null || !vis) continue;
                    String cn = frag.getClass().getName();
                    if (cn.contains("TopLevelSettings")) {
                        injectTopLevel(act, frag);
                    } else if (cn.contains("AccountDashboardFragment")
                            || cn.contains("UserAndAccountDashboardFragment")) {
                        injectAccountsPage(act, frag);
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static Account getXiaomiAccount(Context ctx) {
        try {
            AccountManager am = AccountManager.get(ctx);
            if (am == null) return null;
            Account[] accs = am.getAccountsByType(ACCOUNT_TYPE);
            return (accs != null && accs.length > 0) ? accs[0] : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String[] buildTitleAndSummary(Context ctx, Account acc) {
        if (acc == null) {
            return new String[]{
                "Xiaomi Account",
                "Sign in to sync Mi Canvas, Cloud & Xiaomi services"
            };
        }
        String nick = null;
        try {
            AccountManager am = AccountManager.get(ctx);
            if (am != null) {
                nick = am.getUserData(acc, "acc_user_name");
                if (nick == null || nick.isEmpty()) {
                    nick = am.getUserData(acc, "acc_nick_name");
                }
            }
        } catch (Throwable ignored) {}
        String title = (nick != null && !nick.isEmpty()) ? nick : "Xiaomi Account";
        String summary = "Xiaomi Account • ID " + acc.name + " • Signed in";
        return new String[]{ title, summary };
    }

    private static void injectTopLevel(final Activity act, final Object frag) {
        try {
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            Account acc = getXiaomiAccount(act);
            String[] ts = buildTitleAndSummary(act, acc);

            // Compute minimum existing order so Xiaomi Account sits right at the very top (HyperOS-style)
            int minOrder = -1000;
            try {
                Integer cntObj = (Integer) callNoArg(screen, "getPreferenceCount");
                int cnt = cntObj != null ? cntObj : 0;
                for (int i = 0; i < cnt; i++) {
                    Object child = callOneArg(screen, "getPreference", int.class, i);
                    if (child == null) continue;
                    String ck = (String) callNoArg(child, "getKey");
                    if (KEY_TOP.equals(ck)) continue;
                    Integer ord = (Integer) callNoArg(child, "getOrder");
                    if (ord != null && ord < minOrder) minOrder = ord;
                }
            } catch (Throwable ignored) {}
            int targetOrder = minOrder - 50;

            Object entry = callOneArg(screen, "findPreference", CharSequence.class, KEY_TOP);
            if (entry == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_TOP);
                callOneArg(entry, "setOrder", int.class, targetOrder);
                callOneArg(entry, "setIconSpaceReserved", boolean.class, true);
                Drawable icon = getXiaomiIcon(prefCtx);
                if (icon != null) callOneArg(entry, "setIcon", Drawable.class, icon);
                attachClick(cl, act, entry);
                Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                if (add != null) add.invoke(screen, entry);
                Log.i(TAG, "Injected Xiaomi Account tab into TopLevelSettings at order=" + targetOrder);
            } else {
                callOneArg(entry, "setOrder", int.class, targetOrder);
            }
            callOneArg(entry, "setTitle", CharSequence.class, ts[0]);
            callOneArg(entry, "setSummary", CharSequence.class, ts[1]);
        } catch (Throwable t) {
            Log.w(TAG, "injectTopLevel error", t);
        }
    }

    private static void injectAccountsPage(final Activity act, final Object frag) {
        try {
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            Account acc = getXiaomiAccount(act);
            String[] ts = buildTitleAndSummary(act, acc);

            Object cat = callOneArg(screen, "findPreference", CharSequence.class, KEY_CAT);
            if (cat == null) {
                Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
                cat = newPref(catCls, prefCtx);
                callOneArg(cat, "setKey", String.class, KEY_CAT);
                callOneArg(cat, "setTitle", CharSequence.class, "Xiaomi Account");
                callOneArg(cat, "setOrder", int.class, -50);
                callOneArg(cat, "setIconSpaceReserved", boolean.class, false);
                Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                if (add != null) add.invoke(screen, cat);
            }

            Object entry = callOneArg(cat, "findPreference", CharSequence.class, KEY_ACC);
            if (entry == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_ACC);
                callOneArg(entry, "setOrder", int.class, 1);
                callOneArg(entry, "setIconSpaceReserved", boolean.class, true);
                Drawable icon = getXiaomiIcon(prefCtx);
                if (icon != null) callOneArg(entry, "setIcon", Drawable.class, icon);
                attachClick(cl, act, entry);
                Method add = findMethodByArity(cat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(cat, entry);
                Log.i(TAG, "Injected Xiaomi Account entry into Accounts page");
            }
            callOneArg(entry, "setTitle", CharSequence.class, ts[0]);
            callOneArg(entry, "setSummary", CharSequence.class, ts[1]);
        } catch (Throwable t) {
            Log.w(TAG, "injectAccountsPage error", t);
        }
    }

    private static void attachClick(ClassLoader cl, final Activity act, Object pref) throws Exception {
        Class<?> clickCls = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{clickCls}, new InvocationHandler() {
            @Override
            public Object invoke(Object p, Method m, Object[] args) {
                if ("onPreferenceClick".equals(m.getName())) {
                    launchXiaomiAccount(act);
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        Method setC = findMethodByArity(pref.getClass(), "setOnPreferenceClickListener", 1);
        if (setC != null) setC.invoke(pref, proxy);
    }

    private static void launchXiaomiAccount(Activity act) {
        Account acc = getXiaomiAccount(act);
        String[] targets = (acc != null)
                ? new String[]{
                    "com.xiaomi.account.ui.AccountSettingsActivity",
                    "com.xiaomi.account.ui.LoginActivity"
                }
                : new String[]{
                    "com.xiaomi.account.ui.LoginActivity",
                    "com.xiaomi.account.ui.AccountSettingsActivity"
                };

        for (String cls : targets) {
            try {
                Intent it = new Intent();
                it.setComponent(new ComponentName(PKG_ACCOUNT, cls));
                if ("com.xiaomi.account.ui.LoginActivity".equals(cls)) {
                    it.setAction("com.xiaomi.account.action.XIAOMI_ACCOUNT_LOGIN");
                }
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                act.startActivity(it);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "Failed launching " + cls + ", trying fallback", t);
            }
        }
    }

    private static Drawable getXiaomiIcon(Context ctx) {
        if (sCachedIcon != null) return sCachedIcon;
        try {
            int sz = Math.max(72, Math.round(32f * ctx.getResources().getDisplayMetrics().density));
            Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            // Xiaomi Brand Orange circle
            p.setColor(Color.parseColor("#FF6900"));
            c.drawCircle(sz * 0.5f, sz * 0.5f, sz * 0.48f, p);

            // Clean white user silhouette (head + shoulders)
            p.setColor(Color.WHITE);
            c.drawCircle(sz * 0.5f, sz * 0.36f, sz * 0.16f, p);
            RectF body = new RectF(sz * 0.23f, sz * 0.56f, sz * 0.77f, sz * 0.92f);
            c.drawArc(body, 180f, 180f, true, p);

            sCachedIcon = new BitmapDrawable(ctx.getResources(), bmp);
            return sCachedIcon;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void collectExistingResumed() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
            Field f = atCls.getDeclaredField("mActivities");
            f.setAccessible(true);
            Object mapObj = f.get(at);
            if (mapObj instanceof Map) {
                for (Object rec : ((Map<?, ?>) mapObj).values()) {
                    if (rec == null) continue;
                    Field af = rec.getClass().getDeclaredField("activity");
                    af.setAccessible(true);
                    Object act = af.get(rec);
                    Field pf = rec.getClass().getDeclaredField("paused");
                    pf.setAccessible(true);
                    if (act instanceof Activity && !Boolean.TRUE.equals(pf.get(rec))) {
                        sResumed.add((Activity) act);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static List<Object> collectFragments(Activity act) {
        List<Object> out = new ArrayList<>();
        try {
            Object fm = callNoArg(act, "getSupportFragmentManager");
            if (fm != null) collectFragsRec(fm, out, 0);
        } catch (Throwable ignored) {}
        return out;
    }

    private static void collectFragsRec(Object fm, List<Object> out, int depth) {
        if (fm == null || depth > 4) return;
        Object list = callNoArg(fm, "getFragments");
        if (!(list instanceof List)) return;
        for (Object f : (List<?>) list) {
            if (f == null) continue;
            out.add(f);
            Object cfm = callNoArg(f, "getChildFragmentManager");
            if (cfm != null) collectFragsRec(cfm, out, depth + 1);
        }
    }

    private static Object newPref(Class<?> cls, Context ctx) throws Exception {
        Constructor<?> c = cls.getConstructor(Context.class);
        return c.newInstance(ctx);
    }

    private static Object callNoArg(Object obj, String name) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m.invoke(obj);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) { return null; }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object callOneArg(Object obj, String name, Class<?> pType, Object arg) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, pType);
                m.setAccessible(true);
                return m.invoke(obj, arg);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) { return null; }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Method findMethodByArity(Class<?> cls, String name, int arity) {
        Class<?> c = cls;
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == arity) {
                    m.setAccessible(true);
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }
}

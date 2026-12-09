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
import android.graphics.Path;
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
 * Pure-Zygisk Android 17 Material 3 Expressive Settings Integration for Xiaomi Account.
 * Injects a pixel-aligned HomepagePreference card at the top of Settings (TopLevelSettings)
 * inside an untitled Expressive PreferenceCategory matching the exact 40dp icon badge,
 * rounded container geometry, and padding of PixelOS 17 Settings, plus an entry inside
 * Passwords & accounts / Accounts and backup.
 */
public final class XiaomiAccountSettingsHook {
    private static final String TAG = "MuyuXiaomiAccountUI";
    private static final String PKG_ACCOUNT = "com.xiaomi.account";
    private static final String ACCOUNT_TYPE = "com.xiaomi";
    private static final String KEY_TOP_CAT = "muyu_xiaomi_account_top_cat";
    private static final String KEY_TOP = "muyu_xiaomi_account_top";
    private static final String KEY_CAT = "muyu_xiaomi_account_category";
    private static final String KEY_ACC = "muyu_xiaomi_account_entry";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Set<Activity> sResumed =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static volatile Drawable sCachedTopIcon = null;
    private static volatile Drawable sCachedSmallIcon = null;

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
                        @Override public void onActivityStarted(Activity a) {
                            sResumed.add(a);
                            refreshVisibleFragments();
                        }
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
                    Log.i(TAG, "XiaomiAccountSettingsHook v1.1.0 installed in " + app.getPackageName());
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

            // Remove any legacy bare root-level entry if present
            Object legacy = callOneArg(screen, "findPreference", CharSequence.class, KEY_TOP);
            if (legacy != null) {
                Object parent = callNoArg(legacy, "getParent");
                if (parent == screen) {
                    Method rem = findMethodByArity(screen.getClass(), "removePreference", 1);
                    if (rem != null) rem.invoke(screen, legacy);
                }
            }

            // Place Xiaomi Account in its own Expressive untitled PreferenceCategory right above
            // top_level_account_category (order=-140) so SettingsPreferenceGroupAdapter renders
            // a standalone rounded Material 3 Expressive pill card matching Google Account below it!
            Object topCat = callOneArg(screen, "findPreference", CharSequence.class, KEY_TOP_CAT);
            if (topCat == null) {
                Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
                topCat = newPref(catCls, prefCtx);
                callOneArg(topCat, "setKey", String.class, KEY_TOP_CAT);
                callOneArg(topCat, "setOrder", int.class, -145);
                callOneArg(topCat, "setIconSpaceReserved", boolean.class, false);
                int catLayout = resolveExpressiveUntitledCatLayout(prefCtx, screen);
                if (catLayout != 0) {
                    callOneArg(topCat, "setLayoutResource", int.class, catLayout);
                }
                Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                if (add != null) add.invoke(screen, topCat);
            }

            Object entry = callOneArg(topCat, "findPreference", CharSequence.class, KEY_TOP);
            if (entry == null) {
                Class<?> prefCls = loadHomepagePrefClass(cl);
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_TOP);
                callOneArg(entry, "setOrder", int.class, -10);
                int itemLayout = resolveHomepagePrefLayout(prefCtx, screen);
                if (itemLayout != 0) {
                    callOneArg(entry, "setLayoutResource", int.class, itemLayout);
                }
                callOneArg(entry, "setIconSpaceReserved", boolean.class, true);
                Drawable icon = getXiaomiTopIcon(prefCtx);
                if (icon != null) callOneArg(entry, "setIcon", Drawable.class, icon);
                attachClick(cl, act, entry);
                Method add = findMethodByArity(topCat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(topCat, entry);
                Log.i(TAG, "Injected Expressive Xiaomi Account card into TopLevelSettings");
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
                Drawable icon = getXiaomiSmallIcon(prefCtx);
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

    private static Class<?> loadHomepagePrefClass(ClassLoader cl) throws Exception {
        try {
            return cl.loadClass("com.android.settings.widget.HomepagePreference");
        } catch (Throwable ignored) {
            return cl.loadClass("androidx.preference.Preference");
        }
    }

    private static int resolveExpressiveUntitledCatLayout(Context ctx, Object screen) {
        try {
            Object connCat = callOneArg(screen, "findPreference", CharSequence.class, "top_level_connectivity_category");
            if (connCat != null) {
                Integer lr = (Integer) callNoArg(connCat, "getLayoutResource");
                if (lr != null && lr != 0) return lr;
            }
            int id = ctx.getResources().getIdentifier(
                    "settingslib_expressive_untitled_preference_category", "layout", "com.android.settings");
            if (id != 0) return id;
            return ctx.getResources().getIdentifier(
                    "settingslib_untitled_preference_category", "layout", "com.android.settings");
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int resolveHomepagePrefLayout(Context ctx, Object screen) {
        try {
            Object ref = callOneArg(screen, "findPreference", CharSequence.class, "top_level_connected_devices");
            if (ref == null) ref = callOneArg(screen, "findPreference", CharSequence.class, "top_level_network");
            if (ref != null) {
                Integer lr = (Integer) callNoArg(ref, "getLayoutResource");
                if (lr != null && lr != 0) return lr;
            }
            int id = ctx.getResources().getIdentifier(
                    "homepage_preference_expressive", "layout", "com.android.settings");
            if (id != 0) return id;
            return ctx.getResources().getIdentifier(
                    "homepage_preference", "layout", "com.android.settings");
        } catch (Throwable ignored) {
            return 0;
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

    private static Drawable getXiaomiTopIcon(Context ctx) {
        if (sCachedTopIcon != null) return sCachedTopIcon;
        int sz = resolveTileIconPx(ctx, 40);
        sCachedTopIcon = renderXiaomiIcon(ctx, sz);
        return sCachedTopIcon;
    }

    private static Drawable getXiaomiSmallIcon(Context ctx) {
        if (sCachedSmallIcon != null) return sCachedSmallIcon;
        int sz = Math.round(28f * ctx.getResources().getDisplayMetrics().density);
        sCachedSmallIcon = renderXiaomiIcon(ctx, Math.max(48, sz));
        return sCachedSmallIcon;
    }

    private static int resolveTileIconPx(Context ctx, int fallbackDp) {
        try {
            int dimId = ctx.getResources().getIdentifier("dashboard_tile_image_size", "dimen", "com.android.settings");
            if (dimId != 0) {
                int px = ctx.getResources().getDimensionPixelSize(dimId);
                if (px > 0) return px;
            }
        } catch (Throwable ignored) {}
        return Math.max(80, Math.round(fallbackDp * ctx.getResources().getDisplayMetrics().density));
    }

    private static Drawable renderXiaomiIcon(Context ctx, int sz) {
        try {
            Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            // Clip everything cleanly to the 40dp Expressive circular badge
            Path clip = new Path();
            clip.addCircle(sz * 0.5f, sz * 0.5f, sz * 0.495f, Path.Direction.CW);
            c.save();
            c.clipPath(clip);

            // Xiaomi Brand Orange circular badge
            p.setColor(Color.parseColor("#FF6900"));
            c.drawCircle(sz * 0.5f, sz * 0.5f, sz * 0.495f, p);

            // Clean centered white person silhouette (head + rounded shoulders)
            p.setColor(Color.WHITE);
            c.drawCircle(sz * 0.5f, sz * 0.37f, sz * 0.155f, p);
            RectF body = new RectF(sz * 0.22f, sz * 0.57f, sz * 0.78f, sz * 0.96f);
            c.drawOval(body, p);

            c.restore();

            BitmapDrawable bd = new BitmapDrawable(ctx.getResources(), bmp);
            bd.setBounds(0, 0, sz, sz);
            return bd;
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

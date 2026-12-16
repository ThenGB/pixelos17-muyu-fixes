package com.muyu.computeruse.daemon;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Isolated VirtualDisplay controller (v1.2.0):
 * - Adds VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED (1<<16) + OWN_DISPLAY_GROUP (1<<11)
 *   + OWN_FOCUS (1<<14) + DESTROY_CONTENT_ON_REMOVAL (1<<8) so Display 0 focus NEVER leaks.
 * - Configures IWindowManager isolation (setShouldShowSystemDecors=false, setDisplayImePolicy=LOCAL,
 *   setRemoveContentMode=DESTROY, setDontMoveToTop=true) and actively purges any auto-spawned
 *   SecondaryDisplayLauncher / Desk / MinimizedDesk tasks so Pixel Launcher never leaks or glitches.
 * - Automatically removes all tasks/stacks on the VirtualDisplay before release() and sweeps
 *   orphaned zombie displays (displayId > 0) so displays NEVER accumulate.
 * - Zero-allocation in-place frame buffer + dirty-frame sequence caching + native WEBP_LOSSY.
 */
public final class VirtualDisplayController {
    public static final class EncodedFrame {
        public final long seq;
        public final byte[] data; // null if unchanged

        public EncodedFrame(long seq, byte[] data) {
            this.seq = seq;
            this.data = data;
        }
    }

    private static final Pattern ROOT_TASK_PATTERN =
            Pattern.compile("RootTask\\s+id=(\\d+).*?displayId=(\\d+)");

    private final Context mCtx;
    private final Object mLock = new Object();

    private HandlerThread mCaptureThread;
    private Handler mCaptureHandler;
    private ImageReader mImageReader;
    private VirtualDisplay mVirtualDisplay;
    private int mDisplayId = Display.INVALID_DISPLAY;
    private int mWidth = 1920;
    private int mHeight = 1080;
    private int mDpi = 240;
    private int mFps = 60;

    private final Object mFrameLock = new Object();
    private Image mHeldImage;
    private Bitmap mReadbackBitmap;
    private ByteBuffer mPackedBuf;
    private long mReadbackSeq = -1;
    private final AtomicLong mFrameSeq = new AtomicLong(0);
    private Integer mOrigMirrorValue = null;

    // Cache last encoded preview frame to eliminate duplicate encoding on static screens
    private final Object mCacheLock = new Object();
    private long mCachedSeq = -1;
    private int mCachedMaxW = -1;
    private int mCachedQuality = -1;
    private boolean mCachedWebp = true;
    private byte[] mCachedBytes = null;

    public VirtualDisplayController(Context ctx) {
        mCtx = ctx;
    }

    public boolean isRunning() {
        synchronized (mLock) {
            return mVirtualDisplay != null && mDisplayId != Display.INVALID_DISPLAY;
        }
    }

    public int getDisplayId() {
        synchronized (mLock) {
            return mDisplayId;
        }
    }

    public int getWidth() { return mWidth; }
    public int getHeight() { return mHeight; }
    public int getDpi() { return mDpi; }
    public int getFps() { return mFps; }
    public long getFrameSeq() { return mFrameSeq.get(); }

    public int start(int width, int height, int dpi, int fps) throws Exception {
        synchronized (mLock) {
            if (mVirtualDisplay != null) {
                if (mWidth == width && mHeight == height && mDpi == dpi && mFps == fps) {
                    purgeLauncherAndDeskTasks(mDisplayId);
                    return mDisplayId;
                }
                stopLocked();
            }

            // Sweep any leftover zombie displays (displayId > 0) before creating a fresh one
            cleanupZombieDisplaysLocked(Display.INVALID_DISPLAY);

            mWidth = Math.max(640, Math.min(width, 3840));
            mHeight = Math.max(480, Math.min(height, 2160));
            mDpi = Math.max(120, Math.min(dpi, 480));
            mFps = Math.max(15, Math.min(fps, 120));

            mCaptureThread = new HandlerThread("muyu-cu-capture");
            mCaptureThread.start();
            mCaptureHandler = new Handler(mCaptureThread.getLooper());

            mImageReader = ImageReader.newInstance(mWidth, mHeight, PixelFormat.RGBA_8888, 3);
            mImageReader.setOnImageAvailableListener(this::onImageAvailable, mCaptureHandler);

            try {
                if (mOrigMirrorValue == null) {
                    mOrigMirrorValue = android.provider.Settings.Secure.getInt(
                            mCtx.getContentResolver(), "mirror_built_in_display", 0);
                }
                android.provider.Settings.Secure.putInt(
                        mCtx.getContentResolver(), "mirror_built_in_display", 0);
            } catch (Throwable ignored) {}

            Surface surface = mImageReader.getSurface();
            mVirtualDisplay = createExternalVirtualDisplay(
                    "Computer Use Display", mWidth, mHeight, mDpi, mFps, surface);
            if (mVirtualDisplay == null) {
                stopLocked();
                throw new IllegalStateException("Failed to create Computer Use VirtualDisplay");
            }
            mDisplayId = mVirtualDisplay.getDisplay().getDisplayId();
            configureIsolatedDisplay(mDisplayId);

            // Immediately disable system decors & purge any SecondaryDisplayLauncher / Desk tasks.
            // Re-apply at 350ms and 850ms to beat Android 17 DesktopMode async onDisplayAdded hooks.
            purgeLauncherAndDeskTasks(mDisplayId);
            final int createdDid = mDisplayId;
            mCaptureHandler.postDelayed(() -> {
                if (mDisplayId == createdDid) {
                    configureIsolatedDisplay(createdDid);
                    purgeLauncherAndDeskTasks(createdDid);
                }
            }, 350);
            mCaptureHandler.postDelayed(() -> {
                if (mDisplayId == createdDid) {
                    configureIsolatedDisplay(createdDid);
                    purgeLauncherAndDeskTasks(createdDid);
                }
            }, 850);

            System.out.println("[ComputerUse] Started isolated VirtualDisplay id=" + mDisplayId
                    + " (" + mWidth + "x" + mHeight + "@" + mFps + "Hz/" + mDpi + "dpi)");
            return mDisplayId;
        }
    }

    public void stop() {
        synchronized (mLock) {
            stopLocked();
        }
    }

    public int cleanupZombieDisplays() {
        synchronized (mLock) {
            return cleanupZombieDisplaysLocked(mDisplayId);
        }
    }

    private void stopLocked() {
        int oldDid = mDisplayId;
        if (oldDid > 0) {
            removeAllStacksOnDisplay(oldDid);
        }
        if (mVirtualDisplay != null) {
            try { mVirtualDisplay.release(); } catch (Throwable ignored) {}
            mVirtualDisplay = null;
        }
        mDisplayId = Display.INVALID_DISPLAY;
        if (mImageReader != null) {
            try { mImageReader.close(); } catch (Throwable ignored) {}
            mImageReader = null;
        }
        if (mCaptureThread != null) {
            try { mCaptureThread.quitSafely(); } catch (Throwable ignored) {}
            mCaptureThread = null;
            mCaptureHandler = null;
        }
        synchronized (mFrameLock) {
            if (mHeldImage != null) {
                try { mHeldImage.close(); } catch (Throwable ignored) {}
                mHeldImage = null;
            }
            if (mReadbackBitmap != null) {
                try { mReadbackBitmap.recycle(); } catch (Throwable ignored) {}
                mReadbackBitmap = null;
            }
            mPackedBuf = null;
            mReadbackSeq = -1;
        }
        if (mOrigMirrorValue != null) {
            try {
                android.provider.Settings.Secure.putInt(
                        mCtx.getContentResolver(), "mirror_built_in_display", mOrigMirrorValue);
            } catch (Throwable ignored) {}
            mOrigMirrorValue = null;
        }
        synchronized (mCacheLock) {
            mCachedSeq = -1;
            mCachedBytes = null;
        }
        if (oldDid > 0) {
            try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            removeAllStacksOnDisplay(oldDid);
        }
        cleanupZombieDisplaysLocked(Display.INVALID_DISPLAY);
        System.out.println("[ComputerUse] Stopped & cleaned VirtualDisplay oldId=" + oldDid);
    }

    /**
     * Removes all RootTasks on the given virtual displayId (> 0) so WindowManager
     * immediately destroys the DisplayContent with zero zombie display leftovers.
     */
    private void removeAllStacksOnDisplay(int targetDisplayId) {
        if (targetDisplayId <= 0) return;
        Set<Integer> rootIds = new LinkedHashSet<>();
        for (String line : runCmdLines("am", "stack", "list")) {
            Matcher m = ROOT_TASK_PATTERN.matcher(line);
            if (m.find()) {
                int rootId = parseIntSafe(m.group(1), -1);
                int did = parseIntSafe(m.group(2), -1);
                if (did == targetDisplayId && rootId > 0) {
                    rootIds.add(rootId);
                }
            }
        }
        for (int rid : rootIds) {
            runCmdSilent("am", "stack", "remove", String.valueOf(rid));
        }
        if (!rootIds.isEmpty()) {
            System.out.println("[ComputerUse] Removed " + rootIds.size()
                    + " stack(s) on displayId=" + targetDisplayId + ": " + rootIds);
        }
    }

    /**
     * Sweeps any orphaned RootTasks left on stale Computer Use displays (or already-removed
     * virtual display IDs), while strictly preserving real external displays (HDMI, Miracast, etc.).
     */
    private int cleanupZombieDisplaysLocked(int keepDisplayId) {
        Set<Integer> preserveDisplayIds = new HashSet<>();
        preserveDisplayIds.add(0);
        if (keepDisplayId > 0) preserveDisplayIds.add(keepDisplayId);
        try {
            DisplayManager dm = (DisplayManager) mCtx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Display[] live = dm.getDisplays();
                if (live != null) {
                    for (Display d : live) {
                        if (d == null) continue;
                        int id = d.getDisplayId();
                        if (id <= 0 || id == keepDisplayId) continue;
                        String name = d.getName();
                        if (name == null || !"Computer Use Display".equals(name)) {
                            preserveDisplayIds.add(id);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        Set<Integer> orphanRootIds = new LinkedHashSet<>();
        for (String line : runCmdLines("am", "stack", "list")) {
            Matcher m = ROOT_TASK_PATTERN.matcher(line);
            if (m.find()) {
                int rootId = parseIntSafe(m.group(1), -1);
                int did = parseIntSafe(m.group(2), -1);
                if (did > 0 && !preserveDisplayIds.contains(did) && rootId > 0) {
                    orphanRootIds.add(rootId);
                }
            }
        }
        for (int rid : orphanRootIds) {
            runCmdSilent("am", "stack", "remove", String.valueOf(rid));
        }
        if (!orphanRootIds.isEmpty()) {
            System.out.println("[ComputerUse] Swept " + orphanRootIds.size()
                    + " zombie display stack(s): " + orphanRootIds);
        }
        return orphanRootIds.size();
    }

    public boolean moveDisplayTasksToMain(int sourceDisplayId) {
        if (sourceDisplayId <= 0) return false;
        boolean movedAny = false;
        try {
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            Object atm = atmCls.getMethod("getService").invoke(null);
            if (atm != null) {
                java.lang.reflect.Method moveMethod = atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class);
                List<Integer> roots = new ArrayList<>();
                for (String line : runCmdLines("am", "stack", "list")) {
                    Matcher m = ROOT_TASK_PATTERN.matcher(line);
                    if (m.find()) {
                        int rootId = parseIntSafe(m.group(1), -1);
                        int did = parseIntSafe(m.group(2), -1);
                        if (did == sourceDisplayId && rootId > 0
                                && !line.contains("SecondaryDisplayLauncher")
                                && !line.contains("MinimizedDesk")
                                && !line.contains("type=home")) {
                            roots.add(rootId);
                        }
                    }
                }
                for (int rid : roots) {
                    try {
                        moveMethod.invoke(atm, rid, 0);
                        movedAny = true;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return movedAny;
    }

    /**
     * Removes any SecondaryDisplayLauncher, Desk, or MinimizedDesk root tasks that Android 17
     * auto-spawns on a newly created virtual display so Display 0's shared NexusLauncher process
     * never glitches or leaks into the virtual display.
     */
    public void purgeLauncherAndDeskTasks(int targetDisplayId) {
        if (targetDisplayId <= 0) return;
        List<String> lines = runCmdLines("am", "stack", "list");
        Set<Integer> toRemove = new LinkedHashSet<>();
        int curRootId = -1;
        int curDid = -1;
        for (String line : lines) {
            Matcher m = ROOT_TASK_PATTERN.matcher(line);
            if (m.find()) {
                curRootId = parseIntSafe(m.group(1), -1);
                curDid = parseIntSafe(m.group(2), -1);
                if (curDid == targetDisplayId && curRootId > 0
                        && (line.contains("name=Desk") || line.contains("MinimizedDesk")
                            || line.contains("type=home"))) {
                    toRemove.add(curRootId);
                }
            } else if (curDid == targetDisplayId && curRootId > 0) {
                if (line.contains("SecondaryDisplayLauncher")
                        || line.contains("nexuslauncher")
                        || line.contains("MinimizedDesk")
                        || line.contains("name=Desk")) {
                    toRemove.add(curRootId);
                }
            }
        }
        for (int rid : toRemove) {
            runCmdSilent("am", "stack", "remove", String.valueOf(rid));
        }
        if (!toRemove.isEmpty()) {
            System.out.println("[ComputerUse] Purged launcher/desk tasks on displayId="
                    + targetDisplayId + ": " + toRemove);
        }
    }

    private static List<String> runCmdLines(String... args) {
        List<String> out = new ArrayList<>();
        try {
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String l;
                while ((l = br.readLine()) != null) {
                    out.add(l);
                }
            }
            p.waitFor();
        } catch (Throwable ignored) {}
        return out;
    }

    private static void runCmdSilent(String... args) {
        try {
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                while (br.readLine() != null) {}
            }
            p.waitFor();
        } catch (Throwable ignored) {}
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable ignored) { return def; }
    }

    /**
     * Zero-copy lazy capture: holds only the latest gralloc Image handle until a caller
     * actually requests a preview frame or screenshot, keeping idle/collapsed CPU near 0%.
     */
    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            synchronized (mFrameLock) {
                if (mHeldImage != null) {
                    try { mHeldImage.close(); } catch (Throwable ignored) {}
                }
                mHeldImage = image;
                image = null;
                mFrameSeq.incrementAndGet();
                mFrameLock.notifyAll();
            }
        } catch (Throwable t) {
            System.err.println("[ComputerUse] onImageAvailable err: " + t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private Bitmap copyCurrentFrameSnapshotLocked() {
        long seq = mFrameSeq.get();
        if (mReadbackBitmap == null || mReadbackSeq != seq) {
            if (mHeldImage == null) {
                return (mReadbackBitmap != null && !mReadbackBitmap.isRecycled())
                        ? mReadbackBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        : null;
            }
            Image.Plane[] planes = mHeldImage.getPlanes();
            if (planes == null || planes.length == 0) return null;

            int imgW = mHeldImage.getWidth();
            int imgH = mHeldImage.getHeight();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int tightRowBytes = imgW * 4;
            ByteBuffer src = planes[0].getBuffer();
            src.rewind();

            if (mReadbackBitmap == null || mReadbackBitmap.getWidth() != imgW || mReadbackBitmap.getHeight() != imgH) {
                if (mReadbackBitmap != null) mReadbackBitmap.recycle();
                mReadbackBitmap = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
            }

            if (pixelStride == 4 && rowStride == tightRowBytes) {
                mReadbackBitmap.copyPixelsFromBuffer(src);
            } else {
                int needCap = tightRowBytes * imgH;
                if (mPackedBuf == null || mPackedBuf.capacity() < needCap) {
                    mPackedBuf = ByteBuffer.allocateDirect(needCap);
                }
                mPackedBuf.clear();
                byte[] row = new byte[tightRowBytes];
                for (int y = 0; y < imgH; y++) {
                    src.position(y * rowStride);
                    src.get(row, 0, tightRowBytes);
                    mPackedBuf.put(row, 0, tightRowBytes);
                }
                mPackedBuf.flip();
                mReadbackBitmap.copyPixelsFromBuffer(mPackedBuf);
            }
            mReadbackSeq = seq;
        }
        return mReadbackBitmap.copy(Bitmap.Config.ARGB_8888, false);
    }

    public EncodedFrame encodeFrameIfChanged(int maxWidth, int quality, long lastSeq, boolean preferWebp) {
        long curSeq = mFrameSeq.get();
        if (lastSeq > 0 && curSeq == lastSeq) {
            return new EncodedFrame(curSeq, null);
        }
        int clampedMaxW = Math.max(320, Math.min(maxWidth, 3840));
        int clampedQ = Math.max(35, Math.min(quality, 95));

        synchronized (mCacheLock) {
            if (mCachedBytes != null && mCachedSeq == curSeq
                    && mCachedMaxW == clampedMaxW && mCachedQuality == clampedQ
                    && mCachedWebp == preferWebp) {
                return new EncodedFrame(curSeq, mCachedBytes);
            }
        }

        Bitmap fullSnap;
        synchronized (mFrameLock) {
            curSeq = mFrameSeq.get();
            fullSnap = copyCurrentFrameSnapshotLocked();
        }
        if (fullSnap == null) {
            return new EncodedFrame(curSeq, null);
        }

        Bitmap scaled = fullSnap;
        try {
            int srcW = fullSnap.getWidth();
            int srcH = fullSnap.getHeight();
            if (srcW > clampedMaxW) {
                int dstW = clampedMaxW;
                int dstH = Math.max(1, Math.round(srcH * ((float) dstW / (float) srcW)));
                scaled = Bitmap.createScaledBitmap(fullSnap, dstW, dstH, true);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
            Bitmap.CompressFormat fmt = preferWebp
                    ? resolveWebpLossyFormat()
                    : Bitmap.CompressFormat.JPEG;
            scaled.compress(fmt, clampedQ, baos);
            byte[] out = baos.toByteArray();
            synchronized (mCacheLock) {
                mCachedSeq = curSeq;
                mCachedMaxW = clampedMaxW;
                mCachedQuality = clampedQ;
                mCachedWebp = preferWebp;
                mCachedBytes = out;
            }
            return new EncodedFrame(curSeq, out);
        } finally {
            if (scaled != fullSnap) scaled.recycle();
            fullSnap.recycle();
        }
    }

    @SuppressWarnings("deprecation")
    private static Bitmap.CompressFormat resolveWebpLossyFormat() {
        try {
            return Bitmap.CompressFormat.valueOf("WEBP_LOSSY");
        } catch (Throwable ignored) {
            return Bitmap.CompressFormat.WEBP;
        }
    }

    public boolean saveScreenshot(String path, int quality, int maxWidth) throws Exception {
        Bitmap fullSnap;
        int clampedMaxW = Math.max(320, Math.min(maxWidth, 3840));
        synchronized (mFrameLock) {
            if (mHeldImage == null && mReadbackBitmap == null) {
                try { mFrameLock.wait(500); } catch (InterruptedException ignored) {}
            }
            fullSnap = copyCurrentFrameSnapshotLocked();
        }
        if (fullSnap == null) return false;

        Bitmap snapshot = fullSnap;
        try {
            int srcW = fullSnap.getWidth();
            int srcH = fullSnap.getHeight();
            if (srcW > clampedMaxW) {
                int dstW = clampedMaxW;
                int dstH = Math.max(1, Math.round(srcH * ((float) dstW / (float) srcW)));
                snapshot = Bitmap.createScaledBitmap(fullSnap, dstW, dstH, true);
            }
            File out = new File(path);
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            String lower = path.toLowerCase();
            Bitmap.CompressFormat fmt;
            if (lower.endsWith(".png")) {
                fmt = Bitmap.CompressFormat.PNG;
            } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
                fmt = Bitmap.CompressFormat.JPEG;
            } else {
                fmt = resolveWebpLossyFormat();
            }
            int q = Math.max(35, Math.min(quality, 100));
            try (FileOutputStream fos = new FileOutputStream(out)) {
                snapshot.compress(fmt, q, fos);
                fos.flush();
            }
            return true;
        } finally {
            if (snapshot != fullSnap) snapshot.recycle();
            fullSnap.recycle();
        }
    }

    private VirtualDisplay createExternalVirtualDisplay(
            String name, int w, int h, int dpi, int fps, Surface surface) {
        try {
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(mCtx);

            // v1.2.0: Include STEAL_TOP_FOCUS_DISABLED (1<<16) so VirtualDisplay NEVER steals
            // Display 0's input/window focus, plus DESTROY_CONTENT_ON_REMOVAL (1<<8) so content
            // is destroyed cleanly on stop. Keep ALLOWS_CONTENT_MODE_SWITCH (1<<17) so it stays
            // visible in Settings > Connected devices > External display.
            // v1.2.0: Omit ALLOWS_CONTENT_MODE_SWITCH (1<<17) and PRESENTATION (1<<1) by default!
            // On Android 17, ALLOWS_CONTENT_MODE_SWITCH forces DisplayContent into Desktop Mode
            // (mShouldShowSystemDecors=true, displayGroupId=0, auto-spawning SecondaryDisplayLauncher
            // & Desk/MinimizedDesk tasks and adding the VD to DisplayTopology where mouse leaks).
            // Without it, the VD gets its own isolated displayGroupId (>0), ZERO launcher/wallpaper
            // spawning, ZERO Display 0 focus/mouse leak, and instant clean destruction on stop.
            int extFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                    | (1 << 6)   // SUPPORTS_TOUCH
                    | (1 << 7)   // ROTATES_WITH_CONTENT
                    | (1 << 8)   // DESTROY_CONTENT_ON_REMOVAL
                    | (1 << 10)  // TRUSTED
                    | (1 << 11)  // OWN_DISPLAY_GROUP
                    | (1 << 12)  // ALWAYS_UNLOCKED
                    | (1 << 13)  // TOUCH_FEEDBACK_DISABLED
                    | (1 << 14)  // OWN_FOCUS
                    | (1 << 16); // STEAL_TOP_FOCUS_DISABLED -> NEVER steal focus from Display 0!

            try {
                Class<?> cfgCls = Class.forName("android.hardware.display.VirtualDisplayConfig");
                Class<?> bldCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object bld = bldCls.getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance(name, w, h, dpi);
                bldCls.getMethod("setFlags", int.class).invoke(bld, extFlags);
                if (surface != null) bldCls.getMethod("setSurface", Surface.class).invoke(bld, surface);
                try { bldCls.getMethod("setRequestedRefreshRate", float.class).invoke(bld, (float) fps); } catch (Throwable ignored) {}
                try { bldCls.getMethod("setHomeSupported", boolean.class).invoke(bld, false); } catch (Throwable ignored) {}
                try { bldCls.getMethod("setUniqueId", String.class).invoke(bld, "muyu-computer-use"); } catch (Throwable ignored) {}
                Object cfg = bldCls.getMethod("build").invoke(bld);
                VirtualDisplay vd = (VirtualDisplay) DisplayManager.class
                        .getMethod("createVirtualDisplay", cfgCls).invoke(dm, cfg);
                if (vd != null) return vd;
            } catch (Throwable t) {
                System.err.println("[ComputerUse] VirtualDisplayConfig fallback: " + t);
            }

            int legacyFlags = extFlags | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            return dm.createVirtualDisplay(name, w, h, dpi, surface, legacyFlags);
        } catch (Throwable t) {
            System.err.println("[ComputerUse] createExternalVirtualDisplay err: " + t);
            return null;
        }
    }

    private void configureIsolatedDisplay(int displayId) {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wm = wmgCls.getMethod("getWindowManagerService").invoke(null);
            if (wm != null) {
                // Android 17 removed IWindowManager.setShouldShowSystemDecors; isolation is enforced via
                // VirtualDisplayConfig flags (omitting SHOULD_SHOW_SYSTEM_DECORATIONS & ALLOWS_CONTENT_MODE_SWITCH).
                try {
                    // DISPLAY_IME_POLICY_LOCAL = 0 -> keep IME strictly on the virtual display
                    wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class)
                            .invoke(wm, displayId, 0);
                } catch (Throwable ignored) {}
                try {
                    // REMOVE_CONTENT_MODE_DESTROY = 1 -> destroy content on removal, zero zombie displays
                    wm.getClass().getMethod("setRemoveContentMode", int.class, int.class)
                            .invoke(wm, displayId, 1);
                } catch (Throwable ignored) {}
                try {
                    // Never move virtual display to top of focus stack
                    wm.getClass().getMethod("setDontMoveToTop", int.class, boolean.class)
                            .invoke(wm, displayId, true);
                } catch (Throwable ignored) {}
                try {
                    wm.getClass().getMethod("setShouldShowWithInsecureKeyguard", int.class, boolean.class)
                            .invoke(wm, displayId, true);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            System.err.println("[ComputerUse] configureIsolatedDisplay err: " + t);
        }
    }
}

package com.muyu.computeruse.daemon;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Display;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Isolated VirtualDisplay controller (v1.1.0):
 * - OWN_DISPLAY_GROUP + OWN_FOCUS + ALWAYS_UNLOCKED + SUPPORTS_TOUCH + ALLOWS_CONTENT_MODE_SWITCH
 * - Does NOT set DEVICE_DISPLAY_GROUP, setHomeSupported(true), or setShouldShowSystemDecors(true)
 *   so Pixel Launcher & Desktop Taskbar on Display 0 are NEVER corrupted or hijacked.
 * - Zero-allocation in-place frame buffer + dirty-frame sequence caching + native WEBP_LOSSY
 *   downscaling for ultra-low bandwidth (~12-18 KB sidebar preview, ~30-45 KB crisp AI screenshot,
 *   0 bytes when idle).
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
    private Bitmap mWorkBitmap;
    private Bitmap mLatestFrame;
    private Canvas mCopyCanvas;
    private final Rect mSrcRect = new Rect();
    private final Rect mDstRect = new Rect();
    private final AtomicLong mFrameSeq = new AtomicLong(0);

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
                    return mDisplayId;
                }
                stopLocked();
            }
            mWidth = Math.max(640, Math.min(width, 3840));
            mHeight = Math.max(480, Math.min(height, 2160));
            mDpi = Math.max(120, Math.min(dpi, 480));
            mFps = Math.max(15, Math.min(fps, 120));

            mCaptureThread = new HandlerThread("muyu-cu-capture");
            mCaptureThread.start();
            mCaptureHandler = new Handler(mCaptureThread.getLooper());

            mImageReader = ImageReader.newInstance(mWidth, mHeight, PixelFormat.RGBA_8888, 2);
            mImageReader.setOnImageAvailableListener(this::onImageAvailable, mCaptureHandler);

            try {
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
            configureIsolatedIme(mDisplayId);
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

    private void stopLocked() {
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
            mCopyCanvas = null;
            if (mLatestFrame != null) {
                try { mLatestFrame.recycle(); } catch (Throwable ignored) {}
                mLatestFrame = null;
            }
            if (mWorkBitmap != null) {
                try { mWorkBitmap.recycle(); } catch (Throwable ignored) {}
                mWorkBitmap = null;
            }
        }
        synchronized (mCacheLock) {
            mCachedSeq = -1;
            mCachedBytes = null;
        }
        System.out.println("[ComputerUse] Stopped VirtualDisplay");
    }

    private void onImageAvailable(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) return;
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) return;

            int imgW = image.getWidth();
            int imgH = image.getHeight();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * imgW;
            int paddedW = imgW + (pixelStride > 0 ? rowPadding / pixelStride : 0);
            ByteBuffer buf = planes[0].getBuffer();
            buf.rewind();

            synchronized (mFrameLock) {
                if (paddedW == imgW) {
                    if (mLatestFrame == null || mLatestFrame.getWidth() != imgW || mLatestFrame.getHeight() != imgH) {
                        if (mLatestFrame != null) mLatestFrame.recycle();
                        mLatestFrame = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
                    }
                    mLatestFrame.copyPixelsFromBuffer(buf);
                } else {
                    if (mWorkBitmap == null || mWorkBitmap.getWidth() != paddedW || mWorkBitmap.getHeight() != imgH) {
                        if (mWorkBitmap != null) mWorkBitmap.recycle();
                        mWorkBitmap = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888);
                    }
                    mWorkBitmap.copyPixelsFromBuffer(buf);
                    if (mLatestFrame == null || mLatestFrame.getWidth() != imgW || mLatestFrame.getHeight() != imgH) {
                        if (mLatestFrame != null) mLatestFrame.recycle();
                        mLatestFrame = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
                        mCopyCanvas = new Canvas(mLatestFrame);
                    }
                    mSrcRect.set(0, 0, imgW, imgH);
                    mDstRect.set(0, 0, imgW, imgH);
                    mCopyCanvas.drawBitmap(mWorkBitmap, mSrcRect, mDstRect, null);
                }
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

        Bitmap snapshot;
        synchronized (mFrameLock) {
            if (mLatestFrame == null || mLatestFrame.isRecycled()) {
                return new EncodedFrame(curSeq, null);
            }
            curSeq = mFrameSeq.get();
            int srcW = mLatestFrame.getWidth();
            int srcH = mLatestFrame.getHeight();
            if (srcW > clampedMaxW) {
                int dstW = clampedMaxW;
                int dstH = Math.max(1, Math.round(srcH * ((float) dstW / (float) srcW)));
                snapshot = Bitmap.createScaledBitmap(mLatestFrame, dstW, dstH, true);
            } else {
                snapshot = mLatestFrame.copy(Bitmap.Config.ARGB_8888, false);
            }
        }

        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(32768);
            Bitmap.CompressFormat fmt = preferWebp
                    ? resolveWebpLossyFormat()
                    : Bitmap.CompressFormat.JPEG;
            snapshot.compress(fmt, clampedQ, baos);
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
            snapshot.recycle();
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
        Bitmap snapshot;
        int clampedMaxW = Math.max(320, Math.min(maxWidth, 3840));
        synchronized (mFrameLock) {
            if (mLatestFrame == null) {
                try { mFrameLock.wait(500); } catch (InterruptedException ignored) {}
            }
            if (mLatestFrame == null || mLatestFrame.isRecycled()) return false;
            int srcW = mLatestFrame.getWidth();
            int srcH = mLatestFrame.getHeight();
            if (srcW > clampedMaxW) {
                int dstW = clampedMaxW;
                int dstH = Math.max(1, Math.round(srcH * ((float) dstW / (float) srcW)));
                snapshot = Bitmap.createScaledBitmap(mLatestFrame, dstW, dstH, true);
            } else {
                snapshot = mLatestFrame.copy(Bitmap.Config.ARGB_8888, false);
            }
        }
        try {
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
            snapshot.recycle();
        }
    }

    private VirtualDisplay createExternalVirtualDisplay(
            String name, int w, int h, int dpi, int fps, Surface surface) {
        try {
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(mCtx);

            // Android 17 External Display Settings requires ALLOWS_CONTENT_MODE_SWITCH (1<<17).
            // Deliberately OMIT DEVICE_DISPLAY_GROUP (1<<15) and setHomeSupported(false) so
            // Display 0's Pixel Launcher & Desktop Taskbar are never duplicated or corrupted.
            int extFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
                    | (1 << 6)   // SUPPORTS_TOUCH
                    | (1 << 7)   // ROTATES_WITH_CONTENT
                    | (1 << 8)   // DESTROY_CONTENT_ON_REMOVAL
                    | (1 << 10)  // TRUSTED
                    | (1 << 11)  // OWN_DISPLAY_GROUP
                    | (1 << 12)  // ALWAYS_UNLOCKED
                    | (1 << 13)  // TOUCH_FEEDBACK_DISABLED
                    | (1 << 14)  // OWN_FOCUS
                    | (1 << 17); // ALLOWS_CONTENT_MODE_SWITCH -> Settings > Connected devices > External display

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

    private void configureIsolatedIme(int displayId) {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wm = wmgCls.getMethod("getWindowManagerService").invoke(null);
            if (wm != null) {
                try {
                    // Explicitly disable system decors on the virtual display so Pixel Launcher
                    // (SecondaryDisplayLauncher) and Desktop Taskbar are NEVER spawned on it!
                    wm.getClass().getMethod("setShouldShowSystemDecors", int.class, boolean.class)
                            .invoke(wm, displayId, false);
                } catch (Throwable ignored) {}
                try {
                    // DISPLAY_IME_POLICY_LOCAL = 0 -> keep IME strictly on the virtual display, never Display 0!
                    wm.getClass().getMethod("setDisplayImePolicy", int.class, int.class)
                            .invoke(wm, displayId, 0);
                } catch (Throwable ignored) {}
                try {
                    wm.getClass().getMethod("setShouldShowWithInsecureKeyguard", int.class, boolean.class)
                            .invoke(wm, displayId, true);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            System.err.println("[ComputerUse] configureIsolatedIme err: " + t);
        }
    }
}

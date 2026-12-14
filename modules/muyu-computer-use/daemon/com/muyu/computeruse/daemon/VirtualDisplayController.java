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

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * Manages an isolated VirtualDisplay for Computer Use on Android 17 (PixelOS 17):
 * - Isolated OWN_DISPLAY_GROUP + OWN_FOCUS + ALWAYS_UNLOCKED + SUPPORTS_TOUCH
 * - Appears in Settings > Connected devices > External display (ALLOWS_CONTENT_MODE_SWITCH)
 * - Captures frames continuously via ImageReader with zero interruption to Display 0.
 */
public final class VirtualDisplayController {
    public interface FrameListener {
        void onFrameUpdated(Bitmap frame);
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
    private Bitmap mLatestFrame;
    private Bitmap mWorkBitmap;
    private volatile boolean mPreviewActive = false;
    private volatile long mLastPreviewPushMs = 0;
    private volatile FrameListener mFrameListener;

    public VirtualDisplayController(Context ctx) {
        mCtx = ctx;
    }

    public void setFrameListener(FrameListener listener) {
        mFrameListener = listener;
    }

    public void setPreviewActive(boolean active) {
        mPreviewActive = active;
        if (active) {
            Bitmap snap = copyLatestFrame();
            FrameListener l = mFrameListener;
            if (snap != null && l != null) {
                l.onFrameUpdated(snap);
            }
        }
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

            mImageReader = ImageReader.newInstance(mWidth, mHeight, PixelFormat.RGBA_8888, 3);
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
            enableDisplayDecorationsAndIme(mDisplayId);
            System.out.println("[ComputerUse] Started VirtualDisplay id=" + mDisplayId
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
            if (mLatestFrame != null) {
                try { mLatestFrame.recycle(); } catch (Throwable ignored) {}
                mLatestFrame = null;
            }
            if (mWorkBitmap != null) {
                try { mWorkBitmap.recycle(); } catch (Throwable ignored) {}
                mWorkBitmap = null;
            }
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

            Bitmap previewCopy = null;
            long now = System.currentTimeMillis();
            boolean shouldPushPreview = mPreviewActive && (now - mLastPreviewPushMs >= 66);

            synchronized (mFrameLock) {
                if (mWorkBitmap == null || mWorkBitmap.getWidth() != paddedW || mWorkBitmap.getHeight() != imgH) {
                    if (mWorkBitmap != null) mWorkBitmap.recycle();
                    mWorkBitmap = Bitmap.createBitmap(paddedW, imgH, Bitmap.Config.ARGB_8888);
                }
                mWorkBitmap.copyPixelsFromBuffer(buf);

                if (mLatestFrame != null && (mLatestFrame.getWidth() != imgW || mLatestFrame.getHeight() != imgH)) {
                    mLatestFrame.recycle();
                    mLatestFrame = null;
                }
                if (paddedW == imgW) {
                    if (mLatestFrame == null) {
                        mLatestFrame = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888);
                    }
                    // Copy pixels via Canvas/direct bitmap copy
                    mLatestFrame = mWorkBitmap.copy(Bitmap.Config.ARGB_8888, false);
                } else {
                    mLatestFrame = Bitmap.createBitmap(mWorkBitmap, 0, 0, imgW, imgH);
                }
                if (shouldPushPreview && mLatestFrame != null) {
                    mLastPreviewPushMs = now;
                    previewCopy = mLatestFrame;
                }
                mFrameLock.notifyAll();
            }

            if (previewCopy != null) {
                FrameListener l = mFrameListener;
                if (l != null) l.onFrameUpdated(previewCopy);
            }
        } catch (Throwable t) {
            System.err.println("[ComputerUse] onImageAvailable err: " + t);
        } finally {
            if (image != null) {
                try { image.close(); } catch (Throwable ignored) {}
            }
        }
    }

    public Bitmap copyLatestFrame() {
        synchronized (mFrameLock) {
            if (mLatestFrame == null || mLatestFrame.isRecycled()) return null;
            return mLatestFrame;
        }
    }

    public byte[] encodeLatestFrameJpeg(int quality) {
        Bitmap bmp;
        synchronized (mFrameLock) {
            bmp = (mLatestFrame != null && !mLatestFrame.isRecycled())
                    ? mLatestFrame.copy(Bitmap.Config.ARGB_8888, false)
                    : null;
        }
        if (bmp == null) return null;
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(65536);
            bmp.compress(Bitmap.CompressFormat.JPEG, Math.max(40, Math.min(quality, 95)), baos);
            return baos.toByteArray();
        } finally {
            bmp.recycle();
        }
    }

    public boolean saveScreenshot(String path, int quality) throws Exception {
        Bitmap bmp;
        synchronized (mFrameLock) {
            if (mLatestFrame == null) {
                try { mFrameLock.wait(400); } catch (InterruptedException ignored) {}
            }
            bmp = (mLatestFrame != null && !mLatestFrame.isRecycled())
                    ? mLatestFrame.copy(Bitmap.Config.ARGB_8888, false)
                    : null;
        }
        if (bmp == null) return false;
        try {
            File out = new File(path);
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            Bitmap.CompressFormat fmt = path.toLowerCase().endsWith(".png")
                    ? Bitmap.CompressFormat.PNG
                    : Bitmap.CompressFormat.JPEG;
            int q = Math.max(30, Math.min(quality, 100));
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(fmt, q, fos);
                fos.flush();
            }
            return true;
        } finally {
            bmp.recycle();
        }
    }

    private VirtualDisplay createExternalVirtualDisplay(
            String name, int w, int h, int dpi, int fps, Surface surface) {
        try {
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            DisplayManager dm = ctor.newInstance(mCtx);

            // Android 17 External Display Settings requires Display.FLAG_ALLOWS_CONTENT_MODE_SWITCH (0x8000),
            // granted via VIRTUAL_DISPLAY_FLAG_ALLOWS_CONTENT_MODE_SWITCH (1<<17) when
            // OWN_CONTENT_ONLY (1<<3) and SHOULD_SHOW_SYSTEM_DECORATIONS (1<<9) are NOT set.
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
                    | (1 << 15)  // DEVICE_DISPLAY_GROUP
                    | (1 << 17); // ALLOWS_CONTENT_MODE_SWITCH -> Settings > Connected devices > External display

            try {
                Class<?> cfgCls = Class.forName("android.hardware.display.VirtualDisplayConfig");
                Class<?> bldCls = Class.forName("android.hardware.display.VirtualDisplayConfig$Builder");
                Object bld = bldCls.getConstructor(String.class, int.class, int.class, int.class)
                        .newInstance(name, w, h, dpi);
                bldCls.getMethod("setFlags", int.class).invoke(bld, extFlags);
                if (surface != null) bldCls.getMethod("setSurface", Surface.class).invoke(bld, surface);
                try { bldCls.getMethod("setRequestedRefreshRate", float.class).invoke(bld, (float) fps); } catch (Throwable ignored) {}
                try { bldCls.getMethod("setHomeSupported", boolean.class).invoke(bld, true); } catch (Throwable ignored) {}
                try { bldCls.getMethod("setUniqueId", String.class).invoke(bld, "muyu-computer-use"); } catch (Throwable ignored) {}
                Object cfg = bldCls.getMethod("build").invoke(bld);
                VirtualDisplay vd = (VirtualDisplay) DisplayManager.class
                        .getMethod("createVirtualDisplay", cfgCls).invoke(dm, cfg);
                if (vd != null) return vd;
            } catch (Throwable t) {
                System.err.println("[ComputerUse] VirtualDisplayConfig fallback: " + t);
            }

            int legacyFlags = extFlags | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | (1 << 9);
            return dm.createVirtualDisplay(name, w, h, dpi, surface, legacyFlags);
        } catch (Throwable t) {
            System.err.println("[ComputerUse] createExternalVirtualDisplay err: " + t);
            return null;
        }
    }

    private void enableDisplayDecorationsAndIme(int displayId) {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wm = wmgCls.getMethod("getWindowManagerService").invoke(null);
            if (wm != null) {
                try {
                    wm.getClass().getMethod("setShouldShowSystemDecors", int.class, boolean.class)
                            .invoke(wm, displayId, true);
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
            System.err.println("[ComputerUse] enableDisplayDecorationsAndIme err: " + t);
        }
    }
}

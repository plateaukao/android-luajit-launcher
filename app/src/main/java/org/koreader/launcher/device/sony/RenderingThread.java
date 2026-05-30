package org.koreader.launcher.device.sony;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.util.Log;
import android.view.SurfaceHolder;

/**
 * Coalescing render thread for {@link StylusView}, port of sony_draw's
 * RenderingThread. Decouples the touch-event rate (~100 Hz) from EPD
 * waveform rate (~8 Hz DU). Without this, every MOTION event posts a
 * buffer and lockCanvas eventually blocks waiting for the BufferQueue
 * to drain against the slow EPD — that's the "delay after 3 strokes"
 * symptom.
 *
 * Contract:
 *   - The input thread rasterizes segments straight into a bitmap (owned
 *     by StylusView) and calls {@link #invalidate(Rect)} +
 *     {@link #requestRender()}. Both are non-blocking.
 *   - This thread sits in wait() until something is requested, then
 *     drains the pending dirty rect, locks the surface (blocks if EPD
 *     hasn't released a buffer yet), composites the bitmap, and posts.
 *     New input events arriving during a lockCanvas wait just keep
 *     painting the bitmap and growing the pending dirty rect; we render
 *     them together on the next iteration.
 *   - {@link #requestClear()} schedules an SRC-blit of the bitmap
 *     (which the caller has already wiped to transparent) so the
 *     surface ends up alpha-0 in the area we touched.
 */
public class RenderingThread extends Thread {
    private static final String TAG = "RenderingThread";

    private final SurfaceHolder mHolder;
    private final Bitmap mStrokeBitmap;
    private final Paint mClearPaint;

    private final Rect mPendingDirty = new Rect();
    private final Rect mAccumulatedDirty = new Rect();

    private boolean mExit;
    private boolean mRenderRequested;
    private boolean mClearRequested;

    public RenderingThread(SurfaceHolder holder, Bitmap strokeBitmap) {
        super("StylusRender");
        mHolder = holder;
        mStrokeBitmap = strokeBitmap;
        mClearPaint = new Paint();
        mClearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
    }

    /** Add a dirty rect to the pending batch. Does not block, does not wake. */
    public synchronized void invalidate(Rect r) {
        if (r == null || r.isEmpty()) return;
        mPendingDirty.union(r);
        mAccumulatedDirty.union(r);
    }

    /** Signal that there's work to render. Coalesces with previous wakes. */
    public synchronized void requestRender() {
        mRenderRequested = true;
        notify();
    }

    /**
     * Schedule an SRC-mode blit of the (presumably-cleared) stroke bitmap
     * over everything we've ever drawn this session. The caller must have
     * wiped the bitmap to transparent before invoking this.
     */
    public synchronized void requestClear() {
        mClearRequested = true;
        notify();
    }

    public synchronized void exit() {
        mExit = true;
        notify();
    }

    @Override public void run() {
        while (true) {
            Rect dirty;
            boolean clear;
            synchronized (this) {
                while (!mExit && !mRenderRequested && !mClearRequested) {
                    try { wait(); } catch (InterruptedException ignored) { return; }
                }
                if (mExit) return;
                if (mClearRequested) {
                    clear = true;
                    dirty = new Rect(mAccumulatedDirty);
                    mAccumulatedDirty.setEmpty();
                    mPendingDirty.setEmpty();
                    mClearRequested = false;
                    mRenderRequested = false;
                } else {
                    clear = false;
                    dirty = new Rect(mPendingDirty);
                    mPendingDirty.setEmpty();
                    mRenderRequested = false;
                }
            }

            if (dirty.isEmpty()) continue;
            if (clear) {
                drawClear(dirty);
            } else {
                drawDelta(dirty);
            }
        }
    }

    private void drawDelta(Rect dirty) {
        if (mStrokeBitmap.isRecycled()) return;
        Canvas c = EpdHelper.lockCanvas(mHolder, dirty,
                EinkMode.UPDATE_MODE_NOWAIT_NOCONVERT_DU_SP1_IGNORE);
        if (c == null) {
            Log.w(TAG, "lockCanvas(DU) returned null");
            return;
        }
        try {
            // Wipe the dirty rect's alpha, then SRC_OVER the matching slice
            // of mStrokeBitmap. Source rect bound is the dirty area so we
            // don't scan the whole bitmap.
            c.drawColor(0, PorterDuff.Mode.CLEAR);
            c.drawBitmap(mStrokeBitmap, dirty, dirty, null);
        } finally {
            mHolder.unlockCanvasAndPost(c);
        }
    }

    private void drawClear(Rect dirty) {
        if (mStrokeBitmap.isRecycled()) return;
        Canvas c = EpdHelper.lockCanvas(mHolder, dirty,
                EinkMode.UPDATE_MODE_NOWAIT_NOCONVERT_DU_SP1_IGNORE);
        if (c == null) {
            Log.w(TAG, "lockCanvas(clear) returned null");
            return;
        }
        try {
            // SRC replaces the surface region with the (already-cleared)
            // bitmap's content → alpha=0 → page below shows through.
            c.drawBitmap(mStrokeBitmap, 0, 0, mClearPaint);
        } finally {
            mHolder.unlockCanvasAndPost(c);
        }
    }
}

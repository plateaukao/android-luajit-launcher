package org.koreader.launcher.device.sony;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.util.ArrayList;
import java.util.List;

/**
 * Sony DPT stylus overlay SurfaceView, port of sony_draw.StylusView.
 *
 * Stacked above KOReader's NativeSurfaceView via setZOrderMediaOverlay so
 * this Surface is NOT bound to ANativeWindow — SurfaceHolder.lockCanvas
 * works here, unlike on the primary native surface.
 *
 * Per stroke segment:
 *   1. DHW kernel paints stylus pixels directly into the EPD framebuffer.
 *   2. We rasterise the same segment into mStrokeBitmap (ARGB, alpha-keyed).
 *   3. We lockCanvas(dirty, UPDATE_MODE_NOWAIT_NOCONVERT_DU_SP1_IGNORE) and
 *      drawBitmap(strokeBitmap). NOCONVERT + SP1_IGNORE tell Sony's EPD path
 *      to preserve DHW pixels while applying the DU waveform to our changes.
 *   4. On pen-up, lockCanvas(dirty, NOWAIT_GC16_PARTIAL_SP1_IGNORE) cleans
 *      the touched region to 16-grey.
 */
public class StylusView extends SurfaceView implements SurfaceHolder.Callback {
    private static final String TAG = "StylusView";

    private float mPenWidthPx = 2f;
    private static final float ERASER_RADIUS_PX = 5f;

    private Bitmap mStrokeBitmap;
    private Canvas mStrokeCanvas;
    private final Paint mPenPaint = new Paint();
    private final Paint mEraserOutline = new Paint();
    private final Path mPolyPath = new Path();
    private boolean mSurfaceAlive;
    private RenderingThread mRenderer;

    // Per-stroke state
    private boolean mInStroke;
    private boolean mErasing;
    private float mPrevX = -1f;
    private float mPrevY = -1f;
    /**
     * Union of every dirty rect we've ever pushed since the last clear() —
     * NOT reset on stroke-end. clear() needs to wipe all accumulated strokes,
     * not just the most recent one.
     */
    private final Rect mAccumulatedBounds = new Rect();
    private final List<PointF> mCurrentPoints = new ArrayList<>();
    private StrokeListener mStrokeListener;

    public StylusView(Context context) { super(context); init(context); }
    public StylusView(Context context, AttributeSet a) { super(context, a); init(context); }

    private void init(Context context) {
        // libSystemUtil.so must be in the process before any DHW reflection
        // call; without it Sony's framework SystemUtil class is reachable
        // but its native methods throw UnsatisfiedLinkError silently.
        SonySystemUtilLoader.INSTANCE.ensureLoaded(context);
        getHolder().addCallback(this);
        mPenPaint.setStyle(Paint.Style.FILL);
        mPenPaint.setColor(0xFF000000);
        mPenPaint.setAntiAlias(false);
        mPenPaint.setDither(false);
        mEraserOutline.setStyle(Paint.Style.STROKE);
        mEraserOutline.setStrokeWidth(2f);
        mEraserOutline.setColor(0xFF000000);
        mEraserOutline.setAntiAlias(false);
    }

    public interface StrokeListener {
        /** Fired on every pen-up with the completed stroke's points (screen px). */
        void onStrokeFinished(List<PointF> points);
    }
    public void setStrokeListener(StrokeListener l) { mStrokeListener = l; }

    /** Pen thickness used by the per-segment NOCONVERT_DU render path. */
    public void setPenWidth(float widthPx) {
        mPenWidthPx = Math.max(1f, widthPx);
    }

    /**
     * Wipe all accumulated strokes — both the offscreen bitmap and the
     * visible surface. Called from KOReader's debounced commit after the
     * page has been redrawn with strokes baked in, so the overlay no longer
     * needs to hold them.
     */
    public void clear() {
        mCurrentPoints.clear();
        if (mStrokeCanvas != null) mStrokeCanvas.drawColor(0, PorterDuff.Mode.CLEAR);
        mAccumulatedBounds.setEmpty();
        if (mRenderer != null) mRenderer.requestClear();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "surfaceCreated");
        mSurfaceAlive = true;
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        Log.i(TAG, "surfaceChanged " + w + "x" + h);
        // Stop the old renderer (if any) before swapping bitmaps — the
        // thread holds a reference to the old bitmap and would write into
        // it after recycle() otherwise.
        stopRenderer();
        if (mStrokeBitmap != null) mStrokeBitmap.recycle();
        mStrokeBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        mStrokeCanvas = new Canvas(mStrokeBitmap);
        mStrokeCanvas.drawColor(0, PorterDuff.Mode.CLEAR);
        mRenderer = new RenderingThread(holder, mStrokeBitmap);
        mRenderer.start();
        registerDirectHandwriteArea();
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "surfaceDestroyed");
        mSurfaceAlive = false;
        DirectHandwriting.clearAllowArea();
        DirectHandwriting.disable();
        stopRenderer();
        if (mStrokeBitmap != null) { mStrokeBitmap.recycle(); mStrokeBitmap = null; }
        mStrokeCanvas = null;
    }

    private void stopRenderer() {
        if (mRenderer != null) {
            mRenderer.exit();
            try { mRenderer.join(500); } catch (InterruptedException ignored) {}
            mRenderer = null;
        }
    }

    private void registerDirectHandwriteArea() {
        Rect global = new Rect();
        if (!getGlobalVisibleRect(global)) return;
        // notable / sony_draw both pass 4 here even when their pen baseline
        // is 2px — DHW seems to need a minimum width to paint visibly.
        DirectHandwriting.setAllowArea(global, 4, 0);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int idx = event.getActionIndex();
        int toolType = event.getToolType(idx);
        if (toolType != MotionEvent.TOOL_TYPE_STYLUS && toolType != MotionEvent.TOOL_TYPE_ERASER) {
            return true;
        }
        boolean erase = toolType == MotionEvent.TOOL_TYPE_ERASER
                || (event.getButtonState() & MotionEvent.BUTTON_TERTIARY) != 0;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            int hist = event.getHistorySize();
            for (int i = 0; i < hist; i++) {
                injectStylusEvent(MotionEvent.ACTION_MOVE,
                        event.getHistoricalX(idx, i),
                        event.getHistoricalY(idx, i),
                        erase);
            }
        }
        injectStylusEvent(action, event.getX(idx), event.getY(idx), erase);
        return true;
    }

    /** Per-sample entry point — called from Lua's input thread via JNI. */
    public void injectStylusEvent(int action, float x, float y, boolean erase) {
        if (mStrokeCanvas == null || mStrokeBitmap == null) return;

        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                beginStroke(x, y, erase);
                break;
            case MotionEvent.ACTION_MOVE:
                if (!mInStroke) return;
                continueStroke(x, y);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!mInStroke) return;
                endStroke(x, y);
                break;
        }
    }

    private void beginStroke(float x, float y, boolean erase) {
        mInStroke = true;
        mErasing = erase;
        mPrevX = x;
        mPrevY = y;
        mCurrentPoints.clear();
        mCurrentPoints.add(new PointF(x, y));

        if (erase) {
            // While erasing we don't want DHW painting pen pixels.
            DirectHandwriting.disable();
        } else {
            registerDirectHandwriteArea();
            DirectHandwriting.enable();
            drawDab(x, y);
            float r = mPenWidthPx;
            pushLive(x - r, y - r, x + r, y + r);
        }
    }

    private void continueStroke(float x, float y) {
        mCurrentPoints.add(new PointF(x, y));
        if (mErasing) {
            // No live preview for erase; the GC16 at pen-up cleans up.
            mPrevX = x;
            mPrevY = y;
            return;
        }
        drawSegment(mPrevX, mPrevY, x, y);
        float r = mPenWidthPx;
        pushLive(Math.min(mPrevX, x) - r, Math.min(mPrevY, y) - r,
                 Math.max(mPrevX, x) + r, Math.max(mPrevY, y) + r);
        mPrevX = x;
        mPrevY = y;
    }

    private void endStroke(float x, float y) {
        mCurrentPoints.add(new PointF(x, y));
        if (!mErasing) {
            drawSegment(mPrevX, mPrevY, x, y);
            float r = mPenWidthPx;
            pushLive(Math.min(mPrevX, x) - r, Math.min(mPrevY, y) - r,
                     Math.max(mPrevX, x) + r, Math.max(mPrevY, y) + r);
        }
        // Match sony_draw: DON'T disable DHW on pen-up. Leaving it on
        // between consecutive pen strokes saves a setDhwState ioctl per
        // stroke — the per-stroke pause the user feels between rapid
        // short strokes was the disable→enable ioctl pair on every cycle.

        if (!mErasing && mStrokeListener != null && !mCurrentPoints.isEmpty()) {
            mStrokeListener.onStrokeFinished(new ArrayList<>(mCurrentPoints));
        }
        mCurrentPoints.clear();

        // NO GC16 finalize here — pencil.koplugin's scheduleDelayedRefresh
        // calls back into clear() once the user has paused, and KOReader's
        // refresh paints the strokes onto the page through its own pipeline.
        // Per-stroke GC16 was ~450ms each and made consecutive strokes feel
        // sluggish.
        mInStroke = false;
        mErasing = false;
        mPrevX = -1f;
        mPrevY = -1f;
    }

    /* ---------- stroke bitmap rasterisation ---------- */

    private void drawDab(float x, float y) {
        mStrokeCanvas.drawCircle(x, y, mPenWidthPx / 2f, mPenPaint);
    }

    private void drawSegment(float sx, float sy, float ex, float ey) {
        float r = mPenWidthPx / 2f;
        if (sx == ex && sy == ey) { drawDab(ex, ey); return; }
        float dx = ex - sx;
        float dy = ey - sy;
        float len = (float) Math.hypot(dx, dy);
        if (len <= 0f) { drawDab(ex, ey); return; }
        float nx = dy * r / len;
        float ny = dx * r / len;
        mPolyPath.reset();
        mPolyPath.moveTo(sx + nx, sy - ny);
        mPolyPath.lineTo(ex + nx, ey - ny);
        mPolyPath.lineTo(ex - nx, ey + ny);
        mPolyPath.lineTo(sx - nx, sy + ny);
        mPolyPath.close();
        mPolyPath.addCircle(sx, sy, r, Path.Direction.CW);
        mPolyPath.addCircle(ex, ey, r, Path.Direction.CW);
        mStrokeCanvas.drawPath(mPolyPath, mPenPaint);
    }

    /* ---------- per-segment EPD push ---------- */

    /**
     * Hand the dirty rect to the render thread. Non-blocking — the
     * thread coalesces with any other pending dirty and posts once per
     * EPD-waveform cycle, regardless of how fast we call this.
     */
    private void pushLive(float l, float t, float r, float b) {
        Rect dirty = clipRect(l, t, r, b);
        if (dirty == null || mRenderer == null) return;
        mAccumulatedBounds.union(dirty); // tracked only so clear() knows what to wipe
        mRenderer.invalidate(dirty);
        mRenderer.requestRender();
    }

    private Rect clipRect(float l, float t, float r, float b) {
        if (mStrokeBitmap == null) return null;
        int w = mStrokeBitmap.getWidth();
        int h = mStrokeBitmap.getHeight();
        int il = (int) Math.floor(l) - 1;
        int it = (int) Math.floor(t) - 1;
        int ir = (int) Math.ceil(r)  + 1;
        int ib = (int) Math.ceil(b)  + 1;
        if (il < 0) il = 0;
        if (it < 0) it = 0;
        if (ir > w) ir = w;
        if (ib > h) ib = h;
        if (il >= ir || it >= ib) return null;
        return new Rect(il, it, ir, ib);
    }
}

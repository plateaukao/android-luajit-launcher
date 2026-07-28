package org.koreader.launcher.device.onyx

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Onyx Boox stylus raw-drawing wrapper, backed by the onyxsdk-pen TouchHelper.
 *
 * Architecture (mirrors the Sony overlay, NOT the Supernote firmware-ink path):
 *   - Onyx is "app-owns-ink": TouchHelper captures the stylus at the kernel/raw
 *     layer and paints fountain/pencil ink onto the EPD raw overlay at
 *     sub-frame latency while normal screen refreshes are frozen.
 *   - Because the pen is consumed at the raw layer, those events never reach
 *     KOReader's normal Android MotionEvent pipeline. The only way the Lua side
 *     learns about a finished stroke is the RawInputCallback below: each
 *     completed stroke is serialized to "x,y;x,y;..." and queued; the pencil
 *     plugin polls onyxScribblePollStroke() and bakes the points into Screen.bb
 *     for persistence, then calls clear() to flush the raw layer.
 *
 * TouchHelper needs a real View as its drawing host. KOReader on Onyx runs in
 * NativeActivity native-content mode (OnyxEPDController.needsView()==false), so
 * MainActivity stacks a transparent overlay SurfaceView (Sony-style) purely to
 * host this SDK.
 *
 * Everything is fail-soft: isAvailable() is false unless Build.MANUFACTURER is
 * "onyx" AND the SDK classes resolve, so the bundled SDK is completely inert on
 * Supernote / Sony / Kobo / emulator.
 */
object OnyxScribble {
    private const val TAG = "OnyxScribble"

    // Mirror TouchHelper.STROKE_STYLE_* so callers (and the Lua/JNI layer)
    // don't have to reach into the SDK constants. Plain val (not const) since
    // a Java static-final can't initialize a Kotlin compile-time const.
    val STROKE_STYLE_FOUNTAIN = TouchHelper.STROKE_STYLE_FOUNTAIN
    val STROKE_STYLE_PENCIL = TouchHelper.STROKE_STYLE_PENCIL

    @Volatile private var available: Boolean? = null
    @Volatile private var touchHelper: TouchHelper? = null
    @Volatile private var context: Context? = null

    @Volatile private var rawDrawingEnabled = false
    @Volatile private var rawDrawingOpened = false
    @Volatile private var pausedActive = false
    @Volatile private var wantEnabled = false
    @Volatile private var lastStrokeWidth = -1f
    @Volatile private var lastStrokeStyle = -1
    @Volatile private var hostView: SurfaceView? = null

    // Completed strokes / erases, drained by the Lua poll. Strings are
    // "x,y;x,y;..." in view (== screen) pixel coordinates.
    private val pendingStrokes = ConcurrentLinkedQueue<String>()
    private val pendingErases = ConcurrentLinkedQueue<String>()

    fun setContext(ctx: Context) {
        context = ctx.applicationContext
    }

    /** True only on Onyx hardware with the SDK present. */
    fun isAvailable(): Boolean {
        available?.let { return it }
        synchronized(this) {
            available?.let { return it }
            val mfr = (Build.MANUFACTURER ?: "").lowercase()
            val brand = (Build.BRAND ?: "").lowercase()
            if (mfr != "onyx" && brand != "onyx") {
                available = false
                return false
            }
            available = try {
                // Touch a class + a native-backed static so a stubbed/absent
                // SDK trips here rather than mid-stroke.
                Class.forName("com.onyx.android.sdk.pen.TouchHelper")
                Log.i(TAG, "Onyx pen SDK present")
                true
            } catch (t: Throwable) {
                Log.i(TAG, "Onyx pen SDK absent: ${t.javaClass.simpleName}")
                false
            }
            return available!!
        }
    }

    /**
     * Build the TouchHelper bound to the host overlay view and install the raw
     * input callback. openRawDrawing is DEFERRED to surfaceCreated: raw drawing
     * registers its EPD limit rect against a live Surface, and if we open before
     * the overlay's Surface exists the pen is never claimed and falls through to
     * the system handwriting layer. We also clear the surface once (like the
     * Onyx demo) so the translucent overlay actually allocates its Surface.
     */
    fun attach(ctx: Context, view: SurfaceView) {
        if (!isAvailable()) return
        if (touchHelper != null) return
        context = ctx.applicationContext
        hostView = view
        try {
            touchHelper = TouchHelper.create(view, callback)
            view.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    clearOverlaySurface(holder)
                    openRawDrawing(view)
                }
                override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {
                    openRawDrawing(view)
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
            })
            // Surface may already be valid if the view was added before we got here.
            if (view.holder.surface?.isValid == true) {
                clearOverlaySurface(view.holder)
                openRawDrawing(view)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "attach failed", t)
            touchHelper = null
        }
    }

    // Allocate + clear the translucent overlay Surface so raw drawing has a
    // valid surface to bind to. Transparent so KOReader shows through.
    private fun clearOverlaySurface(holder: SurfaceHolder) {
        safe {
            val canvas = holder.lockCanvas() ?: return
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            holder.unlockCanvasAndPost(canvas)
        }
    }

    // Open raw drawing once the host Surface exists. Idempotent: a second
    // surfaceChanged just re-asserts the enabled state, it does not re-open.
    private fun openRawDrawing(view: SurfaceView) {
        val helper = touchHelper ?: return
        if (rawDrawingOpened) {
            if (wantEnabled && !rawDrawingEnabled) {
                safe { helper.setRawDrawingEnabled(true); rawDrawingEnabled = true }
            }
            return
        }
        safe {
            val limit = Rect()
            if (!view.getLocalVisibleRect(limit) || limit.isEmpty) {
                limit.set(0, 0, view.width.coerceAtLeast(1), view.height.coerceAtLeast(1))
            }
            helper.setStrokeWidth(if (lastStrokeWidth > 0) lastStrokeWidth else 3.0f)
                .setLimitRect(limit, ArrayList<Rect>())
                .openRawDrawing()
            helper.setStrokeStyle(if (lastStrokeStyle >= 0) lastStrokeStyle else STROKE_STYLE_PENCIL)
            helper.setRawDrawingRenderEnabled(true)
            // Use the EPD's handwriting waveform for this surface so the SDK's
            // raw ink and our partial commits repaint cleanly (matches Notable's
            // onSurfaceInit).
            try {
                EpdController.setViewDefaultUpdateMode(view, UpdateMode.HAND_WRITING_REPAINT_MODE)
            } catch (t: Throwable) {
                Log.d(TAG, "setViewDefaultUpdateMode skipped: ${t.javaClass.simpleName}")
            }
            if (lastStrokeWidth <= 0) lastStrokeWidth = 3.0f
            if (lastStrokeStyle < 0) lastStrokeStyle = STROKE_STYLE_PENCIL
            rawDrawingOpened = true
            // If the plugin already asked to scribble, assert it now that the
            // surface (and thus raw drawing) is finally live.
            if (wantEnabled) {
                helper.setRawDrawingEnabled(true)
                rawDrawingEnabled = true
            }
            Log.i(TAG, "TouchHelper raw drawing opened, limit=$limit wantEnabled=$wantEnabled")
        }
    }

    fun setStrokeWidth(widthPx: Float) {
        val h = touchHelper ?: return
        if (widthPx == lastStrokeWidth) return
        safe {
            h.setStrokeWidth(widthPx)
            lastStrokeWidth = widthPx
        }
    }

    fun setStrokeStyle(style: Int) {
        val h = touchHelper ?: return
        if (style == lastStrokeStyle) return
        safe {
            h.setStrokeStyle(style)
            lastStrokeStyle = style
        }
    }

    /** Enter raw scribble mode: ink flows, normal refresh freezes. If the
     *  host surface isn't open yet, remember the intent — openRawDrawing()
     *  asserts it once surfaceCreated fires. */
    fun enable() {
        wantEnabled = true
        val h = touchHelper ?: return
        if (!rawDrawingOpened || rawDrawingEnabled) return
        safe {
            h.setRawDrawingEnabled(true)
            rawDrawingEnabled = true
        }
    }

    fun disable() {
        wantEnabled = false
        val h = touchHelper ?: return
        if (!rawDrawingEnabled) return
        safe {
            h.setRawDrawingEnabled(false)
            rawDrawingEnabled = false
        }
    }

    /**
     * Flush the raw ink layer so KOReader's own framebuffer content (now
     * carrying the baked stroke) becomes the source of truth, then re-enter
     * raw mode. This is the Onyx idiom for "commit": toggling rawDrawing off
     * lets a normal EPD refresh repaint from the app, off-loading the raw
     * overlay; toggling back on resumes low-latency inking.
     */
    fun clear() {
        val h = touchHelper ?: return
        safe {
            h.setRawDrawingEnabled(false)
            if (rawDrawingEnabled) {
                h.setRawDrawingEnabled(true)
            }
        }
        pendingStrokes.clear()
        pendingErases.clear()
    }

    fun close() {
        val h = touchHelper ?: return
        safe { h.closeRawDrawing() }
        rawDrawingEnabled = false
    }

    /**
     * Per-stroke commit unfreeze: after KOReader has baked the finished stroke
     * into its own framebuffer and partial-refreshed that region, briefly drop
     * the SDK's raw render so the EPD shows the baked (native) stroke, then
     * resume raw rendering. This is the light `isRawDrawingRenderEnabled`
     * toggle Notable uses in resetScreenFreeze — far cheaper than toggling
     * setRawDrawingEnabled, and it's what makes the stroke "stick" on the page
     * immediately instead of only after the next full refresh.
     *
     * The short delay matters: the SDK has its own buffer that must settle
     * first, otherwise the region flickers correct -> stale -> correct.
     * Runs on a background thread so it never blocks the Lua poll.
     */
    fun resetFreeze() {
        val h = touchHelper ?: return
        if (!rawDrawingEnabled) return
        Thread {
            safe {
                h.setRawDrawingRenderEnabled(false)
                try { Thread.sleep(20) } catch (_: InterruptedException) {}
                h.setRawDrawingRenderEnabled(true)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Activity pause: unfreeze the screen for whatever comes next, but
     *  remember whether the plugin wanted scribble so resume can restore it. */
    fun onActivityPause() {
        if (touchHelper == null) return
        pausedActive = rawDrawingEnabled
        if (rawDrawingEnabled) disable()
    }

    /** Activity resume: re-assert raw drawing if the plugin had it on. */
    fun onActivityResume() {
        if (touchHelper == null) return
        if (pausedActive) {
            enable()
            pausedActive = false
        }
    }

    fun pollStroke(): String = pendingStrokes.poll() ?: ""
    fun pollErase(): String = pendingErases.poll() ?: ""

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(b: Boolean, point: TouchPoint?) {
            disableFingerTouch()
        }

        override fun onEndRawDrawing(b: Boolean, point: TouchPoint?) {
            enableFingerTouch()
        }

        override fun onRawDrawingTouchPointMoveReceived(point: TouchPoint?) {
            // SDK renders live ink itself; nothing to do per-point.
        }

        override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
            list?.let { pendingStrokes.offer(serialize(it)) }
        }

        override fun onBeginRawErasing(b: Boolean, point: TouchPoint?) {}

        override fun onEndRawErasing(b: Boolean, point: TouchPoint?) {}

        override fun onRawErasingTouchPointMoveReceived(point: TouchPoint?) {}

        override fun onRawErasingTouchPointListReceived(list: TouchPointList?) {
            list?.let { pendingErases.offer(serialize(it)) }
        }
    }

    /** TouchPointList -> "x,y;x,y;..." in integer screen pixels. */
    private fun serialize(list: TouchPointList): String {
        val points = list.points ?: return ""
        if (points.isEmpty()) return ""
        val sb = StringBuilder(points.size * 10)
        for (p in points) {
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(p.x.toInt()).append(',').append(p.y.toInt())
        }
        return sb.toString()
    }

    private fun disableFingerTouch() {
        val ctx = context ?: return
        safe {
            val dm = ctx.resources.displayMetrics
            EpdController.setAppCTPDisableRegion(ctx, arrayOf(Rect(0, 0, dm.widthPixels, dm.heightPixels)))
        }
    }

    private fun enableFingerTouch() {
        val ctx = context ?: return
        safe { EpdController.appResetCTPDisableRegion(ctx) }
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.w(TAG, "onyx call failed", t) }
    }
}

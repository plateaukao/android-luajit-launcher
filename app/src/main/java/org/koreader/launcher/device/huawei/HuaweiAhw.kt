package org.koreader.launcher.device.huawei

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.util.Log
import android.view.SurfaceView
import android.view.View
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Huawei MatePad Paper (Kirin e-ink) firmware "Auto-HandWrite" (AHW) ink.
 *
 * Huawei ships an e-ink framework on the boot classpath (eink.framework.jar →
 * android.eink.*), reachable by any app via reflection. The built-in notes app
 * (com.huawei.hinote) draws ink through it: an android.eink.view.HWSurfaceView
 * whose IFBHandSurface has Auto-HandWrite enabled. Once on, the firmware
 * (libeinksfpatch.so inside SurfaceFlinger) captures the stylus and paints ink
 * straight to the panel under the pen tip at hardware speed — the app draws
 * nothing mid-stroke. The app gets the captured points back through an
 * IAhwTouchListener (onAhwAddPoint), exactly the model the notes app uses.
 *
 * We treat it like the Onyx scribble path: the firmware owns the live ink, and
 * KOReader drains finished strokes (pollStroke) to bake them into its own page
 * buffer for persistence, then clears the AHW surface so it stops double-inking.
 * The eraser is deliberately NOT registered as an AHW tool type, so eraser
 * events fall through to KOReader's normal erase handling.
 *
 * Everything is reflection — android.eink.* is Huawei-only, absent from the
 * SDK. On any non-Huawei device Class.forName fails and the whole object is an
 * inert no-op (isAvailable()==false), so the same APK is safe everywhere.
 *
 * Method/field names and the IAhwTouchListener signature
 * (onAhwAddPoint(IFFJF)V) were taken from a dexdump of eink.framework.jar on
 * HMW-W09 (EMUI 12 / Android 10).
 */
object HuaweiAhw {
    private const val TAG = "HuaweiAhw"

    // android.view.MotionEvent tool type for a stylus tip (ERASER=4 is left out
    // on purpose — see class doc).
    private const val TOOL_TYPE_STYLUS = 2

    // android.view.MotionEvent actions, as delivered to onAhwAddPoint(action,…).
    private const val ACTION_DOWN = 0
    private const val ACTION_UP = 1
    private const val ACTION_MOVE = 2
    private const val ACTION_CANCEL = 3

    @Volatile private var available: Boolean? = null
    @Volatile private var clsHWSurfaceView: Class<*>? = null
    @Volatile private var clsListener: Class<*>? = null

    @Volatile private var overlay: SurfaceView? = null   // the HWSurfaceView (is-a SurfaceView)
    @Volatile private var fbSurface: Any? = null         // IFBHandSurface
    @Volatile private var enabled = false

    // Completed strokes, "x,y,x,y,…", drained by Lua's drainHuaweiStrokes.
    private val pendingStrokes = ConcurrentLinkedQueue<String>()
    private val current = StringBuilder(512)
    @Volatile private var inStroke = false

    // Live pen state, polled by Lua to drive the hold-to-picker gesture (which
    // normally lives in handleStylusSlot but never fires here because the
    // firmware consumes the stylus). maxDisp = max distance travelled from the
    // touch-down point, so Lua can tell a still hold from a real stroke.
    @Volatile private var penIsDown = false
    @Volatile private var curX = 0
    @Volatile private var curY = 0
    private var downX = 0f
    private var downY = 0f
    @Volatile private var maxDisp = 0
    // Set by dropCurrentStroke(): swallow the rest of the in-flight stroke (it
    // was a hold that opened the picker, not real ink) until the next pen-down.
    @Volatile private var suppress = false

    fun isAvailable(): Boolean {
        available?.let { return it }
        val ok = try {
            clsHWSurfaceView = Class.forName("android.eink.view.HWSurfaceView")
            clsListener = Class.forName("android.eink.view.IAhwTouchListener")
            Log.i(TAG, "android.eink AHW present (HWSurfaceView + IAhwTouchListener)")
            true
        } catch (t: Throwable) {
            Log.i(TAG, "android.eink AHW unavailable: ${t.message}")
            false
        }
        available = ok
        return ok
    }

    /**
     * Construct the HWSurfaceView overlay so MainActivity can stack it on top of
     * the native page surface (transparent, ZOnTop). Returns it as a View, or
     * null when unavailable / construction fails.
     */
    fun createOverlay(ctx: Context): View? {
        if (!isAvailable()) return null
        return try {
            val v = clsHWSurfaceView!!
                .getConstructor(Context::class.java)
                .newInstance(ctx) as SurfaceView
            overlay = v
            Log.i(TAG, "HWSurfaceView overlay constructed")
            v
        } catch (t: Throwable) {
            Log.w(TAG, "HWSurfaceView construct failed", t)
            null
        }
    }

    fun isOverlayReady(): Boolean = overlay != null

    // ---- reflection helpers -------------------------------------------------

    private fun fb(): Any? {
        fbSurface?.let { return it }
        val v = overlay ?: run { Log.w(TAG, "fb(): no overlay"); return null }
        return try {
            val s = v.javaClass.getMethod("getFBSurface").invoke(v)
            if (s == null) {
                Log.w(TAG, "getFBSurface() returned null (surface not created yet?)")
            } else {
                Log.i(TAG, "getFBSurface() -> ${s.javaClass.name}")
                fbSurface = s
            }
            s
        } catch (t: Throwable) {
            Log.w(TAG, "getFBSurface failed", t)
            null
        }
    }

    /** Invoke an FBHandSurface method by name with explicit primitive types; logs and swallows failures. */
    private fun call(target: Any, name: String, types: Array<Class<*>>, vararg args: Any?): Boolean {
        return try {
            target.javaClass.getMethod(name, *types).invoke(target, *args)
            true
        } catch (t: Throwable) {
            Log.v(TAG, "$name(${types.joinToString { it.simpleName }}) failed: ${t.message}")
            false
        }
    }

    private fun penTypeConst(): Int {
        // HandPenConfig.PEN_TYPE_YUANZHUBI = ballpoint (uniform width, matches
        // KOReader's round-cap lines); fall back to SIMPLE, then 0.
        for (field in arrayOf("PEN_TYPE_YUANZHUBI", "PEN_TYPE_SIMPLE", "PEN_TYPE_QIANBI")) {
            try {
                val c = Class.forName("android.eink.view.HandPenConfig")
                return c.getField(field).getInt(null)
            } catch (_: Throwable) {}
        }
        return 0
    }

    // ---- public control -----------------------------------------------------

    @Volatile private var penWidthPx = 4f
    @Volatile private var penColor = Color.BLACK

    fun setPen(widthPx: Float, color: Int) {
        penWidthPx = if (widthPx >= 1f) widthPx else 1f
        // Lua passes 0 to mean "firmware default black" (a literal 0 would be a
        // fully-transparent color and paint nothing).
        penColor = if (color == 0) Color.BLACK else color
        val s = fbSurface ?: return
        applyPen(s)
    }

    private fun applyPen(s: Any) {
        val I = Int::class.javaPrimitiveType!!
        val F = Float::class.javaPrimitiveType!!
        // setAhwPen(int type, float width, int color)
        if (!call(s, "setAhwPen", arrayOf(I, F, I), penTypeConst(), penWidthPx, penColor)) {
            // fall back to individual setters
            call(s, "setAhwPenType", arrayOf(I), penTypeConst())
            call(s, "setAhwPenWidth", arrayOf(F), penWidthPx)
            call(s, "setAhwPenColor", arrayOf(I), penColor)
        }
    }

    /** Turn on firmware capture+paint. Returns true once active; idempotent.
     *  Safe to retry — the FB surface may not exist until surfaceCreated fires. */
    fun enable(): Boolean {
        if (enabled) return true
        if (!isAvailable()) return false
        val s = fb() ?: run { Log.w(TAG, "enable: no FB surface yet"); return false }
        val I = Int::class.javaPrimitiveType!!
        val Z = Boolean::class.javaPrimitiveType!!
        try {
            // Only auto-capture the pen tip; eraser (tool type 4) stays on
            // KOReader's normal path.
            call(s, "setAhwToolTypes", arrayOf(IntArray::class.java), intArrayOf(TOOL_TYPE_STYLUS))
            call(s, "setNeedAddDownEvent", arrayOf(Z), true)
            applyPen(s)
            attachListener(s)
            // setAutoHandWrite(true) turns the firmware capture+paint on.
            if (!call(s, "setAutoHandWrite", arrayOf(Z), true)) {
                // enableAutoHandWrite(Object) is the alternate entry point.
                call(s, "enableAutoHandWrite", arrayOf(Any::class.java), this)
            }
            enabled = true
            Log.i(TAG, "AHW enabled (penWidth=$penWidthPx color=$penColor)")
        } catch (t: Throwable) {
            Log.w(TAG, "enable failed", t)
        }
        return enabled
    }

    fun disable() {
        val s = fbSurface ?: return
        val Z = Boolean::class.javaPrimitiveType!!
        if (!call(s, "setAutoHandWrite", arrayOf(Z), false)) {
            call(s, "disableAutoHandWrite", arrayOf(Any::class.java), this)
        }
        enabled = false
        inStroke = false
        penIsDown = false
        suppress = false
        current.setLength(0)
        Log.i(TAG, "AHW disabled")
    }

    /** Wipe the firmware ink overlay after KOReader has baked the stroke. */
    fun clear() {
        val v = overlay ?: return
        // Preferred: lock the active canvas and CLEAR it (plain android Canvas).
        try {
            val canvas = v.javaClass.getMethod("lockActiveCanvas").invoke(v) as? android.graphics.Canvas
            if (canvas != null) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                v.javaClass.getMethod("unlockActiveCanvas").invoke(v)
                fbSurface?.let { call(it, "invalidate", arrayOf<Class<*>>()) }
                return
            }
        } catch (t: Throwable) {
            Log.v(TAG, "clear via lockActiveCanvas failed: ${t.message}")
        }
        // Fallback: drawColor CLEAR on the FB surface, then invalidate.
        val s = fbSurface ?: return
        try {
            val fbPaintCls = Class.forName("android.eink.view.FBPaint")
            val fbPaint = fbPaintCls.getConstructor().newInstance()
            s.javaClass.getMethod("drawColor", Int::class.javaPrimitiveType,
                PorterDuff.Mode::class.java, fbPaintCls)
                .invoke(s, Color.TRANSPARENT, PorterDuff.Mode.CLEAR, fbPaint)
            call(s, "invalidate", arrayOf<Class<*>>())
        } catch (t: Throwable) {
            Log.v(TAG, "clear via drawColor failed: ${t.message}")
        }
    }

    /** Pull one finished stroke as "x,y,x,y,…" (or "" when the queue is empty). */
    fun pollStroke(): String = pendingStrokes.poll() ?: ""

    /** Live pen state for the hold-to-picker gesture: "down,x,y,maxDisp" or "up". */
    fun pollPenState(): String = if (penIsDown) "down,$curX,$curY,$maxDisp" else "up"

    /** Discard the in-flight stroke (a hold that opened the picker, not ink):
     *  swallow the rest of it and wipe the firmware ink dot it painted. */
    fun dropCurrentStroke() {
        suppress = true
        inStroke = false
        current.setLength(0)
        clear()
    }

    // ---- IAhwTouchListener proxy -------------------------------------------

    @Volatile private var listenerAttached = false

    private fun attachListener(s: Any) {
        if (listenerAttached) return
        val iface = clsListener ?: return
        val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "onAhwAddPoint" -> {
                    // (int action, float x, float y, long time, float pressure)
                    val action = (args?.getOrNull(0) as? Int) ?: ACTION_MOVE
                    val x = (args?.getOrNull(1) as? Float) ?: 0f
                    val y = (args?.getOrNull(2) as? Float) ?: 0f
                    onPoint(action, x, y)
                }
                // onAhwAddTrack / onAhwSetPen — not needed for persistence.
            }
            null
        }
        if (call(s, "setAhwTouchListener", arrayOf(iface), proxy)) {
            listenerAttached = true
            Log.i(TAG, "IAhwTouchListener attached")
        }
    }

    private fun onPoint(action: Int, x: Float, y: Float) {
        curX = x.toInt()
        curY = y.toInt()
        when (action) {
            ACTION_DOWN -> {
                penIsDown = true
                suppress = false
                downX = x; downY = y; maxDisp = 0
                inStroke = true
                current.setLength(0)
                appendPoint(x, y)
            }
            ACTION_UP, ACTION_CANCEL -> {
                penIsDown = false
                if (inStroke && !suppress) {
                    appendPoint(x, y)
                    if (current.isNotEmpty()) pendingStrokes.offer(current.toString())
                }
                current.setLength(0)
                inStroke = false
                suppress = false
            }
            else -> { // MOVE / others
                val dx = x - downX; val dy = y - downY
                val d = Math.sqrt((dx * dx + dy * dy).toDouble()).toInt()
                if (d > maxDisp) maxDisp = d
                if (!suppress) {
                    if (!inStroke) { // missed the DOWN — start implicitly
                        inStroke = true
                        current.setLength(0)
                    }
                    appendPoint(x, y)
                }
            }
        }
    }

    private fun appendPoint(x: Float, y: Float) {
        if (current.isNotEmpty()) current.append(',')
        current.append(x.toInt()).append(',').append(y.toInt())
    }
}

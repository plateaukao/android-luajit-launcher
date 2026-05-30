package org.koreader.launcher.device.sony

import android.content.Context
import android.graphics.Rect
import android.util.Log

/**
 * Lazy, fail-soft wrapper around Sony's Direct-Handwriting kernel path.
 *
 * Real backing lives in libSystemUtil.so, present on every Sony DPT
 * device under /system/lib/. The .so registers JNI methods against
 * com.sony.infras.dp_libraries.systemutil.SystemUtil (verified with
 * `strings` on the .so); a class stub at that exact path lets the
 * RegisterNatives call in JNI_OnLoad succeed. On non-Sony Android the
 * stub class loads but System.loadLibrary("SystemUtil") throws — every
 * public call here catches Throwable and reports unavailable.
 *
 * Public surface is what MainActivity needs:
 *   enable() / disable()  : turn the kernel-fast pen path on or off
 *   setArea(rect, penPx)  : tell the EPD driver "render strokes inside
 *                           this rect, with this pen width"
 *   clearArea()           : remove all areas
 *
 * Resolved reflectively so this file can compile against stock
 * android.jar with no Sony-platform dependency.
 */
object SonyDhw {
    private const val TAG = "SonyDhw"

    @Volatile private var available: Boolean? = null
    @Volatile private var epdUtil: Any? = null
    @Volatile private var mSetState: java.lang.reflect.Method? = null
    @Volatile private var mGetState: java.lang.reflect.Method? = null
    @Volatile private var mAddArea: java.lang.reflect.Method? = null
    @Volatile private var mRemoveAll: java.lang.reflect.Method? = null
    @Volatile private var context: Context? = null

    /** Called once at app init so the loader can find filesDir. */
    fun setContext(ctx: Context) {
        context = ctx.applicationContext
    }

    fun isAvailable(): Boolean {
        available?.let { return it }
        synchronized(this) {
            available?.let { return it }
            // libSystemUtil.so registers the native methods on
            // SystemUtil. Without an explicit load, Sony's framework
            // class is reachable but its native bindings throw
            // UnsatisfiedLinkError silently — DHW would no-op.
            val ctx = context
            if (ctx == null) {
                Log.w(TAG, "context not set; cannot load libSystemUtil.so yet")
            } else if (!SonySystemUtilLoader.ensureLoaded(ctx)) {
                Log.i(TAG, "SonyDhw unavailable: libSystemUtil.so not loaded")
                available = false
                return false
            }
            return try {
                val sysCls = Class.forName("com.sony.infras.dp_libraries.systemutil.SystemUtil")
                val util = sysCls.getMethod("getEpdUtilInstance").invoke(null)
                val utilCls = util.javaClass
                mSetState  = utilCls.getMethod("setDhwState", Boolean::class.javaPrimitiveType)
                mGetState  = try { utilCls.getMethod("getDhwState") } catch (_: NoSuchMethodException) { null }
                mAddArea   = utilCls.getMethod("addDhwArea",
                                Rect::class.java,
                                Int::class.javaPrimitiveType,
                                Int::class.javaPrimitiveType)
                mRemoveAll = utilCls.getMethod("removeAllDhwArea")
                epdUtil = util
                Log.i(TAG, "SonyDhw available")
                available = true
                true
            } catch (t: Throwable) {
                Log.i(TAG, "SonyDhw unavailable: ${t.javaClass.simpleName}: ${t.message}")
                available = false
                false
            }
        }
    }

    @Volatile private var enabled: Boolean = false
    @Volatile private var lastArea: Rect? = null
    @Volatile private var lastPenPx: Int = -1

    /**
     * Idempotent. Each setDhwState call is a kernel ioctl through Sony's
     * SystemUtil JNI; skipping no-op transitions saves the per-stroke
     * gap users feel between rapid consecutive strokes. The getDhwState
     * readback was a debug-only extra ioctl — gone.
     */
    fun enable() {
        if (!isAvailable() || enabled) return
        safe {
            mSetState!!.invoke(epdUtil, true)
            enabled = true
        }
    }
    fun disable() {
        if (!isAvailable() || !enabled) return
        safe {
            mSetState!!.invoke(epdUtil, false)
            enabled = false
        }
    }

    fun readState(): String {
        if (!isAvailable()) return "unavailable"
        return try { (mGetState?.invoke(epdUtil) ?: "?").toString() }
               catch (t: Throwable) { "err: ${t.message}" }
    }

    fun setArea(x: Int, y: Int, w: Int, h: Int, penWidthPx: Int, rotationDeg: Int) {
        if (!isAvailable()) return
        val rect = Rect(x, y, x + w, y + h)
        // Skip the removeAll + addDhwArea ioctls when the area & pen
        // width haven't changed since last call. Stroke-to-stroke this
        // is a no-op; only surface size / pen width changes hit it.
        if (lastArea == rect && lastPenPx == penWidthPx) return
        val rotation = if (rotationDeg == 90) 1 else 0
        safe {
            mRemoveAll!!.invoke(epdUtil)
            mAddArea!!.invoke(epdUtil, rect, maxOf(1, penWidthPx), rotation)
            lastArea = rect
            lastPenPx = penWidthPx
            Log.i(TAG, "addDhwArea $rect penPx=$penWidthPx rot=$rotation")
        }
    }

    fun clearArea() {
        if (!isAvailable()) return
        safe {
            mRemoveAll!!.invoke(epdUtil)
            lastArea = null
            lastPenPx = -1
        }
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.w(TAG, "DHW call failed", t) }
    }
}

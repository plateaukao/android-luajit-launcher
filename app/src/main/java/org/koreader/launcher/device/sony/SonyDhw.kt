package org.koreader.launcher.device.sony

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
    @Volatile private var mAddArea: java.lang.reflect.Method? = null
    @Volatile private var mRemoveAll: java.lang.reflect.Method? = null

    fun isAvailable(): Boolean {
        available?.let { return it }
        synchronized(this) {
            available?.let { return it }
            return try {
                val sysCls = Class.forName("com.sony.infras.dp_libraries.systemutil.SystemUtil")
                val util = sysCls.getMethod("getEpdUtilInstance").invoke(null)
                val utilCls = util.javaClass
                mSetState  = utilCls.getMethod("setDhwState", Boolean::class.javaPrimitiveType)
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

    fun enable()  { if (isAvailable()) safe { mSetState!!.invoke(epdUtil, true) } }
    fun disable() { if (isAvailable()) safe { mSetState!!.invoke(epdUtil, false) } }

    fun setArea(x: Int, y: Int, w: Int, h: Int, penWidthPx: Int, rotationDeg: Int) {
        if (!isAvailable()) return
        val rect = Rect(x, y, x + w, y + h)
        val rotation = if (rotationDeg == 90) 1 else 0
        safe {
            mRemoveAll!!.invoke(epdUtil)
            mAddArea!!.invoke(epdUtil, rect, maxOf(1, penWidthPx), rotation)
            Log.i(TAG, "addDhwArea $rect penPx=$penWidthPx rot=$rotation")
        }
    }

    fun clearArea() { if (isAvailable()) safe { mRemoveAll!!.invoke(epdUtil) } }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { Log.w(TAG, "DHW call failed", t) }
    }
}

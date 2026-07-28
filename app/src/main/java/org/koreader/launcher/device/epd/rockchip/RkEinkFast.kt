/* Rockchip EBC low-latency stylus path (HyRead M08P / RK3576 e-book and
 * similar rk30sdk-based devices).
 *
 * Unlike Sony (kernel DHW) or Supernote (firmware-painted ink), these devices
 * have no dedicated handwriting path: ink is drawn the ordinary way (Canvas /
 * SurfaceFlinger -> EBC) and its latency is decided purely by the EBC
 * *waveform*. The fast A2 waveform is gated behind two protected system
 * properties — sys.eink.mode and sys.hq.updatemode (hq = HaoQing) — that an
 * app may set only through the `eink` system service (android.os.EinkManager);
 * a normal app (and even adb shell) is SELinux-denied from writing them.
 *
 * So we reflect into EinkManager and, for the duration of a pen stroke, force
 * the A2 waveform via setForceMode (sys.hq.updatemode). On stroke end we clear
 * the force back to NULL so normal UI / page refreshes use their usual
 * (GC16 / auto) waveform. Toggled per stroke from input_android.lua.
 *
 * Everything is best-effort: if the class / service / methods are absent (any
 * non-rk30sdk device), every call is a silent no-op. */

package org.koreader.launcher.device.epd.rockchip

import android.content.Context
import android.util.Log

object RkEinkFast {
    private const val TAG = "RkEinkFast"

    // android.os.EinkManager.EinkMode values.
    private const val EPD_A2 = "12"
    private const val EPD_NULL = "-1"

    private var checked = false
    private var available = false
    private var einkManager: Any? = null
    private var setForceMode: java.lang.reflect.Method? = null
    private var forced = false

    @Synchronized
    private fun ensure(context: Context) {
        if (checked) return
        checked = true
        try {
            val cls = Class.forName("android.os.EinkManager")
            einkManager = context.applicationContext.getSystemService("eink")
            if (einkManager != null) {
                setForceMode = cls.getDeclaredMethod("setForceMode", String::class.java)
                available = true
                Log.i(TAG, "EinkManager present; A2 fast-stroke path enabled")
            } else {
                Log.i(TAG, "eink service not present; fast-stroke path disabled")
            }
        } catch (e: Throwable) {
            Log.i(TAG, "EinkManager unavailable; fast-stroke path disabled: $e")
        }
    }

    fun isAvailable(context: Context): Boolean {
        ensure(context)
        return available
    }

    /** Force the A2 waveform for the stroke in flight (enable=true), or clear
     *  the force so normal refreshes resume their usual waveform (enable=false). */
    @Synchronized
    fun setStrokeFast(context: Context, enable: Boolean) {
        ensure(context)
        if (!available) return
        if (enable == forced) return
        try {
            setForceMode?.invoke(einkManager, if (enable) EPD_A2 else EPD_NULL)
            forced = enable
        } catch (e: Throwable) {
            // On devices that gate the eink service to system apps (e.g. HyRead
            // M08P: SELinux denies untrusted_app the `eink` service), the wrapper
            // has a null binder and setForceMode throws. Disable so we don't spam
            // an exception per stroke; the EBC's own auto waveform still applies.
            Log.i(TAG, "setForceMode unavailable (service gated?); disabling fast-stroke path: $e")
            available = false
        }
    }
}

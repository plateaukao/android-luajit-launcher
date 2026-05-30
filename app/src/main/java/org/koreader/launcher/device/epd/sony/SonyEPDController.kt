/* EPD controller for Sony DPT-CP1 (and similar).
 *
 * Sony's modified Android exposes the EPD waveform-mode hint through
 *     android.view.View#invalidate(Rect, int updateMode)
 * (verified in decompiled /system/framework/EPDHelper.jar → invalidate()).
 *
 * The integer is the EPDC waveform constant defined in
 *     com.sony.infras.dp_libraries.EinkMode
 * (verbatim copy in sony_draw's EinkMode.java). The codes match the generic
 * Freescale/NTX scheme since DPT-CP1 is on an i.MX EPDC controller, so the
 * waveform numbers passed up from native via einkUpdate() are reused
 * unchanged here (1 = DU, 2 = GC16 partial, 34 = GC16 full).
 *
 * Falls back to NTX-style postInvalidateDelayed(delay, x, y, w, h, mode) if
 * Sony's invalidate(Rect, int) overload isn't present, and finally to plain
 * View.invalidate(Rect) as a last resort.
 */

package org.koreader.launcher.device.epd.sony

import android.graphics.Rect
import android.util.Log
import android.view.View
import org.koreader.launcher.device.EPDInterface
import java.util.Locale

class SonyEPDController : EPDInterface {
    companion object {
        private const val TAG = "EPD"

        // Sony EinkMode constants — values are identical to the NTX/Freescale
        // codes the launcher already uses, so refreshFast=1 (DU) etc. flow
        // through without remapping.
        private const val EINK_MODE_DU             = 1
        private const val EINK_MODE_GC16_PARTIAL   = 2
        private const val EINK_MODE_GC16_FULL      = 34
    }

    override fun getPlatform(): String = "sony"
    override fun getMode(): String     = "partial+fast"
    override fun needsView(): Boolean  = true

    override fun getWaveformFull(): Int       = EINK_MODE_GC16_FULL
    override fun getWaveformPartial(): Int    = EINK_MODE_GC16_PARTIAL
    override fun getWaveformFullUi(): Int     = EINK_MODE_GC16_FULL
    override fun getWaveformPartialUi(): Int  = EINK_MODE_GC16_PARTIAL
    override fun getWaveformFast(): Int       = EINK_MODE_DU
    override fun getWaveformDelay(): Int      = 0
    override fun getWaveformDelayUi(): Int    = 0
    override fun getWaveformDelayFast(): Int  = 0

    @Volatile private var resolved = false
    @Volatile private var invalidateRectMode: java.lang.reflect.Method? = null
    @Volatile private var postInvalidateNtx: java.lang.reflect.Method? = null

    private fun resolve() {
        if (resolved) return
        synchronized(this) {
            if (resolved) return
            try {
                invalidateRectMode = View::class.java.getMethod(
                    "invalidate", Rect::class.java, Int::class.javaPrimitiveType)
            } catch (_: NoSuchMethodException) { }
            try {
                postInvalidateNtx = View::class.java.getMethod(
                    "postInvalidateDelayed",
                    java.lang.Long.TYPE,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType)
            } catch (_: NoSuchMethodException) { }
            Log.i(TAG, String.format(Locale.US,
                "Sony EPD reflection: invalidate(Rect,int)=%b postInvalidateDelayed(...)=%b",
                invalidateRectMode != null, postInvalidateNtx != null))
            resolved = true
        }
    }

    override fun setEpdMode(targetView: View,
                            mode: Int, delay: Long,
                            x: Int, y: Int, width: Int, height: Int,
                            epdMode: String?) {
        resolve()
        try {
            // Prefer the NTX-style postInvalidate(delay, x, y, w, h, mode) overload
            // when present — it's thread-safe. setEpdMode runs on KOReader's
            // background render thread, so View.invalidate(Rect, int) (Sony's
            // direct overload) throws CalledFromWrongThreadException.
            val invNtx = postInvalidateNtx
            if (invNtx != null) {
                invNtx.invoke(targetView, delay, x, y, width, height, mode)
                return
            }
            val invRect = invalidateRectMode
            if (invRect != null) {
                val rect = Rect(x, y, x + width, y + height)
                targetView.post {
                    try { invRect.invoke(targetView, rect, mode) }
                    catch (e: Exception) { Log.e(TAG, "invalidate(Rect,int) failed", e) }
                }
                return
            }
            targetView.postInvalidateDelayed(delay, x, y, x + width, y + height)
        } catch (e: Exception) {
            Log.e(TAG, "setEpdMode failed", e)
        }
    }

    override fun resume() {}
    override fun pause()  {}
}

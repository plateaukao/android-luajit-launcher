package org.koreader.launcher.device

import android.app.Activity
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.PointF
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import java.util.concurrent.ConcurrentLinkedQueue
import org.koreader.launcher.device.huawei.HuaweiAhw
import org.koreader.launcher.device.onyx.OnyxScribble
import org.koreader.launcher.device.sony.SonyDhw
import org.koreader.launcher.device.sony.StylusView
import org.koreader.launcher.device.supernote.SupernoteInk

/* Single home for every vendor stylus integration the launcher carries
 * (Sony DPT DHW + StylusView overlay, Supernote firmware ink, Onyx Boox
 * scribble SDK, Huawei MatePad Paper Auto-HandWrite), so MainActivity's
 * delta against upstream stays a handful of one-line calls:
 *
 *   onCreate:  init(this), needsSurfaceView(), wantsNativeSurfaceDefaultZ(),
 *              buildContentView(this, view)
 *   onResume:  onResume(w, h)      onPause: onPause(w, h)
 *   onDestroy: onDestroy()
 *   LuaInterface stylusOverlay* methods delegate to the overlay* members.
 *
 * Everything here is a safe no-op on devices without the corresponding
 * vendor service. */
object StylusBridge {
    private const val TAG = "StylusBridge"

    // On Sony DPT we stack two SurfaceViews matching sony_draw:
    //   - the NativeSurfaceView on the bottom: KOReader's native page
    //     renderer binds ANativeWindow to its Surface.
    //   - `stylusOverlay` (StylusView) on top, TRANSLUCENT format. Its
    //     Surface is NOT bound to ANativeWindow, so SurfaceHolder.lockCanvas
    //     works — that's how stroke pixels reach the EPD via NOCONVERT_DU,
    //     and how DHW kernel pixels are preserved between segments.
    private var stylusOverlay: StylusView? = null
    // On Onyx Boox we stack a transparent overlay SurfaceView purely to host
    // the onyxsdk-pen TouchHelper (the SDK renders ink to the EPD raw layer;
    // this view is its input/limit host). null on every other device.
    private var onyxOverlay: SurfaceView? = null
    // On Huawei MatePad Paper we stack an android.eink.view.HWSurfaceView on
    // top (constructed reflectively by HuaweiAhw). The firmware paints
    // Auto-HandWrite ink straight onto it; null on every other device.
    private var huaweiOverlay: SurfaceView? = null

    // Onyx Boox renders in native-content mode (OnyxEPDController.needsView
    // == false), but the onyxsdk-pen TouchHelper needs a host View, so its
    // presence forces the SurfaceView path. Evaluated lazily so init() has
    // run (setContext) before the SDK availability probes fire.
    private val onyxStylus: Boolean by lazy { OnyxScribble.isAvailable() }
    private val huaweiAhw: Boolean by lazy {
        DeviceInfo.ID == DeviceInfo.Id.HUAWEI_MATEPAD_PAPER && HuaweiAhw.isAvailable()
    }

    /* Hand every vendor object a Context before anything else runs:
     * - SonyDhw's loader extracts /system/lib/libSystemUtil.so to filesDir
     *   before any DHW reflection call. Without the .so loaded, Sony's
     *   framework SystemUtil class is reachable but its native methods throw
     *   silently — DHW no-ops and strokes fall back to the slow userspace path.
     * - SupernoteInk needs it to look up the "eink" system service for the
     *   full-UI auto-refresh toggle.
     * - OnyxScribble needs it for the EpdController finger-touch-disable
     *   calls and for the SDK init (gated on Build.MANUFACTURER). */
    fun init(context: Context) {
        SonyDhw.setContext(context)
        SupernoteInk.setContext(context)
        OnyxScribble.setContext(context)
    }

    /* True when a stylus SDK needs a host View even though the device would
     * otherwise render in native-content mode. */
    fun needsSurfaceView(): Boolean = onyxStylus || huaweiAhw

    /* True when the native surface must stay at default Z (punching a hole
     * through the window) because a stylus overlay sits on top of it with a
     * TRANSLUCENT format. */
    fun wantsNativeSurfaceDefaultZ(): Boolean =
        DeviceInfo.ID == DeviceInfo.Id.SONY_CP1 || onyxStylus || huaweiAhw

    /* Build the activity content view: the bare native surface on ordinary
     * devices, or a FrameLayout stacking the vendor stylus overlay on top of
     * it on Sony / Onyx / Huawei. */
    fun buildContentView(activity: Activity, nativeView: SurfaceView): View {
        fun stack(overlay: View): View {
            val frame = FrameLayout(activity)
            val lp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT)
            frame.addView(nativeView, lp)
            frame.addView(overlay, lp)
            return frame
        }
        if (DeviceInfo.ID == DeviceInfo.Id.SONY_CP1) {
            val overlay = StylusView(activity)
            overlay.setZOrderOnTop(true)
            overlay.holder?.setFormat(PixelFormat.TRANSLUCENT)
            stylusOverlay = overlay
            Log.i(TAG, "Sony: StylusView ZOnTop, NativeSurfaceView default Z")
            return stack(overlay)
        }
        if (onyxStylus) {
            val overlay = SurfaceView(activity)
            overlay.setZOrderOnTop(true)
            overlay.holder?.setFormat(PixelFormat.TRANSLUCENT)
            onyxOverlay = overlay
            val content = stack(overlay)
            OnyxScribble.attach(activity, overlay)
            Log.i(TAG, "Onyx: scribble overlay ZOnTop, NativeSurfaceView default Z")
            return content
        }
        if (huaweiAhw) {
            // Native page surface at default Z (visible through the window),
            // the firmware Auto-HandWrite HWSurfaceView stacked ON TOP with
            // TRANSLUCENT format so the page shows through and the firmware
            // paints ink onto the overlay.
            val ov = HuaweiAhw.createOverlay(activity)
            if (ov is SurfaceView) {
                ov.setZOrderOnTop(true)
                ov.holder?.setFormat(PixelFormat.TRANSLUCENT)
                huaweiOverlay = ov
                Log.i(TAG, "Huawei: HWSurfaceView AHW overlay ZOnTop, NativeSurfaceView default Z")
                return stack(ov)
            }
            Log.w(TAG, "Huawei: HWSurfaceView overlay unavailable, no AHW")
        }
        return nativeView
    }

    /* Supernote: claim ownership of the firmware ink overlay while we're
     * foregrounded. sendWriteAppInfo tells `service_myservice` to route
     * pen events to us; enableFullUiAuto(true) lets ink paint everywhere
     * on screen, not just in the firmware's whitelisted apps. Until the
     * pencil plugin sets an actual pen via JNI, gate ink to nothing so taps
     * in menus don't paint stray dots. Onyx: re-assert raw drawing if the
     * pencil plugin had it active before we were backgrounded. */
    fun onResume(screenWidth: Int, screenHeight: Int) {
        if (SupernoteInk.isAvailable()) {
            SupernoteInk.sendWriteAppInfo()
            SupernoteInk.enableFullUiAuto(true)
            if (screenWidth > 0 && screenHeight > 0) {
                SupernoteInk.setFullScreenDisable(screenWidth, screenHeight)
            }
        }
        OnyxScribble.onActivityResume()
    }

    /* Supernote: release the firmware ink path so a backgrounded KOReader
     * doesn't keep painting ink under whatever app is now on top. Onyx: drop
     * out of raw drawing so the screen can refresh normally while we're
     * backgrounded (remembering intent for resume). */
    fun onPause(screenWidth: Int, screenHeight: Int) {
        if (SupernoteInk.isAvailable()) {
            if (screenWidth > 0 && screenHeight > 0) {
                SupernoteInk.setFullScreenDisable(screenWidth, screenHeight)
            }
            SupernoteInk.enableFullUiAuto(false)
        }
        OnyxScribble.onActivityPause()
    }

    /* Onyx: release the TouchHelper raw-drawing resources and unlock the
     * screen so the EPD can refresh after we exit. */
    fun onDestroy() {
        OnyxScribble.close()
    }

    /*---------------------------------------------------------------
     * Sony stylus overlay ops (behind LuaInterface stylusOverlay*)  *
     *--------------------------------------------------------------*/

    private val pendingStrokes = ConcurrentLinkedQueue<String>()
    private var stylusListenerAttached = false

    @Volatile private var stylusActiveStroke = false

    fun overlayAvailable(): Boolean = stylusOverlay != null

    fun overlayOwnsSurface(): Boolean = stylusActiveStroke

    fun overlayShow() {
        val so = stylusOverlay ?: return
        // StylusView IS the primary surface; visibility is permanent. Just
        // attach the listener that drains finished strokes for Lua to persist.
        if (!stylusListenerAttached) {
            so.setStrokeListener(object : StylusView.StrokeListener {
                override fun onStrokeFinished(points: MutableList<PointF>) {
                    val sb = StringBuilder(points.size * 12)
                    for (p in points) {
                        if (sb.isNotEmpty()) sb.append(',')
                        sb.append(p.x.toInt()).append(',').append(p.y.toInt())
                    }
                    pendingStrokes.offer(sb.toString())
                }
            })
            stylusListenerAttached = true
        }
    }

    fun overlayClear() {
        val so = stylusOverlay ?: return
        so.post { so.clear() }
        pendingStrokes.clear()
    }

    fun overlayPollStroke(): String = pendingStrokes.poll() ?: ""

    fun overlaySetPenWidth(widthPx: Float) {
        stylusOverlay?.setPenWidth(widthPx)
    }

    fun overlayInjectEvent(action: Int, x: Float, y: Float, erase: Boolean) {
        val so = stylusOverlay ?: return
        // Mark "Java owns the surface" from DOWN until UP/CANCEL so that
        // KOReader's framebuffer_android skips its ANativeWindow_lock/blit
        // during the stroke. Pen strokes go through DHW + the overlay's
        // userspace render only; eraser strokes need KOReader's own refresh
        // path to show the erased regions immediately, so we do NOT gate
        // the framebuffer during an eraser stroke.
        if (!erase) {
            when (action) {
                MotionEvent.ACTION_DOWN -> stylusActiveStroke = true
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_POINTER_UP -> stylusActiveStroke = false
            }
        } else {
            stylusActiveStroke = false
        }
        so.injectStylusEvent(action, x, y, erase)
    }
}

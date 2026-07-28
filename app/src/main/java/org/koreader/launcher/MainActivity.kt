package org.koreader.launcher

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.NativeActivity
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.*
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.koreader.launcher.device.Device
import org.koreader.launcher.device.DeviceInfo
import org.koreader.launcher.dialog.LightDialog
import org.koreader.launcher.extensions.*
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch

class MainActivity : NativeActivity(), LuaInterface,
    ActivityCompat.OnRequestPermissionsResultCallback {

    private val tag = this::class.java.simpleName

    private lateinit var assets: Assets
    private lateinit var device: Device
    private lateinit var event: EventReceiver
    private lateinit var timeout: Timeout
    private lateinit var updater: ApkUpdater
    private lateinit var lightDialog: LightDialog

    private var isResumed = false

    // Path of last file imported
    private var lastImportedPath: String? = null

    // Device cutout - only used on API 28+
    private var topInsetHeight: Int = 0

    // Fullscreen - only used on API levels 16-18
    private var fullscreen: Boolean = true

    // Splashscreen is active
    private var splashScreen: Boolean = true

    // surface used on devices that need a view
    private var view: SurfaceView? = null
    // On Sony DPT we stack two SurfaceViews matching sony_draw:
    //   - `view` (NativeSurfaceView) on the bottom: KOReader's native page
    //     renderer binds ANativeWindow to its Surface.
    //   - `stylusOverlay` (StylusView) on top with setZOrderMediaOverlay,
    //     TRANSLUCENT format. Its Surface is NOT bound to ANativeWindow, so
    //     SurfaceHolder.lockCanvas works — that's how stroke pixels reach
    //     the EPD via NOCONVERT_DU, and how DHW kernel pixels are
    //     preserved between segments.
    private var stylusOverlay: org.koreader.launcher.device.sony.StylusView? = null
    // On Onyx Boox we stack a transparent overlay SurfaceView purely to host
    // the onyxsdk-pen TouchHelper (the SDK renders ink to the EPD raw layer;
    // this view is its input/limit host). null on every other device.
    private var onyxOverlay: SurfaceView? = null
    // On Huawei MatePad Paper we stack an android.eink.view.HWSurfaceView on top
    // (constructed reflectively by HuaweiAhw). The firmware paints Auto-HandWrite
    // ink straight onto it; null on every other device.
    private var huaweiOverlay: SurfaceView? = null
    private class NativeSurfaceView(context: Context): SurfaceView(context),
        SurfaceHolder.Callback {
        init { holder.addCallback(this) }
        override fun surfaceCreated(holder: SurfaceHolder) { setWillNotDraw(false) }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
        override fun surfaceDestroyed(holder: SurfaceHolder) {}
    }

    // Hardware orientation for this device (usually match android boot logo)
    private var screenIsLandscape: Boolean = false

    companion object {
        private const val TAG_SURFACE = "Surface"
        private const val MANDATORY_PERMISSIONS_ID = 1
        private const val ACTION_SAF_FILEPICKER_ID = 2
        private val BATTERY_FILTER = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

        @JvmStatic
        private fun pixelFormatName(format: Int): String {
            return when (format) {
                PixelFormat.OPAQUE -> "OPAQUE"
                PixelFormat.RGBA_1010102 -> "RGBA_1010102"
                PixelFormat.RGBA_8888 -> "RGBA_8888"
                PixelFormat.RGBA_F16 -> "RGBA_F16"
                PixelFormat.RGBX_8888 -> "RGBX_8888"
                PixelFormat.RGB_888 -> "RGB_888"
                PixelFormat.RGB_565 -> "RGB_565"
                PixelFormat.TRANSLUCENT -> "TRANSLUCENT"
                PixelFormat.TRANSPARENT -> "TRANSPARENT"
                else -> String.format(Locale.US, "Unknown: %d", format)
            }
        }
    }

    init {
        Log.i(tag, "loading libluajit-launcher")
        System.loadLibrary("luajit-launcher")
        Log.i(tag, "loading libluajit")
        System.loadLibrary("luajit")
    }

    /*---------------------------------------------------------------
     *                        activity callbacks                    *
     *--------------------------------------------------------------*/

    /* Called when the activity is first created. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Give SonyDhw a Context so its loader can extract
        // /system/lib/libSystemUtil.so to filesDir before any DHW reflection
        // call. Without the .so loaded, Sony's framework SystemUtil class is
        // reachable but its native methods throw silently — DHW no-ops and
        // strokes fall back to the slow userspace path.
        org.koreader.launcher.device.sony.SonyDhw.setContext(this)
        // Supernote Manta firmware-side ink: the SupernoteInk object needs
        // a Context to look up the "eink" system service for the full-UI
        // auto-refresh toggle. The binder lookup itself doesn't, but we
        // pass it here regardless so the same lifecycle as SonyDhw applies.
        org.koreader.launcher.device.supernote.SupernoteInk.setContext(this)
        // Onyx Boox stylus: the OnyxScribble wrapper needs a Context for the
        // EpdController finger-touch-disable calls and for the SDK init. Safe
        // no-op on non-Onyx (every call is gated on Build.MANUFACTURER).
        org.koreader.launcher.device.onyx.OnyxScribble.setContext(this)
        assets = Assets()
        device = Device(this)
        timeout = Timeout()
        event = EventReceiver()
        updater = ApkUpdater()
        lightDialog = LightDialog()

        setTheme(R.style.Fullscreen)

        // Window background must be black for vertical and horizontal lines to be visible
        window.setBackgroundDrawableResource(android.R.color.black)

        // Onyx Boox renders in native-content mode (OnyxEPDController.needsView
        // == false), but the onyxsdk-pen TouchHelper needs a host View. So when
        // the Onyx pen SDK is present we force the view path and stack a
        // transparent overlay SurfaceView (same arrangement as Sony).
        val onyxStylus = org.koreader.launcher.device.onyx.OnyxScribble.isAvailable()
        val huaweiAhw = DeviceInfo.ID == DeviceInfo.Id.HUAWEI_MATEPAD_PAPER &&
            org.koreader.launcher.device.huawei.HuaweiAhw.isAvailable()

        val surfaceKind: String = if (device.needsView || onyxStylus || huaweiAhw) {
            view = NativeSurfaceView(this)

            if (DeviceInfo.ID == DeviceInfo.Id.SONY_CP1 || onyxStylus || huaweiAhw) {
                // Sony DPT / Onyx: native surface stays at default Z (punches
                // hole, visible through window). The stylus overlay sits ON TOP
                // with TRANSLUCENT format so transparent pixels let the page
                // show through. On Sony the overlay's Surface (not bound to
                // ANativeWindow) is where lockCanvas strokes land; on Onyx the
                // overlay is just the SDK's input/limit host while the SDK
                // paints ink on the EPD raw layer.
                view?.holder?.setFormat(PixelFormat.TRANSPARENT)
            } else {
                // The following two lines brings SurfaceView to "top" in order for NGL4 refresh to work, should be compatible with other controllers
                view?.setZOrderOnTop(true)
                view?.holder?.setFormat(PixelFormat.TRANSPARENT)
            }

            window.takeSurface(null)
            view?.holder?.addCallback(this)

            if (DeviceInfo.ID == DeviceInfo.Id.SONY_CP1) {
                stylusOverlay = org.koreader.launcher.device.sony.StylusView(this)
                stylusOverlay?.setZOrderOnTop(true)
                stylusOverlay?.holder?.setFormat(PixelFormat.TRANSLUCENT)
                val frame = android.widget.FrameLayout(this)
                val lp = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
                frame.addView(view, lp)
                frame.addView(stylusOverlay, lp)
                setContentView(frame)
                Log.i(tag, "Sony: StylusView ZOnTop, NativeSurfaceView default Z")
            } else if (onyxStylus) {
                onyxOverlay = SurfaceView(this)
                onyxOverlay?.setZOrderOnTop(true)
                onyxOverlay?.holder?.setFormat(PixelFormat.TRANSLUCENT)
                val frame = android.widget.FrameLayout(this)
                val lp = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
                frame.addView(view, lp)
                frame.addView(onyxOverlay, lp)
                setContentView(frame)
                onyxOverlay?.let {
                    org.koreader.launcher.device.onyx.OnyxScribble.attach(this, it)
                }
                Log.i(tag, "Onyx: scribble overlay ZOnTop, NativeSurfaceView default Z")
            } else if (huaweiAhw) {
                // Huawei MatePad Paper: native page surface at default Z (visible
                // through the window), the firmware Auto-HandWrite HWSurfaceView
                // stacked ON TOP with TRANSLUCENT format so the page shows through
                // and the firmware paints ink onto the overlay.
                val ov = org.koreader.launcher.device.huawei.HuaweiAhw.createOverlay(this)
                if (ov is SurfaceView) {
                    ov.setZOrderOnTop(true)
                    ov.holder?.setFormat(PixelFormat.TRANSLUCENT)
                    huaweiOverlay = ov
                    val frame = android.widget.FrameLayout(this)
                    val lp = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT)
                    frame.addView(view, lp)
                    frame.addView(ov, lp)
                    setContentView(frame)
                    Log.i(tag, "Huawei: HWSurfaceView AHW overlay ZOnTop, NativeSurfaceView default Z")
                } else {
                    setContentView(view)
                    Log.w(tag, "Huawei: HWSurfaceView overlay unavailable, no AHW")
                }
            } else {
                setContentView(view)
            }
            "SurfaceView"
        } else {
            "Native Content"
        }
        Log.v(TAG_SURFACE, "Using $surfaceKind implementation")

        @Suppress("DEPRECATION")
        screenIsLandscape = windowManager.defaultDisplay.width > windowManager.defaultDisplay.height

        Log.v(tag, String.format(Locale.US,
            "native orientation: %s", if (this.screenIsLandscape) "landscape" else "portrait"))

        registerReceiver(event, event.filter)

        if (!hasMandatoryPermissions()) {
            requestMandatoryPermissions()
        }
    }

    /* Called when the activity has become visible. */
    override fun onResume() {
        super.onResume()
        device.epd.resume()
        timeout.onResume(this)
        // Supernote: claim ownership of the firmware ink overlay while we're
        // foregrounded. sendWriteAppInfo tells `service_myservice` to route
        // pen events to us; enableFullUiAuto(true) lets ink paint everywhere
        // on screen, not just in the firmware's whitelisted apps. Both are
        // safe no-ops when the binder / eink service isn't present.
        val ink = org.koreader.launcher.device.supernote.SupernoteInk
        if (ink.isAvailable()) {
            ink.sendWriteAppInfo()
            ink.enableFullUiAuto(true)
            // Until the pencil plugin sets an actual pen via JNI, gate ink to
            // nothing so taps in menus don't paint stray dots. The plugin
            // re-enables full-screen ink in setupPenInput().
            val w = getScreenWidth()
            val h = getScreenHeight()
            if (w > 0 && h > 0) ink.setFullScreenDisable(w, h)
        }
        // Onyx: re-assert raw drawing if the pencil plugin had it active before
        // we were backgrounded.
        org.koreader.launcher.device.onyx.OnyxScribble.onActivityResume()
        isResumed = true
    }

    /* Called when another activity is taking focus. */
    override fun onPause() {
        super.onPause()
        device.epd.pause()
        timeout.onPause(this)
        // Supernote: release the firmware ink path so a backgrounded KOReader
        // doesn't keep painting ink under whatever app is now on top.
        val ink = org.koreader.launcher.device.supernote.SupernoteInk
        if (ink.isAvailable()) {
            val w = getScreenWidth()
            val h = getScreenHeight()
            if (w > 0 && h > 0) ink.setFullScreenDisable(w, h)
            ink.enableFullUiAuto(false)
        }
        // Onyx: drop out of raw drawing so the screen can refresh normally
        // while we're backgrounded (remembering intent for resume).
        org.koreader.launcher.device.onyx.OnyxScribble.onActivityPause()
        isResumed = false
        intent = null
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        drawSplashScreen(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.v(TAG_SURFACE, String.format(Locale.US,
            "surface changed {\n  width:  %d\n  height: %d\n  format: %s\n}",
            width, height, pixelFormatName(format))
        )

        super.surfaceChanged(holder, format, width, height)
        drawSplashScreen(holder)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    override fun onAttachedToWindow() {
        Log.d(TAG_SURFACE, "onAttachedToWindow()")
        super.onAttachedToWindow()

        val cut = when {
            Build.VERSION.SDK_INT >= 30 -> {
                display?.cutout
            } Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                window.decorView.rootWindowInsets?.displayCutout
            } else -> null
        }

        cut?.let { cutout ->
            val pixels = cutout.safeInsetTop
            if (topInsetHeight != pixels) {
                Log.v(TAG_SURFACE,
                    "top $pixels pixels are not available, reason: window inset")
                topInsetHeight = pixels
            }
        }
    }

    /* Called just before the activity is resumed by an intent */
    override fun onNewIntent(intent: Intent) {
        val scheme = intent.scheme
        Log.d(tag, "onNewIntent(): $scheme")
        super.onNewIntent(intent)
        setIntent(intent)
    }

    /* Called on permission result */
    override fun onRequestPermissionsResult(requestCode: Int, permissions:
        Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MANDATORY_PERMISSIONS_ID) {
            for (i in permissions.indices) {
                if (grantResults[i] != PackageManager.PERMISSION_GRANTED) {
                    Log.e(tag, "mandatory permission rejected: ${permissions[i]}. Bye!")
                    Toast.makeText(this, resources.getString(R.string.error_no_permissions),
                        Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    /* Called on activity result, available from KitKat onwards */
    @TargetApi(19)
    override fun onActivityResult(requestCode: Int, resultCode: Int, resultData: Intent?) {
        if (requestCode == ACTION_SAF_FILEPICKER_ID && resultCode == Activity.RESULT_OK) {
            val importPath = lastImportedPath ?: return
            resultData?.let {
                val clipData = it.clipData
                if (clipData != null) {
                    for (i in 0 until clipData.itemCount) {
                        val path = clipData.getItemAt(i)
                        path.uri.toFile(this, importPath)
                    }
                } else resultData.data?.toFile(this, importPath)
            }
        }
    }

    /* Called when the activity focus changes */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) setFullscreenLayout()
    }

    /* Called when the activity is going to be destroyed */
    public override fun onDestroy() {
        Log.v(tag, "onDestroy()")
        // Onyx: release the TouchHelper raw-drawing resources and unlock the
        // screen so the EPD can refresh after we exit.
        org.koreader.launcher.device.onyx.OnyxScribble.close()
        unregisterReceiver(event)
        super.onDestroy()
    }

    /*---------------------------------------------------------------
     *                         native callbacks                     *
     *--------------------------------------------------------------*/

    /* Called when the main thread is about to exit because of an error */
    @Suppress("unused")
    fun onNativeCrash() {
        MainApp.crashReport(applicationContext)
    }

    @Suppress("unused")
    fun hasRequiredPermissions(): Boolean {
        return hasMandatoryPermissions()
    }

    /*---------------------------------------------------------------
     *             override methods used by lua/JNI                *
     *--------------------------------------------------------------*/

    @Suppress("NewApi")
    override fun canIgnoreBatteryOptimizations(): Boolean {
        return if (MainApp.isAtLeastApi(Build.VERSION_CODES.M)) {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } else false
    }

    @Suppress("NewApi")
    override fun canWriteSystemSettings(): Boolean {
        return if (MainApp.isAtLeastApi(Build.VERSION_CODES.M)) {
            Settings.System.canWrite(this)
        } else true
    }

    override fun dictLookup(text: String?, action: String?, nullablePackage: String?) {
        text?.let { lookupText ->
            action?.let { lookupAction ->
                when (lookupAction) {
                    "aard2" -> aardAction(lookupText)
                    "colordict" -> colordictAction(lookupText, nullablePackage)
                    "quickdic" -> quickdicAction(lookupText)
                    "search" -> searchAction(lookupText, nullablePackage)
                    "send" -> sendAction(lookupText, nullablePackage)
                    "text" -> processTextAction(lookupText, nullablePackage)
                    else -> Log.w(tag, "Unsupported action $lookupAction")
                }
            } ?: Log.e(tag, "invalid lookup: no action")
        } ?: Log.e(tag, "invalid lookup: no text")
    }

    override fun download(url: String, name: String): Int {
        return updater.download(this, url, name)
    }

    override fun dumpLogs() {
        MainApp.dumpLogcat()
    }

    override fun einkUpdate(mode: Int) {
        val rootView = view ?: window.decorView.findViewById<View>(android.R.id.content)
        val modeName = when (mode) {
            1 -> "EPD_FULL"
            2 -> "EPD_PART"
            3 -> "EPD_A2"
            4 -> "EPD_AUTO"
            else -> "invalid"
        }

        if (modeName != "invalid") {
            Log.v(tag, String.format(Locale.US,
                "requesting epd update, type: %s", modeName))

            device.epd.setEpdMode(rootView, 0, 0, 0, 0, 0, 0, modeName)
        }
    }

    override fun einkUpdate(mode: Int, delay: Long, x: Int, y: Int, width: Int, height: Int) {
        val rootView = view ?: window.decorView.findViewById<View>(android.R.id.content)
        Log.v(tag, String.format(Locale.US,
            "requesting epd update, mode:%d, delay:%d, [x:%d, y:%d, w:%d, h:%d]",
            mode, delay, x, y, width, height))

        device.epd.setEpdMode(rootView, mode, delay, x, y, width, height, null)
    }

    /* Rockchip EBC fast-stroke waveform (HyRead M08P / RK3576 & friends).
     * Forces the A2 waveform via android.os.EinkManager for the duration of a
     * pen stroke so ink appears with notes-app-like latency; clears it on
     * stroke end. No-op where the eink service is absent. */
    override fun einkStrokeFast(enable: Boolean) =
        org.koreader.launcher.device.epd.rockchip.RkEinkFast.setStrokeFast(this, enable)

    /* Sony Direct-Handwriting (DHW) — kernel-level low-latency stylus path.
     * Backed by SonyDhw which reflects into the SystemUtil class shipped
     * alongside libSystemUtil.so. No-op on non-Sony devices. */
    override fun stylusDhwAvailable(): Boolean =
        org.koreader.launcher.device.sony.SonyDhw.isAvailable()
    override fun stylusDhwEnable()  =
        org.koreader.launcher.device.sony.SonyDhw.enable()
    override fun stylusDhwDisable() =
        org.koreader.launcher.device.sony.SonyDhw.disable()
    override fun stylusDhwSetArea(x: Int, y: Int, width: Int, height: Int,
                                  penWidthPx: Int, rotationDeg: Int) =
        org.koreader.launcher.device.sony.SonyDhw.setArea(x, y, width, height, penWidthPx, rotationDeg)
    override fun stylusDhwClearArea() =
        org.koreader.launcher.device.sony.SonyDhw.clearArea()

    // --- Sony stylus overlay (transparent SurfaceView ported from sony_draw) ---
    private val pendingStrokes = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var stylusListenerAttached = false

    override fun stylusOverlayAvailable(): Boolean = stylusOverlay != null

    @Volatile private var stylusActiveStroke = false
    override fun stylusOverlayOwnsSurface(): Boolean = stylusActiveStroke

    override fun stylusOverlayShow() {
        val so = stylusOverlay ?: return
        // StylusView IS the primary surface now; visibility is permanent. Just
        // attach the listener that drains finished strokes for Lua to persist.
        if (!stylusListenerAttached) {
            so.setStrokeListener(object : org.koreader.launcher.device.sony.StylusView.StrokeListener {
                override fun onStrokeFinished(points: MutableList<android.graphics.PointF>) {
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

    override fun stylusOverlayHide() {
        // No-op: the StylusView is the primary SurfaceView on Sony, we don't
        // hide it. The listener stays attached.
    }

    override fun stylusOverlayClear() {
        val so = stylusOverlay ?: return
        runOnUiThread { so.clear() }
        pendingStrokes.clear()
    }

    override fun stylusOverlayPollStroke(): String = pendingStrokes.poll() ?: ""

    override fun stylusOverlaySetPenWidth(widthPx: Float) {
        stylusOverlay?.setPenWidth(widthPx)
    }

    /* Supernote Manta firmware ink: pencil.koplugin drives these to
     * configure the EPDC pen overlay. All become no-ops on devices where
     * the service_myservice binder is absent. */
    override fun supernoteInkAvailable(): Boolean =
        org.koreader.launcher.device.supernote.SupernoteInk.isAvailable()

    override fun supernoteInkSetPen(type: Int, sizeEmr: Int, color: Int) =
        org.koreader.launcher.device.supernote.SupernoteInk.setPen(type, sizeEmr, color)

    override fun supernoteInkSetEraser(rectangular: Boolean, sizeEmr: Int) =
        org.koreader.launcher.device.supernote.SupernoteInk.setEraser(rectangular, sizeEmr)

    override fun supernoteInkClearAll() =
        org.koreader.launcher.device.supernote.SupernoteInk.clearAll()

    override fun supernoteInkSetFullScreenDisable(enable: Boolean) {
        val ink = org.koreader.launcher.device.supernote.SupernoteInk
        if (enable) {
            val w = getScreenWidth()
            val h = getScreenHeight()
            if (w > 0 && h > 0) ink.setFullScreenDisable(w, h)
        } else {
            ink.clearDisableAreas()
        }
    }

    /* Huawei MatePad Paper firmware Auto-HandWrite. pencil.koplugin drives
     * these; the HWSurfaceView overlay is built in onCreate. All no-ops on
     * devices without the android.eink framework. */
    override fun huaweiAhwAvailable(): Boolean =
        org.koreader.launcher.device.huawei.HuaweiAhw.isAvailable() &&
            org.koreader.launcher.device.huawei.HuaweiAhw.isOverlayReady()

    override fun huaweiAhwEnable(): Boolean =
        org.koreader.launcher.device.huawei.HuaweiAhw.enable()

    override fun huaweiAhwDisable() =
        org.koreader.launcher.device.huawei.HuaweiAhw.disable()

    override fun huaweiAhwSetPen(widthPx: Float, color: Int) =
        org.koreader.launcher.device.huawei.HuaweiAhw.setPen(widthPx, color)

    override fun huaweiAhwClear() =
        org.koreader.launcher.device.huawei.HuaweiAhw.clear()

    override fun huaweiAhwPollStroke(): String =
        org.koreader.launcher.device.huawei.HuaweiAhw.pollStroke()

    override fun huaweiAhwPollPenState(): String =
        org.koreader.launcher.device.huawei.HuaweiAhw.pollPenState()

    override fun huaweiAhwDropCurrentStroke() =
        org.koreader.launcher.device.huawei.HuaweiAhw.dropCurrentStroke()

    /* Onyx Boox stylus raw drawing (onyxsdk-pen TouchHelper). pencil.koplugin
     * drives these; all no-ops on non-Onyx devices. */
    override fun onyxScribbleAvailable(): Boolean =
        org.koreader.launcher.device.onyx.OnyxScribble.isAvailable()

    override fun onyxScribbleEnable() =
        org.koreader.launcher.device.onyx.OnyxScribble.enable()

    override fun onyxScribbleDisable() =
        org.koreader.launcher.device.onyx.OnyxScribble.disable()

    override fun onyxScribbleSetPenWidth(widthPx: Float) =
        org.koreader.launcher.device.onyx.OnyxScribble.setStrokeWidth(widthPx)

    override fun onyxScribbleSetStrokeStyle(style: Int) =
        org.koreader.launcher.device.onyx.OnyxScribble.setStrokeStyle(style)

    override fun onyxScribblePollStroke(): String =
        org.koreader.launcher.device.onyx.OnyxScribble.pollStroke()

    override fun onyxScribblePollErase(): String =
        org.koreader.launcher.device.onyx.OnyxScribble.pollErase()

    override fun onyxScribbleClear() =
        org.koreader.launcher.device.onyx.OnyxScribble.clear()

    override fun onyxScribbleResetFreeze() =
        org.koreader.launcher.device.onyx.OnyxScribble.resetFreeze()

    override fun stylusOverlayInjectEvent(action: Int, x: Float, y: Float, erase: Boolean) {
        val so = stylusOverlay ?: return
        // Mark "Java owns the surface" from DOWN until UP/CANCEL so that
        // KOReader's framebuffer_android skips its ANativeWindow_lock/blit
        // during the stroke. Pen strokes go through DHW + the overlay's
        // userspace render only; eraser strokes need KOReader's own refresh
        // path to show the erased regions immediately, so we do NOT gate
        // the framebuffer during an eraser stroke.
        if (!erase) {
            when (action) {
                android.view.MotionEvent.ACTION_DOWN  -> stylusActiveStroke = true
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL,
                android.view.MotionEvent.ACTION_POINTER_UP -> stylusActiveStroke = false
            }
        } else {
            stylusActiveStroke = false
        }
        so.injectStylusEvent(action, x, y, erase)
    }

    override fun enableFrontlightSwitch(): Boolean {
        return device.lights.enableFrontlightSwitch(this) == 1
    }

    override fun extractAssets(): Boolean {
        val ok = assets.extract(this)
        splashScreen = false
        return ok
    }

    override fun getBatteryLevel(): Int {
        return getBatteryState(true)
    }

    override fun getClipboardText(): String {
        val cd = CountDownLatch(1)
        val result = Box<String>()
        runOnUiThread {
            result.value = try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clipData: ClipData? = clipboard.primaryClip
                clipData?.getItemAt(0)?.text?.toString()?.trim() ?: ""
            } catch (e: Exception) {
                e.printStackTrace()
                ""
            } finally {
                cd.countDown()
            }
        }

        return try {
            cd.await()
            result.value ?: ""
        } catch (ex: InterruptedException) {
            ex.printStackTrace()
            ""
        }
    }

    override fun getDeviceProperties(): String {
        return device.properties
    }

    override fun getEinkConstants(): String {
        return String.format(Locale.US, "%d;%d;%d;%d;%d;%d;%d;%d",
            device.epd.getWaveformFull(),
            device.epd.getWaveformPartial(),
            device.epd.getWaveformFullUi(),
            device.epd.getWaveformPartialUi(),
            device.epd.getWaveformFast(),
            device.epd.getWaveformDelay(),
            device.epd.getWaveformDelayUi(),
            device.epd.getWaveformDelayFast())
    }

    override fun getEinkPlatform(): String {
        return device.einkPlatform
    }

    override fun getExternalPath(): String {
        return MainApp.storage_path
    }

    override fun getExternalSdPath(): String {
        return getSdcardPath() ?: "null"
    }

    override fun getFilePathFromIntent(): String? {
        return intent?.let {
            Log.i(tag, "New intent: $it.action")
            if (it.action == Intent.ACTION_VIEW) {
                it.data?.absolutePath(this)
            } else null
        }
    }

    override fun getFlavor(): String {
        return MainApp.FLAVOR
    }

    override fun getLastImportedPath(): String? {
        val current = lastImportedPath
        lastImportedPath = null
        return current
    }

    override fun getLightDialogState(): Int {
        return lightDialog.state
    }

    override fun getName(): String {
        return MainApp.NAME
    }

    override fun getNetworkInfo(): String {
        return networkInfo()
    }

    override fun getPlatformName(): String {
        return platform
    }

    override fun getScreenAvailableHeight(): Int {
        return getAvailableHeight()
    }

    override fun getScreenAvailableWidth(): Int {
        return getAvailableWidth()
    }

    override fun getScreenBrightness(): Int {
        return device.lights.getBrightness(this)
    }

    override fun getScreenHeight(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // We need to handle the notch in Portrait
            // NOTE: getScreenAvailableHeight does it automatically, but it also excludes the nav bar, when there's one :/
            if (getOrientationCompat(screenIsLandscape).and(1) == 0) {
                // getScreenOrientation returns LinuxFB rotation constants, Portrait rotations are always even
                getHeight() - topInsetHeight
            } else {
                getHeight()
            }
        } else {
            getHeight()
        }
    }

    override fun getScreenMaxBrightness(): Int {
        return device.lights.getMaxBrightness()
    }

    override fun getScreenMinBrightness(): Int {
        return device.lights.getMinBrightness()
    }

    override fun getScreenMaxWarmth(): Int {
        return device.lights.getMaxWarmth()
    }

    override fun getScreenMinWarmth(): Int {
        return device.lights.getMinWarmth()
    }

    override fun getScreenOrientation(): Int {
        return getOrientationCompat(screenIsLandscape)
    }

    override fun getScreenWarmth(): Int {
        return device.lights.getWarmth(this)
    }

    override fun getScreenWidth(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // We need to handle the notch in Landscape
            // NOTE: getScreenAvailableWidth does it automatically, but it also excludes the nav bar, when there's one :/
            if (getOrientationCompat(screenIsLandscape).and(1) == 1) {
                // getScreenOrientation returns LinuxFB rotation constants, Landscape rotations are always odd
                getWidth() - topInsetHeight
            } else {
                getWidth()
            }
        } else {
            getWidth()
        }
    }

    override fun getStatusBarHeight(): Int {
        return getBarHeight()
    }

    override fun getVersion(): String {
        return Build.VERSION.RELEASE
    }

    override fun hasBrokenLifecycle(): Boolean {
        return device.bugLifecycle
    }

    override fun hasClipboardText(): Boolean {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.let {
            (it.itemCount > 0)
        }?: false
    }

    override fun hasLights(): Boolean {
        return device.hasLights
    }

    override fun hasNativeRotation(): Boolean {
        return platform == "android" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
    }

    override fun hasOTAUpdates(): Boolean {
        return when (platform) {
            "chrome" -> false
            else -> MainApp.OTA_UPDATES
        }
    }

    override fun hasStandaloneWarmth(): Boolean {
        return device.lights.hasStandaloneWarmth()
    }

    override fun hasRuntimeChanges(): Boolean {
        return MainApp.RUNTIME_CHANGES
    }

    override fun installApk() {
        updater.install(this)
    }

    override fun isCharging(): Boolean {
        return (getBatteryState(false) == 1)
    }

    override fun isChromeOS(): Boolean {
        return when (platform) {
            "chrome" -> true
            else -> false
        }
    }

    override fun isColorScreen(): Boolean {
        return device.hasColorScreen
    }

    override fun isDebuggable(): Boolean {
        return MainApp.is_debug
    }

    override fun isEink(): Boolean {
        return device.hasEinkSupport
    }

    override fun isEinkFull(): Boolean {
        return device.hasFullEinkSupport
    }

    override fun isFullscreen(): Boolean {
        return if (Build.VERSION.SDK_INT == Build.VERSION_CODES.JELLY_BEAN_MR2) {
            fullscreen
        } else {
            false
        }
    }

    override fun isPackageEnabled(pkg: String): Boolean {
        return try {
            val pm = packageManager
            pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
            val enabled = pm.getApplicationInfo(pkg, 0).enabled
            enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    @SuppressLint("SdCardPath")
    override fun isPathInsideSandbox(path: String): Boolean {
        return when {
            path.startsWith("/sdcard") -> true
            path.startsWith(MainApp.storage_path) -> true
            else -> false
        }
    }

    override fun isActivityResumed(): Boolean {
        return isResumed
    }

    override fun isTv(): Boolean {
        return when (platform) {
            "android_tv" -> true
            else -> false
        }
    }

    override fun isWarmthDevice(): Boolean {
        return device.lights.hasWarmth()
    }

    override fun needsWakelocks(): Boolean {
        return device.needsWakelocks
    }

    override fun openLink(url: String): Boolean {
        val webpage = Uri.parse(url)
        val intent = Intent(Intent.ACTION_VIEW, webpage)
        return try {
            startActivity(intent)
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    override fun openWifiSettings() {
        openWifi()
    }

    override fun performHapticFeedback(constant: Int, force: Int) {
        val rootView = view ?: window.decorView.findViewById<View>(android.R.id.content)
        hapticFeedback(constant, force > 0, rootView)
    }

    @Suppress("NewApi")
    override fun requestIgnoreBatteryOptimizations(rationale: String, okButton: String, cancelButton: String) {
        if (MainApp.isAtLeastApi(Build.VERSION_CODES.M)) {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            requestSpecialPermission(intent, rationale, okButton, cancelButton)
        }
    }

    @Suppress("NewApi")
    override fun requestWriteSystemSettings(rationale: String, okButton: String, cancelButton: String) {
        if (MainApp.isAtLeastApi(Build.VERSION_CODES.M)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
            requestSpecialPermission(intent, rationale, okButton, cancelButton)
        }
    }

    override fun safFilePicker(path: String?): Boolean {
        lastImportedPath = path
        return path?.let { _ ->
            filePicker(ACTION_SAF_FILEPICKER_ID)
        } ?: false
    }

    override fun sendText(text: String, reason: String?, title: String?, mimetype: String?) {
        val sendIntent: Intent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, text)
            type = mimetype ?: "text/plain"
        }
        title?.let {
            sendIntent.putExtra(Intent.EXTRA_TITLE, it)
        }

        val chooser = Intent.createChooser(sendIntent, reason)
        try {
            startActivity(chooser)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun setClipboardText(text: String) {
        runOnUiThread {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("KOReader_clipboard", text))
        }
    }

    override fun setFullscreen(enabled: Boolean) {
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.JELLY_BEAN_MR2) {
            fullscreen = enabled
        }
    }

    override fun setIgnoreInput(enabled: Boolean) {
        runOnUiThread {
            if (enabled) {
                window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            }
        }
    }

    override fun setScreenBrightness(brightness: Int) {
        device.lights.setBrightness(this, brightness)
    }

    override fun setScreenOffTimeout(ms: Int) {
        timeout.setTimeout(this, ms)
    }

    override fun setScreenOrientation(orientation: Int) {
        setOrientationCompat(screenIsLandscape, orientation)
    }

    override fun setScreenWarmth(warmth: Int) {
        device.lights.setWarmth(this, warmth)
    }

    override fun showFrontlightDialog(title: String, dim: String, warmth: String,
                                      okButton: String, cancelButton: String) {
        lightDialog.show(this, device.lights, title, dim, warmth, okButton, cancelButton)
    }

    override fun showToast(message: String, longTimeout: Boolean) {
        val duration = if (longTimeout) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
        runOnUiThread {
            Toast.makeText(this, message, duration).show()
        }
    }

    override fun startTestActivity() {
        val intent = Intent(this, TestActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        startActivity(intent)
    }

    /*---------------------------------------------------------------
     *                       private methods                        *
     *--------------------------------------------------------------*/

    private fun drawSplashScreen(holder: SurfaceHolder) {
        if (splashScreen) {
            /* draw splash screen to surface */
            holder.lockCanvas()?.let { canvas ->
                try {
                    ContextCompat.getDrawable(this, R.drawable.splash_icon)?.let { splashDrawable ->
                        splashDrawable.setBounds(0, 0, canvas.width, canvas.height)
                        splashDrawable.draw(canvas)
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to draw splash screen:\n$e")
                }
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    private fun getBatteryState(isPercent: Boolean): Int {
        val intent = applicationContext.registerReceiver(null, BATTERY_FILTER)
        if (intent != null) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            val percent = level * 100 / scale

            return if (isPercent) {
                percent
            } else if (plugged == BatteryManager.BATTERY_PLUGGED_AC ||
                plugged == BatteryManager.BATTERY_PLUGGED_USB) {
                if (percent != 100) 1 else 0
            } else {
                0
            }
        } else {
            return 0
        }
    }

    @Suppress("NewApi")
    private fun hasMandatoryPermissions(): Boolean {
        return if (MainApp.isAtLeastApi(Build.VERSION_CODES.R)) {
            Environment.isExternalStorageManager()
        } else {
            (ContextCompat.checkSelfPermission(this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)
        }
    }

    @Suppress("NewApi")
    private fun requestMandatoryPermissions() {
        if (MainApp.isAtLeastApi(Build.VERSION_CODES.R)) {
            val intent = Intent().apply {
                action = Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                data = Uri.fromParts("package", packageName, null)
            }
            requestSpecialPermission(intent,
                resources.getString(R.string.permission_manage_storage),
                null, null)
        } else {
            ActivityCompat.requestPermissions(this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                MANDATORY_PERMISSIONS_ID)
        }
    }

    @Suppress("DEPRECATION")
    private fun setFullscreenLayout() {
        val decorView = window.decorView
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT ->
                decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            else -> decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LOW_PROFILE
        }
    }

    private class Box<T> {
        var value: T? = null
    }
}

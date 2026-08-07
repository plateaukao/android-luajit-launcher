package org.koreader.launcher

import androidx.annotation.WorkerThread

/* Declares methods that are exposed to lua via JNI
 * See https://github.com/koreader/android-luajit-launcher/blob/master/assets/android.lua */

@WorkerThread
interface LuaInterface {
    fun canIgnoreBatteryOptimizations(): Boolean
    fun canWriteSystemSettings(): Boolean
    fun dictLookup(text: String?, action: String?, nullablePackage: String?)
    fun download(url: String, name: String): Int
    fun dumpLogs()
    fun einkUpdate(mode: Int)
    fun einkUpdate(mode: Int, delay: Long, x: Int, y: Int, width: Int, height: Int)
    /** Rockchip EBC: force the A2 waveform for a pen stroke (enable=true) or
     *  clear the force (enable=false). No-op on non-rk30sdk devices. */
    fun einkStrokeFast(enable: Boolean)
    fun stylusDhwAvailable(): Boolean
    fun stylusDhwEnable()
    fun stylusDhwDisable()
    fun stylusDhwSetArea(x: Int, y: Int, width: Int, height: Int, penWidthPx: Int, rotationDeg: Int)
    fun stylusDhwClearArea()
    fun stylusOverlayAvailable(): Boolean
    fun stylusOverlayShow()
    fun stylusOverlayHide()
    fun stylusOverlayClear()
    fun stylusOverlayPollStroke(): String
    fun stylusOverlayInjectEvent(action: Int, x: Float, y: Float, erase: Boolean)
    /** Set the pen width in pixels used by the overlay's userspace stroke render. */
    fun stylusOverlaySetPenWidth(widthPx: Float)
    /** True while the StylusView is rendering and KOReader native should NOT
     *  commit page buffers (otherwise it wipes Java-rendered strokes). */
    fun stylusOverlayOwnsSurface(): Boolean
    /* Supernote Manta firmware-side stylus ink (`service_myservice` binder).
     * The firmware paints stroke pixels straight into the EPDC overlay; the
     * app just configures the pen and tells the firmware which screen areas
     * must not receive ink. No-op on non-Supernote Android. */
    fun supernoteInkAvailable(): Boolean
    fun supernoteInkSetPen(type: Int, sizeEmr: Int, color: Int)
    fun supernoteInkSetEraser(rectangular: Boolean, sizeEmr: Int)
    fun supernoteInkClearAll()
    fun supernoteInkSetFullScreenDisable(enable: Boolean)
    /* Huawei MatePad Paper firmware Auto-HandWrite (android.eink.* boot-classpath
     * framework). The firmware paints stylus ink to an HWSurfaceView overlay at
     * hardware speed and reports captured points back via IAhwTouchListener; the
     * app drains finished strokes (huaweiAhwPollStroke), bakes them into Screen.bb,
     * then clears the overlay. No-op on non-Huawei Android. */
    fun huaweiAhwAvailable(): Boolean
    fun huaweiAhwEnable(): Boolean
    fun huaweiAhwDisable()
    fun huaweiAhwSetPen(widthPx: Float, color: Int)
    fun huaweiAhwClear()
    fun huaweiAhwPollStroke(): String
    /** Live pen state for the hold-to-picker gesture: "down,x,y,maxDisp" or "up". */
    fun huaweiAhwPollPenState(): String
    /** Drop the in-flight stroke (a hold that opened the picker) + wipe its dot. */
    fun huaweiAhwDropCurrentStroke()
    /* Onyx Boox stylus raw drawing (onyxsdk-pen TouchHelper). The SDK paints
     * live ink on the EPD raw layer; the app drains finished strokes via
     * onyxScribblePollStroke and bakes them into Screen.bb. No-op on non-Onyx. */
    fun onyxScribbleAvailable(): Boolean
    fun onyxScribbleEnable()
    fun onyxScribbleDisable()
    fun onyxScribbleSetPenWidth(widthPx: Float)
    fun onyxScribbleSetStrokeStyle(style: Int)
    fun onyxScribblePollStroke(): String
    fun onyxScribblePollErase(): String
    fun onyxScribbleClear()
    fun onyxScribbleResetFreeze()
    fun enableFrontlightSwitch(): Boolean
    fun extractAssets(): Boolean
    fun getBatteryLevel(): Int
    fun getClipboardText(): String
    fun getDeviceProperties(): String
    fun getEinkConstants(): String
    fun getEinkPlatform(): String
    fun getExternalPath(): String
    fun getExternalSdPath(): String
    fun getFilePathFromIntent(): String?
    fun getFlavor(): String
    fun getLastImportedPath(): String?
    fun getLightDialogState(): Int
    fun getName(): String
    fun getNetworkInfo(): String
    fun getPlatformName(): String
    fun getScreenAvailableHeight(): Int
    fun getScreenAvailableWidth(): Int
    fun getScreenBrightness(): Int
    fun getScreenHeight(): Int
    fun getScreenMaxBrightness(): Int
    fun getScreenMinBrightness(): Int
    fun getScreenMaxWarmth(): Int
    fun getScreenMinWarmth(): Int
    fun getScreenOrientation(): Int
    fun getScreenWarmth(): Int
    fun getScreenWidth(): Int
    fun getStatusBarHeight(): Int
    fun getVersion(): String
    fun hasBrokenLifecycle(): Boolean
    fun hasBrokenTouchReport(): Boolean
    fun hasClipboardText(): Boolean
    fun hasLights(): Boolean
    fun hasNativeRotation(): Boolean
    fun hasOTAUpdates(): Boolean
    fun hasRuntimeChanges(): Boolean
    fun hasStandaloneWarmth(): Boolean
    fun installApk()
    fun isCharging(): Boolean
    fun isChromeOS(): Boolean
    fun isColorScreen(): Boolean
    fun isDebuggable(): Boolean
    fun isEink(): Boolean
    fun isEinkFull(): Boolean
    fun isFullscreen(): Boolean
    fun isPackageEnabled(pkg: String): Boolean
    fun isPathInsideSandbox(path: String): Boolean
    fun isActivityResumed(): Boolean
    fun isTv(): Boolean
    fun isWarmthDevice(): Boolean
    fun needsWakelocks(): Boolean
    fun openLink(url: String): Boolean
    fun openWifiSettings()
    fun performHapticFeedback(constant: Int, force: Int)
    fun requestIgnoreBatteryOptimizations(rationale: String, okButton: String, cancelButton: String)
    fun requestWriteSystemSettings(rationale: String, okButton: String, cancelButton: String)
    fun safFilePicker(path: String?): Boolean
    fun sendText(text: String, reason: String? = null, title: String? = null, mimetype: String? = null)
    fun setFullscreen(enabled: Boolean)
    fun setClipboardText(text: String)
    fun setIgnoreInput(enabled: Boolean)
    fun setScreenBrightness(brightness: Int)
    fun setScreenWarmth(warmth: Int)
    fun setScreenOffTimeout(ms: Int)
    fun setScreenOrientation(orientation: Int)
    fun startTestActivity()
    fun showFrontlightDialog(title: String, dim: String, warmth: String, okButton: String, cancelButton: String)
    fun showToast(message: String, longTimeout: Boolean)
}

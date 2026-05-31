package org.koreader.launcher.device.supernote

import android.content.Context
import android.graphics.Rect
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * Minimal reimplementation of `com.ratta.supernote.eventlibrary.HandWriteClient`.
 *
 * Talks to the Supernote firmware's pen-drawing daemon over Binder:
 *   service name:    service_myservice (legacy alias: service.myservice)
 *   interface token: android.demo.IMyService
 *
 * Unlike Sony DPT — where the app has to paint stroke ink itself via a
 * second SurfaceView + libSystemUtil.so DHW kernel toggle — the Supernote
 * firmware draws strokes straight to the EPDC overlay at sub-frame
 * latency. The app only tells the firmware:
 *   - which app owns the pen (sendWriteAppInfo)
 *   - which screen rectangles must NOT receive pen ink (setDisableAreas)
 *   - what the pen looks like (setPen / setEraser)
 *   - clear the overlay (clearAll)  — used after KOReader has baked the
 *     stroke into its own framebuffer so the firmware doesn't double-ink.
 *
 * On a real Supernote (Manta / Nomad / A5X2 / etc.) the binder lookup
 * succeeds and every call hits the firmware. On any other Android target
 * the lookup returns null and every call becomes a logged no-op, so the
 * same APK is safe to ship to non-Supernote devices.
 *
 * Port of `supernote_draw`'s SupernoteInk; the constants and binder
 * protocol are derived from the Document app's HandWriteClient on a Nomad
 * (deviceType=3 / A5X2). Verified against firmware live-decompile in
 * supernote_draw's jadx_out before porting.
 */
object SupernoteInk {
    private const val TAG = "SupernoteInk"
    // Current Nomad firmware uses "service_myservice"; older paths also try
    // the legacy "service.myservice" alias.
    private val SERVICE_NAMES = arrayOf("service_myservice", "service.myservice")
    private const val IFACE_TOKEN = "android.demo.IMyService"
    private const val APP_NAME = "koreader"

    object Pen {
        // Firmware pen codes from the Document app's penTypeArray on Nomad
        // (deviceType==3 / A5X2). Other integers may be accepted but render
        // as undifferentiated default strokes.
        const val NEEDLE = 10
        const val INK = 16
        const val MARK = 11
        const val CALLIGRAPHY = 15
    }

    object Color {
        const val BLACK = 0
        const val DARK_GRAY = -101
        const val GRAY = -102
        const val LIGHT_GRAY = 254
    }

    private const val TX_WRITE_APP_INFO = 0
    private const val TX_DISABLE_AREA = 1
    private const val TX_PEN = 2
    private const val TX_RECOGNITION = 5
    private const val TX_DRAW_BUFFER = 6

    @Volatile private var cached: IBinder? = null
    @Volatile private var context: Context? = null

    fun setContext(ctx: Context) {
        context = ctx.applicationContext
    }

    private fun binder(): IBinder? {
        cached?.let { if (it.isBinderAlive) return it }
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val get = sm.getMethod("getService", String::class.java)
            var found: IBinder? = null
            for (name in SERVICE_NAMES) {
                val b = get.invoke(null, name) as? IBinder
                if (b != null) {
                    Log.i(TAG, "found binder for \"$name\"")
                    found = b
                    break
                }
            }
            if (found == null) Log.i(TAG, "no binder for ${SERVICE_NAMES.toList()}")
            cached = found
            found
        } catch (t: Throwable) {
            Log.w(TAG, "ServiceManager.getService failed: ${t.message}")
            null
        }
    }

    fun isAvailable(): Boolean = binder() != null

    fun sendWriteAppInfo(mode: Int = 0, value: Int = 0) =
        send(TX_WRITE_APP_INFO) { it.writeInt(mode); it.writeInt(value) }

    fun setDisableAreas(rects: List<Rect>) {
        if (rects.isEmpty()) return
        send(TX_DISABLE_AREA) { p ->
            p.writeInt(rects.size)
            for (r in rects) {
                p.writeInt(r.left)
                p.writeInt(r.top)
                p.writeInt(r.width())
                p.writeInt(r.height())
                p.writeInt(0)
            }
        }
    }

    fun setFullScreenDisable(width: Int, height: Int) =
        send(TX_DISABLE_AREA) { p ->
            p.writeInt(1)
            p.writeInt(0); p.writeInt(0)
            p.writeInt(width); p.writeInt(height)
            p.writeInt(0)
        }

    /** No-op when the input rects list is empty — used to re-enable ink everywhere. */
    fun clearDisableAreas() = send(TX_DISABLE_AREA) { it.writeInt(0) }

    fun setPen(type: Int, sizeEmr: Int, color: Int) =
        send(TX_PEN) {
            it.writeInt(type)
            it.writeInt(sizeEmr)
            it.writeInt(color)
        }

    fun setEraser(rectangular: Boolean, sizeEmr: Int) =
        send(TX_PEN) {
            it.writeInt(if (rectangular) 3 else 1)
            it.writeInt(sizeEmr)
            it.writeInt(255)
        }

    fun clearAll() = send(TX_DRAW_BUFFER) { it.writeInt(255); it.writeInt(0) }

    private inline fun send(code: Int, write: (Parcel) -> Unit) {
        val b = binder() ?: run {
            Log.v(TAG, "binder null; skipping tx=$code")
            return
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IFACE_TOKEN)
            data.writeString(APP_NAME)
            write(data)
            b.transact(code, data, reply, 0)
            Log.v(TAG, "tx=$code reply=${reply.readString()}")
        } catch (t: Throwable) {
            Log.w(TAG, "transact(code=$code) failed", t)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * Enable Supernote's full-UI auto-refresh mode while the app is
     * foregrounded. Required so the firmware paints stylus ink at every
     * point on screen, not just inside its own apps' designated regions.
     */
    fun enableFullUiAuto(enable: Boolean) {
        val ctx = context ?: run {
            Log.w(TAG, "enableFullUiAuto($enable) skipped: no context")
            return
        }
        try {
            val eink = ctx.getSystemService("eink") ?: run {
                Log.v(TAG, "getSystemService(\"eink\") returned null")
                return
            }
            eink.javaClass
                .getMethod("enableFullUiAuto", Boolean::class.javaPrimitiveType)
                .invoke(eink, enable)
        } catch (t: Throwable) {
            Log.v(TAG, "enableFullUiAuto($enable) failed: ${t.message}")
        }
    }
}

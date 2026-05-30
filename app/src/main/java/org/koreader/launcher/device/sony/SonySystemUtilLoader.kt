package org.koreader.launcher.device.sony

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Runtime loader for `libSystemUtil.so`, the Sony DPT JNI library that
 * exposes Direct Handwriting (DHW). The library is proprietary to Sony and
 * ships at `/system/lib/libSystemUtil.so` on every DPT-CP1 / DPT-RP1; it is
 * not bundled with the APK.
 *
 * Sony's framework class `com.sony.infras.dp_libraries.systemutil.SystemUtil`
 * is reachable via reflection from third-party apps, but its native methods
 * (`nativeSetDhwState` etc.) are only registered once `libSystemUtil.so` is
 * loaded into the process. On a Sony DPT, that does NOT happen automatically
 * for third-party processes — the class's static initializer is wired
 * against Sony's own DigitalPaperApp's classloader. We have to `System.load`
 * the .so ourselves before any DHW reflection call, or the kernel-fast
 * stroke path silently no-ops.
 *
 * `nativeLibraryDir` is read-only from third-party apps, so we copy the .so
 * to `filesDir` once and load from there. On non-Sony devices the source
 * file is absent; [ensureLoaded] returns false and callers degrade.
 */
object SonySystemUtilLoader {
    private const val TAG = "SonySystemUtilLoader"
    private const val SOURCE = "/system/lib/libSystemUtil.so"

    @Volatile private var loaded: Boolean = false

    /** @return true once libSystemUtil.so is loaded into this process. */
    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        if (loaded) return true
        val src = File(SOURCE)
        if (!src.canRead()) {
            Log.i(TAG, "$SOURCE not readable — not a Sony DPT, skipping")
            return false
        }
        return try {
            val dst = File(context.filesDir, "libSystemUtil.so")
            if (!dst.exists() || dst.length() != src.length()) {
                src.copyTo(dst, overwrite = true)
                Log.i(TAG, "Extracted libSystemUtil.so → ${dst.absolutePath} (${dst.length()} bytes)")
            }
            System.load(dst.absolutePath)
            loaded = true
            Log.i(TAG, "libSystemUtil.so loaded")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to load libSystemUtil.so", t)
            false
        }
    }
}

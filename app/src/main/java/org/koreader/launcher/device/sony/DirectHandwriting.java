package org.koreader.launcher.device.sony;

import android.graphics.Rect;

/**
 * Thin wrapper that matches sony_draw's DirectHandwriting API but delegates
 * to {@link SonyDhw}, which reflects into Sony's framework SystemUtil
 * (com.sony.infras.dp_libraries.systemutil.SystemUtil shipped in
 * /system/framework/android.policy.jar on DPT devices). No local
 * SystemUtil stub — bundling one collides with R8 instrumentation.
 */
public final class DirectHandwriting {
    private DirectHandwriting() {}

    public static void enable()  { SonyDhw.INSTANCE.enable(); }
    public static void disable() { SonyDhw.INSTANCE.disable(); }
    public static void clearAllowArea() { SonyDhw.INSTANCE.clearArea(); }

    /** rect must be in absolute screen coordinates. */
    public static void setAllowArea(Rect rect, int strokePixelWidth, int rotationDeg) {
        if (rect == null || rect.isEmpty()) return;
        SonyDhw.INSTANCE.setArea(rect.left, rect.top, rect.width(), rect.height(),
                                 strokePixelWidth, rotationDeg);
    }
}

--[[--
Vendor stylus / e-ink JNI wrappers for pencil.koplugin:

  - Rockchip EBC fast-stroke waveform (HyRead M08P / RK3576)
  - Sony DPT Direct-Handwriting (DHW) + StylusView overlay
  - Supernote firmware EPDC ink (service_myservice binder)
  - Huawei MatePad Paper Auto-HandWrite
  - Onyx Boox scribble (onyxsdk-pen TouchHelper)

Kept out of android.lua (an upstream file) so the fork delta there stays a
few lines. Loaded from android.lua's run() via android.asset_loader; the
returned function receives the android module table plus the JNI and ffi
locals it decorates the table with. Every wrapper is a no-op on devices
without the corresponding vendor service.
--]]

return function(android, JNI, ffi)
    --- Rockchip EBC fast-stroke waveform (HyRead M08P / RK3576 & friends).
    -- Forces the A2 EBC waveform via android.os.EinkManager while a pen stroke
    -- is in flight (enable=true) and clears it on stroke end (enable=false).
    -- No-op where the eink system service is absent.
    android.einkStrokeFast = function(enable)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "einkStrokeFast",
                "(Z)V",
                ffi.new("int32_t", enable and 1 or 0)
            )
        end)
    end

    --- Sony DPT Direct-Handwriting (kernel low-latency pen path).
    -- All no-ops on non-Sony Android devices.
    android.stylusDhwAvailable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "stylusDhwAvailable",
                "()Z"
            )
        end)
        return result
    end

    android.stylusDhwEnable = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusDhwEnable",
                "()V"
            )
        end)
    end

    android.stylusDhwDisable = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusDhwDisable",
                "()V"
            )
        end)
    end

    --- Register an allow-rect for kernel pen rendering.
    -- @int x screen x of top-left
    -- @int y screen y of top-left
    -- @int w width
    -- @int h height
    -- @int pen_width pen stroke width in pixels (clamped >= 1)
    -- @int rotation_deg display rotation in degrees (0 or 90)
    android.stylusDhwSetArea = function(x, y, w, h, pen_width, rotation_deg)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusDhwSetArea",
                "(IIIIII)V",
                ffi.new("int32_t", x),
                ffi.new("int32_t", y),
                ffi.new("int32_t", w),
                ffi.new("int32_t", h),
                ffi.new("int32_t", pen_width),
                ffi.new("int32_t", rotation_deg or 0)
            )
        end)
    end

    android.stylusDhwClearArea = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusDhwClearArea",
                "()V"
            )
        end)
    end

    --- Sony stylus overlay: a transparent SurfaceView attached on top of
    -- KOReader's NativeSurfaceView. Stroke capture + DU/GC16 rendering +
    -- DHW kernel paint live entirely in Java (ported from sony_draw).
    -- Lua's job is just enable/disable + draining completed strokes for
    -- persistence.
    android.stylusOverlayAvailable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "stylusOverlayAvailable",
                "()Z"
            )
        end)
        return result
    end

    android.stylusOverlayShow = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "stylusOverlayShow", "()V")
        end)
    end

    android.stylusOverlayHide = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "stylusOverlayHide", "()V")
        end)
    end

    android.stylusOverlayClear = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "stylusOverlayClear", "()V")
        end)
    end

    --- Pull one completed stroke (returned as "x1,y1,x2,y2,..." or "").
    -- Call repeatedly until "" to drain the queue.
    android.stylusOverlayOwnsSurface = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "stylusOverlayOwnsSurface",
                "()Z"
            )
        end)
        return result
    end

    android.stylusOverlayInjectEvent = function(action, x, y, erase)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusOverlayInjectEvent",
                "(IFFZ)V",
                ffi.new("int32_t", action),
                ffi.new("float", x),
                ffi.new("float", y),
                ffi.new("int32_t", erase and 1 or 0)
            )
        end)
    end

    android.stylusOverlayPollStroke = function()
        return JNI:context(android.app.activity.vm, function(jni)
            local s = jni:callObjectMethod(
                android.app.activity.clazz,
                "stylusOverlayPollStroke",
                "()Ljava/lang/String;"
            )
            return jni:to_string(s)
        end)
    end

    --- Set the pen width (pixels) used by StylusView's per-segment render.
    android.stylusOverlaySetPenWidth = function(width_px)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "stylusOverlaySetPenWidth",
                "(F)V",
                ffi.new("float", width_px)
            )
        end)
    end

    --- Supernote Manta firmware-side stylus ink.
    -- The Supernote firmware draws stroke pixels directly to the EPDC
    -- overlay via the `service_myservice` binder; the app only configures
    -- the pen + tells the firmware which screen areas must skip ink. All
    -- no-ops on devices without that binder, so it's safe to call
    -- unconditionally from the pencil plugin.
    android.supernoteInkAvailable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "supernoteInkAvailable",
                "()Z"
            )
        end)
        return result
    end

    --- Configure the firmware pen.
    -- @int pen_type   firmware pen code (10 needle, 16 ink, 11 mark, 15 calligraphy)
    -- @int size_emr   EMR pen width (firmware-native units, e.g. 1000 ~ medium ink)
    -- @int color      firmware color (0 black, -101 dgray, -102 gray, 254 light)
    android.supernoteInkSetPen = function(pen_type, size_emr, color)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "supernoteInkSetPen",
                "(III)V",
                ffi.new("int32_t", pen_type),
                ffi.new("int32_t", size_emr),
                ffi.new("int32_t", color)
            )
        end)
    end

    --- Switch the firmware to eraser feedback. The actual stroke removal
    -- is done by KOReader's own eraser logic; this just gives the user
    -- visual feedback of the eraser tip while it moves.
    android.supernoteInkSetEraser = function(rectangular, size_emr)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "supernoteInkSetEraser",
                "(ZI)V",
                ffi.new("int32_t", rectangular and 1 or 0),
                ffi.new("int32_t", size_emr)
            )
        end)
    end

    --- Clear the EPDC ink overlay. Call after KOReader has baked the
    -- finished stroke into Screen.bb so the firmware's transient ink
    -- doesn't double-print on top of the persistent stroke.
    android.supernoteInkClearAll = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "supernoteInkClearAll",
                "()V"
            )
        end)
    end

    --- Toggle the "no ink anywhere on screen" guard. Set true while a
    -- menu / dialog / overlay is up so taps in those areas don't paint
    -- stray firmware ink; set false to re-enable ink everywhere.
    android.supernoteInkSetFullScreenDisable = function(enable)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "supernoteInkSetFullScreenDisable",
                "(Z)V",
                ffi.new("int32_t", enable and 1 or 0)
            )
        end)
    end

    --- Huawei MatePad Paper firmware Auto-HandWrite (android.eink.* framework).
    -- The firmware paints stylus ink onto an HWSurfaceView overlay at hardware
    -- speed and reports captured points back via IAhwTouchListener; the pencil
    -- plugin drains finished strokes via huaweiAhwPollStroke, bakes them into
    -- Screen.bb, then clears the overlay. All no-ops on non-Huawei devices.
    android.huaweiAhwAvailable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "huaweiAhwAvailable",
                "()Z"
            )
        end)
        return result
    end

    --- Turn on firmware Auto-HandWrite capture+paint for the pen tip.
    -- Returns true once active. Idempotent and safe to retry — the overlay's
    -- FB surface may not exist until its surfaceCreated fires.
    android.huaweiAhwEnable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "huaweiAhwEnable",
                "()Z"
            )
        end)
        return result
    end

    android.huaweiAhwDisable = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "huaweiAhwDisable", "()V")
        end)
    end

    --- Set the firmware pen for the live in-stroke preview.
    -- @number width_px pen stroke width in pixels
    -- @int color ARGB color int (firmware is grayscale; preview is black/gray)
    android.huaweiAhwSetPen = function(width_px, color)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "huaweiAhwSetPen",
                "(FI)V",
                ffi.new("float", width_px),
                ffi.new("int32_t", color)
            )
        end)
    end

    --- Clear the firmware ink overlay (after KOReader bakes the stroke).
    android.huaweiAhwClear = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "huaweiAhwClear", "()V")
        end)
    end

    --- Pull one completed stroke ("x1,y1,x2,y2,..." or ""). Drain until "".
    android.huaweiAhwPollStroke = function()
        return JNI:context(android.app.activity.vm, function(jni)
            local s = jni:callObjectMethod(
                android.app.activity.clazz,
                "huaweiAhwPollStroke",
                "()Ljava/lang/String;"
            )
            return jni:to_string(s)
        end)
    end

    --- Live pen state for the hold-to-picker gesture: "down,x,y,maxDisp" or "up".
    -- The firmware consumes the stylus, so the plugin can't see the pen-hold via
    -- its normal input path; it polls this instead to drive the picker timer.
    android.huaweiAhwPollPenState = function()
        return JNI:context(android.app.activity.vm, function(jni)
            local s = jni:callObjectMethod(
                android.app.activity.clazz,
                "huaweiAhwPollPenState",
                "()Ljava/lang/String;"
            )
            return jni:to_string(s)
        end)
    end

    --- Drop the in-flight stroke (a hold that opened the picker, not ink) and
    -- wipe the firmware dot it painted.
    android.huaweiAhwDropCurrentStroke = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "huaweiAhwDropCurrentStroke", "()V")
        end)
    end

    --- Onyx Boox stylus raw drawing (onyxsdk-pen TouchHelper).
    -- The SDK paints live ink on the EPD raw layer at sub-frame latency; the
    -- pencil plugin drains finished strokes via onyxScribblePollStroke and
    -- bakes them into Screen.bb for persistence. All no-ops on non-Onyx.
    android.onyxScribbleAvailable = function()
        local result = false
        JNI:context(android.app.activity.vm, function(jni)
            result = jni:callBooleanMethod(
                android.app.activity.clazz,
                "onyxScribbleAvailable",
                "()Z"
            )
        end)
        return result
    end

    --- Enter raw scribble mode (ink flows, normal refresh freezes).
    android.onyxScribbleEnable = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "onyxScribbleEnable", "()V")
        end)
    end

    --- Leave raw scribble mode.
    android.onyxScribbleDisable = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "onyxScribbleDisable", "()V")
        end)
    end

    --- Set the SDK stroke width in pixels.
    android.onyxScribbleSetPenWidth = function(width_px)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "onyxScribbleSetPenWidth",
                "(F)V",
                ffi.new("float", width_px)
            )
        end)
    end

    --- Set the SDK stroke style (0 fountain, 1 pencil).
    android.onyxScribbleSetStrokeStyle = function(style)
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(
                android.app.activity.clazz,
                "onyxScribbleSetStrokeStyle",
                "(I)V",
                ffi.new("int32_t", style)
            )
        end)
    end

    --- Pull one completed pen stroke as "x,y;x,y;..." (or "" when drained).
    android.onyxScribblePollStroke = function()
        return JNI:context(android.app.activity.vm, function(jni)
            local s = jni:callObjectMethod(
                android.app.activity.clazz,
                "onyxScribblePollStroke",
                "()Ljava/lang/String;"
            )
            return jni:to_string(s)
        end)
    end

    --- Pull one completed eraser stroke as "x,y;x,y;..." (or "" when drained).
    android.onyxScribblePollErase = function()
        return JNI:context(android.app.activity.vm, function(jni)
            local s = jni:callObjectMethod(
                android.app.activity.clazz,
                "onyxScribblePollErase",
                "()Ljava/lang/String;"
            )
            return jni:to_string(s)
        end)
    end

    --- Flush the raw ink layer and re-enter raw mode, so KOReader's repaint
    -- (Screen.bb with the baked stroke) becomes the source of truth.
    android.onyxScribbleClear = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "onyxScribbleClear", "()V")
        end)
    end

    --- Light per-stroke commit: briefly drop the SDK raw render so the EPD
    -- shows KOReader's just-baked stroke, then resume raw rendering. Call
    -- after baking + partial-refreshing a finished stroke.
    android.onyxScribbleResetFreeze = function()
        JNI:context(android.app.activity.vm, function(jni)
            jni:callVoidMethod(android.app.activity.clazz, "onyxScribbleResetFreeze", "()V")
        end)
    end
end

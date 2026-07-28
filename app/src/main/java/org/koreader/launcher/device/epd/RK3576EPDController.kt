/* RK3576 EPD Controller (HyRead M08P and similar rk30sdk-based RK3576 e-books).
 *
 * Like the RK3566 controller, the EBC waveform is mediated by the `eink`
 * system service (android.os.EinkManager); we reflect into it via the shared
 * RK35xxEPDController.requestEpdMode() helper.
 *
 * getMode() is "full-only", so KOReader does NOT route partial / UI / fast
 * refreshes through setEpdMode — those are plain surface posts, and the EBC's
 * own auto waveform (plus the per-stroke A2 force in RkEinkFast, toggled from
 * input_android.lua) decides their latency. Only full refreshes reach here:
 * framebuffer_android's rockchip _updateFull path calls einkUpdate(EPD_FULL),
 * which we turn into one clean full frame via the eink service. */

package org.koreader.launcher.device.epd

import org.koreader.launcher.device.EPDInterface
import org.koreader.launcher.device.epd.rockchip.RK35xxEPDController

class RK3576EPDController : RK35xxEPDController(), EPDInterface {

    override fun getPlatform(): String {
        return "rockchip"
    }

    override fun getMode(): String {
        return "full-only"
    }

    override fun getWaveformFull(): Int {
        // EPD_AUTO so framebuffer_android's _updateFull() issues einkUpdate(0),
        // which maps to "invalid" and never calls setEpdMode -> no eink-service
        // calls. On the M08P the eink service is SELinux-gated to system apps,
        // so any setForceMode / sendOneFullFrame would just throw; we let the
        // EBC's own auto waveform drive full refreshes instead.
        return EPD_AUTO
    }

    override fun getWaveformPartial(): Int {
        return EPD_AUTO
    }

    override fun getWaveformFullUi(): Int {
        return EPD_AUTO
    }

    override fun getWaveformPartialUi(): Int {
        return EPD_AUTO
    }

    override fun getWaveformFast(): Int {
        return EPD_AUTO
    }

    override fun getWaveformDelay(): Int {
        return EPD_AUTO
    }

    override fun getWaveformDelayUi(): Int {
        return EPD_AUTO
    }

    override fun getWaveformDelayFast(): Int {
        return EPD_AUTO
    }

    override fun needsView(): Boolean {
        return true
    }

    override fun setEpdMode(targetView: android.view.View,
                            mode: Int, delay: Long,
                            x: Int, y: Int, width: Int, height: Int, epdMode: String?)
    {
        // No-op: the eink service is SELinux-gated to system apps on this
        // device, so driving it from here only throws. isEink stays true (good
        // for KOReader's e-ink UI behaviour) and the EBC auto waveform handles
        // refreshes; per-stroke A2 (RkEinkFast) is likewise a no-op when gated.
    }

    override fun resume() {}
    override fun pause() {}
}

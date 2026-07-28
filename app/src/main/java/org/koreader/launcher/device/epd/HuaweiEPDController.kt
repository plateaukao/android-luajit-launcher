/* Huawei e-ink EPD controller (MatePad Paper / HMW-W09, Kirin 820E).
 *
 * Huawei's e-ink waveform pipeline lives inside SurfaceFlinger (libeinksfpatch.so)
 * and is driven by the android.eink.* boot-classpath framework, NOT by a
 * per-refresh ioctl the app issues. So this controller does not route partial /
 * UI / fast refreshes through setEpdMode — those are plain surface posts whose
 * waveform the system picks. Stylus ink is handled separately by HuaweiAhw
 * (firmware Auto-HandWrite on an HWSurfaceView overlay).
 *
 * Its jobs are minimal but important:
 *   - getPlatform() != "none"  => KOReader treats the screen as e-ink (good UI).
 *   - needsView() == true      => the launcher uses the SurfaceView path, which
 *     is what lets MainActivity stack the HWSurfaceView AHW overlay on top.
 */

package org.koreader.launcher.device.epd

import org.koreader.launcher.device.EPDInterface

class HuaweiEPDController : EPDInterface {

    override fun getPlatform(): String {
        return "huawei"
    }

    override fun getMode(): String {
        return "full-only"
    }

    override fun getWaveformFull(): Int {
        return 0
    }

    override fun getWaveformPartial(): Int {
        return 0
    }

    override fun getWaveformFullUi(): Int {
        return 0
    }

    override fun getWaveformPartialUi(): Int {
        return 0
    }

    override fun getWaveformFast(): Int {
        return 0
    }

    override fun getWaveformDelay(): Int {
        return 0
    }

    override fun getWaveformDelayUi(): Int {
        return 0
    }

    override fun getWaveformDelayFast(): Int {
        return 0
    }

    override fun needsView(): Boolean {
        return true
    }

    override fun setEpdMode(targetView: android.view.View,
                            mode: Int, delay: Long,
                            x: Int, y: Int, width: Int, height: Int, epdMode: String?) {
        // No-op: the Huawei eink framework / SurfaceFlinger drives waveforms; we
        // don't issue per-refresh mode changes here.
    }

    override fun resume() {}
    override fun pause() {}
}

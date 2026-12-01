package dev.alder

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.view.Display
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util

/** What this TV can decode and show, checked once per launch (the codec list takes a few ms). */
class Device internal constructor(val hevc: Boolean, val av1: Boolean, val dolbyVision: Boolean, val hdr: Boolean, val height: Int) {
    companion object {
        @Volatile private var known: Device? = null

        @androidx.annotation.OptIn(UnstableApi::class)
        fun of(context: Context): Device = known ?: run {
            val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
            val types = decoders.flatMap { it.supportedTypes.asList() }.map { it.lowercase() }.toSet()
            // A decoder is software (slow) when it is Google's OMX.google / c2.android software codec; only a hardware
            // decoder gives VLC-class smoothness. HEVC must play through hardware: a software HEVC decoder (e.g.
            // OMX.google.hevc.decoder) decodes in realtime on the CPU and stutters, so treat HEVC as unsupported there
            // and let the player pick H.264 (hardware) instead — the Android analog of not software-transcoding HEVC.
            fun hardware(c: android.media.MediaCodecInfo): Boolean {
                if (android.os.Build.VERSION.SDK_INT >= 29) return c.isHardwareAccelerated
                val n = c.name.lowercase()
                return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains("software"))
            }
            val hevcHw = decoders.any { "video/hevc" in it.supportedTypes && hardware(it) }
            // Dolby Vision means profile 5 at 4K (web releases with no HDR10 base). Having a Dolby Vision decoder isn't
            // enough: the test TV has four and none takes dvhe.05.06, so those files never showed a picture.
            val dv5 = decoders.filter { "video/dolby-vision" in it.supportedTypes }.any { c ->
                c.getCapabilitiesForType("video/dolby-vision").profileLevels.any {
                    it.profile == CodecProfileLevel.DolbyVisionProfileDvheStn && it.level >= CodecProfileLevel.DolbyVisionLevelUhd24
                }
            }
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            val hdr = android.os.Build.VERSION.SDK_INT >= 24 && display.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true
            val modeSize = Util.getCurrentDisplayModeSize(context, display)
            val height = maxOf(
                minOf(modeSize.x, modeSize.y),
                display.supportedModes.maxOfOrNull { minOf(it.physicalWidth, it.physicalHeight) } ?: 0
            )
            Device(hevcHw, "video/av01" in types, dv5, hdr, height)
                .also { known = it }
        }
    }
}

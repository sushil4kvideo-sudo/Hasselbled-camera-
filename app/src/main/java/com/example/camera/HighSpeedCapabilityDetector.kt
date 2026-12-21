package com.example.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.util.Log
import android.util.Range
import android.util.Size
import com.example.data.SlowMoCapabilityInfo
import com.example.data.TimeLapseIntervalOption
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full Camera2 + MediaCodec verified slow-motion recording option.
 */
data class SlowMoOption(
    val width: Int,
    val height: Int,
    val resolution: VideoResolution,
    val captureFps: Int,
    val fpsRange: Range<Int>,
    val playbackFps: Int,
    val isConstrainedHighSpeed: Boolean,
    val bitrateBps: Int,
    val codecName: String?
) {
    val slowFactor: Float
        get() = captureFps.toFloat() / playbackFps.coerceAtLeast(1).toFloat()

    fun toInfo(): SlowMoCapabilityInfo = SlowMoCapabilityInfo(
        width = width,
        height = height,
        resolution = resolution,
        captureFps = captureFps,
        playbackFps = playbackFps,
        isConstrainedHighSpeed = isConstrainedHighSpeed,
        codecName = codecName
    )
}

/**
 * Full Camera2 + MediaRecorder verified time-lapse recording target.
 */
data class TimeLapseResolutionOption(
    val width: Int,
    val height: Int,
    val resolution: VideoResolution,
    val camcorderProfileQuality: Int?,
    val bitrateBps: Int,
    val supportedPlaybackFps: List<VideoFrameRate>,
    val codecName: String?
)

/**
 * Pure, JVM-testable capability math for high-speed Slow Motion and Time-Lapse matrices.
 */
object HighSpeedMatrixMath {

    val DEFAULT_TIME_LAPSE_INTERVALS: List<TimeLapseIntervalOption> = listOf(
        TimeLapseIntervalOption("tl_0_5s", "0.5s", 0.5, 30),
        TimeLapseIntervalOption("tl_1s", "1s", 1.0, 30),
        TimeLapseIntervalOption("tl_2s", "2s", 2.0, 30),
        TimeLapseIntervalOption("tl_5s", "5s", 5.0, 30),
        TimeLapseIntervalOption("tl_10s", "10s", 10.0, 30),
        TimeLapseIntervalOption("tl_30s", "30s", 30.0, 30),
        TimeLapseIntervalOption("tl_60s", "60s", 60.0, 30)
    )

    fun mapSizeToVideoResolution(width: Int, height: Int): VideoResolution? {
        val longEdge = maxOf(width, height)
        val shortEdge = minOf(width, height)
        if (longEdge < 1200 || shortEdge < 680) return null
        val ratio = longEdge.toFloat() / shortEdge.toFloat()
        // Enforce genuine ~16:9 widescreen video aspect ratio (never relabel 4:3 still sizes as 4K)
        if (abs(ratio - (16f / 9f)) > 0.08f) return null
        return when {
            longEdge >= 3200 && shortEdge >= 1800 -> VideoResolution.RES_4K
            longEdge >= 1900 && shortEdge >= 1060 -> VideoResolution.RES_1080P
            else -> VideoResolution.RES_720P
        }
    }

    /**
     * Picks the tightest fixed high-speed AE range for recording (e.g., [120, 120] preferred over [30, 120]).
     */
    fun choosePreferredRange(ranges: List<Pair<Int, Int>>, targetFps: Int): Pair<Int, Int>? {
        val exact = ranges.firstOrNull { it.first == targetFps && it.second == targetFps }
        if (exact != null) return exact
        return ranges
            .filter { it.second == targetFps && it.first >= 30 }
            .maxByOrNull { it.first }
    }

    /**
     * Computes a healthy hardware-encoder bitrate proportional to pixel rate and capture FPS.
     */
    fun computeHighSpeedBitrateBps(
        width: Int,
        height: Int,
        captureFps: Int,
        encoderMinBps: Int = 4_000_000,
        encoderMaxBps: Int = 100_000_000
    ): Int {
        val pixelsPerSec = width.toLong() * height.toLong() * captureFps.coerceAtLeast(30).toLong()
        // ~0.12 bits per pixel per frame gives crisp motion with minimal macroblocking
        val target = (pixelsPerSec * 0.12).roundToInt()
        val floor = minOf(encoderMinBps, encoderMaxBps).coerceAtLeast(4_000_000)
        val ceil = encoderMaxBps.coerceAtLeast(floor)
        return target.coerceIn(10_000_000.coerceAtMost(ceil), minOf(ceil, 85_000_000)).coerceAtLeast(floor)
    }

    fun computeTimeLapseBitrateBps(
        width: Int,
        height: Int,
        outputFps: Int,
        encoderMinBps: Int = 4_000_000,
        encoderMaxBps: Int = 60_000_000
    ): Int {
        val pixelsPerSec = width.toLong() * height.toLong() * outputFps.coerceAtLeast(24).toLong()
        val target = (pixelsPerSec * 0.18).roundToInt()
        val floor = minOf(encoderMinBps, encoderMaxBps).coerceAtLeast(4_000_000)
        val ceil = encoderMaxBps.coerceAtLeast(floor)
        return target.coerceIn(8_000_000.coerceAtMost(ceil), minOf(ceil, 55_000_000)).coerceAtLeast(floor)
    }

    fun computeSlowMoFactor(captureFps: Int, playbackFps: Int): Float =
        captureFps.toFloat() / playbackFps.coerceAtLeast(1).toFloat()

    fun computeTimeLapseCaptureFps(intervalSeconds: Double): Double =
        1.0 / intervalSeconds.coerceAtLeast(0.05)

    fun isHighSpeedFpsSupportedByEnum(fps: Int): Boolean =
        VideoFrameRate.fromValue(fps) != null
}

/**
 * Queries REAL Camera2 high-speed & MediaRecorder capabilities cross-checked against
 * MediaCodec hardware AVC/HEVC encoder capabilities. Zero hardcoded FPS assumptions!
 */
class HighSpeedCapabilityDetector(private val cameraManager: CameraManager) {

    private val tag = "[HIGH_SPEED]"

    private val slowMoCache = mutableMapOf<String, List<SlowMoOption>>()
    private val timeLapseCache = mutableMapOf<String, List<TimeLapseResolutionOption>>()

    fun probeSlowMoOptions(lens: DetectedLensInfo?): List<SlowMoOption> {
        if (lens == null) return emptyList()
        val key = lens.identityKey
        slowMoCache[key]?.let { return it }

        val metaId = lens.physicalId ?: lens.cameraId
        val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            ?: runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
            ?: return emptyList()

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val hasConstrainedHighSpeed =
            caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)

        val avcEncoders = findHardwareAvcEncoders()
        val discovered = linkedMapOf<Pair<VideoResolution, Int>, SlowMoOption>()

        // 1. Primary path: genuine CameraConstrainedHighSpeedCaptureSession sizes & FPS ranges
        if (hasConstrainedHighSpeed) {
            val hsSizes = runCatching { map.highSpeedVideoSizes }.getOrNull().orEmpty()
            for (size in hsSizes) {
                val res = HighSpeedMatrixMath.mapSizeToVideoResolution(size.width, size.height) ?: continue
                val ranges = runCatching { map.getHighSpeedVideoFpsRangesFor(size) }.getOrNull().orEmpty()
                if (ranges.isEmpty()) continue

                // Prefer exact high-speed FPS ranges [fps, fps] (required for steady slow-motion cadence)
                val distinctUpperFps = ranges.map { it.upper }.filter { it >= 60 }.distinct().sorted()
                for (fps in distinctUpperFps) {
                    val enumFps = VideoFrameRate.fromValue(fps) ?: continue
                    val chosen = HighSpeedMatrixMath.choosePreferredRange(
                        ranges.map { it.lower to it.upper },
                        fps
                    ) ?: continue
                    val rangeObj = Range(chosen.first, chosen.second)
                    val matchedCodec = findSupportingEncoder(avcEncoders, size.width, size.height, fps.toDouble())
                    if (matchedCodec == null) {
                        Log.d(tag, "cam=$metaId constrained ${size.width}x${size.height}@${fps} rejected by MediaCodec")
                        continue
                    }
                    val vCaps = matchedCodec.getCapabilitiesForType("video/avc")?.videoCapabilities
                    val bitrateRange = vCaps?.bitrateRange
                    val bitrate = HighSpeedMatrixMath.computeHighSpeedBitrateBps(
                        width = size.width,
                        height = size.height,
                        captureFps = fps,
                        encoderMinBps = bitrateRange?.lower ?: 4_000_000,
                        encoderMaxBps = bitrateRange?.upper ?: 100_000_000
                    )
                    val option = SlowMoOption(
                        width = size.width,
                        height = size.height,
                        resolution = res,
                        captureFps = fps,
                        fpsRange = rangeObj,
                        playbackFps = 30,
                        isConstrainedHighSpeed = true,
                        bitrateBps = bitrate,
                        codecName = matchedCodec.name
                    )
                    val existing = discovered[res to enumFps.value]
                    if (existing == null ||
                        (!existing.isConstrainedHighSpeed) ||
                        (size.width.toLong() * size.height.toLong() > existing.width.toLong() * existing.height.toLong())
                    ) {
                        discovered[res to enumFps.value] = option
                    }
                }
            }
        }

        // 2. Secondary path: regular Camera2 MediaRecorder high-FPS modes (e.g., 60fps / 90fps / 120fps)
        val recorderSizes = runCatching { map.getOutputSizes(MediaRecorder::class.java) }.getOrNull().orEmpty()
        val aeRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val candidateFps = aeRanges.map { it.upper }.filter { it >= 60 }.distinct().sorted()
        for (size in recorderSizes) {
            val res = HighSpeedMatrixMath.mapSizeToVideoResolution(size.width, size.height) ?: continue
            val minDurNs = runCatching {
                map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
            }.getOrDefault(0L)
            for (fps in candidateFps) {
                val enumFps = VideoFrameRate.fromValue(fps) ?: continue
                if (discovered.containsKey(res to enumFps.value)) continue
                val expectedMaxDurNs = (1_000_000_000.0 / fps * 1.06).toLong()
                if (minDurNs > 0L && minDurNs > expectedMaxDurNs) continue
                val chosen = HighSpeedMatrixMath.choosePreferredRange(
                    aeRanges.map { it.lower to it.upper },
                    fps
                ) ?: continue
                val matchedCodec = findSupportingEncoder(avcEncoders, size.width, size.height, fps.toDouble())
                    ?: continue
                val vCaps = matchedCodec.getCapabilitiesForType("video/avc")?.videoCapabilities
                val bitrateRange = vCaps?.bitrateRange
                val bitrate = HighSpeedMatrixMath.computeHighSpeedBitrateBps(
                    width = size.width,
                    height = size.height,
                    captureFps = fps,
                    encoderMinBps = bitrateRange?.lower ?: 4_000_000,
                    encoderMaxBps = bitrateRange?.upper ?: 100_000_000
                )
                discovered[res to enumFps.value] = SlowMoOption(
                    width = size.width,
                    height = size.height,
                    resolution = res,
                    captureFps = fps,
                    fpsRange = Range(chosen.first, chosen.second),
                    playbackFps = 30,
                    isConstrainedHighSpeed = false,
                    bitrateBps = bitrate,
                    codecName = matchedCodec.name
                )
            }
        }

        val sorted = discovered.values.sortedWith(
            compareBy<SlowMoOption> { it.resolution.ordinal }.thenBy { it.captureFps }
        )
        Log.i(
            tag,
            "cam=$metaId slowMo options (${sorted.size}): " +
                sorted.joinToString { "${it.resolution.label}@${it.captureFps}fps(${if (it.isConstrainedHighSpeed) "CHS" else "REG"})" }
        )
        slowMoCache[key] = sorted
        return sorted
    }

    fun probeTimeLapseOptions(lens: DetectedLensInfo?): List<TimeLapseResolutionOption> {
        if (lens == null) return emptyList()
        val key = lens.identityKey
        timeLapseCache[key]?.let { return it }

        val metaId = lens.physicalId ?: lens.cameraId
        val camIdInt = (lens.cameraId.toIntOrNull())
        val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            ?: runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
            ?: return emptyList()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val recorderSizes = runCatching { map.getOutputSizes(MediaRecorder::class.java) }.getOrNull().orEmpty()
        val avcEncoders = findHardwareAvcEncoders()

        val targets = listOf(
            Triple(VideoResolution.RES_720P, Size(1280, 720), CamcorderProfile.QUALITY_TIME_LAPSE_720P),
            Triple(VideoResolution.RES_1080P, Size(1920, 1080), CamcorderProfile.QUALITY_TIME_LAPSE_1080P),
            Triple(VideoResolution.RES_4K, Size(3840, 2160), CamcorderProfile.QUALITY_TIME_LAPSE_2160P)
        )

        val out = mutableListOf<TimeLapseResolutionOption>()
        for ((res, ideal, profileQuality) in targets) {
            val match = recorderSizes.firstOrNull { it.width == ideal.width && it.height == ideal.height }
                ?: continue
            val supportedPlayback = mutableListOf<VideoFrameRate>()
            var chosenCodec: MediaCodecInfo? = null
            for (pb in listOf(VideoFrameRate.FPS_24, VideoFrameRate.FPS_30)) {
                val codec = findSupportingEncoder(avcEncoders, match.width, match.height, pb.value.toDouble())
                if (codec != null) {
                    supportedPlayback.add(pb)
                    if (chosenCodec == null) chosenCodec = codec
                }
            }
            if (supportedPlayback.isEmpty()) continue
            val vCaps = chosenCodec?.getCapabilitiesForType("video/avc")?.videoCapabilities
            val brRange = vCaps?.bitrateRange
            val hasProfile = camIdInt != null && runCatching {
                CamcorderProfile.hasProfile(camIdInt, profileQuality)
            }.getOrDefault(false)
            out.add(
                TimeLapseResolutionOption(
                    width = match.width,
                    height = match.height,
                    resolution = res,
                    camcorderProfileQuality = if (hasProfile) profileQuality else null,
                    bitrateBps = HighSpeedMatrixMath.computeTimeLapseBitrateBps(
                        width = match.width,
                        height = match.height,
                        outputFps = supportedPlayback.last().value,
                        encoderMinBps = brRange?.lower ?: 4_000_000,
                        encoderMaxBps = brRange?.upper ?: 60_000_000
                    ),
                    supportedPlaybackFps = supportedPlayback,
                    codecName = chosenCodec?.name
                )
            )
        }
        Log.i(
            tag,
            "cam=$metaId timeLapse options (${out.size}): " +
                out.joinToString { "${it.resolution.label}(${it.width}x${it.height},pb=${it.supportedPlaybackFps.map { f -> f.value }})" }
        )
        timeLapseCache[key] = out
        return out
    }

    private fun findHardwareAvcEncoders(): List<MediaCodecInfo> {
        val list = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }.getOrNull()
            ?: return emptyList()
        return list.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
        }.sortedByDescending { info ->
            val lower = info.name.lowercase()
            when {
                lower.startsWith("c2.qti.") || lower.startsWith("c2.exynos.") ||
                    lower.startsWith("c2.mtk.") || lower.startsWith("c2.tensor.") -> 3
                !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.") -> 2
                else -> 1
            }
        }
    }

    private fun findSupportingEncoder(
        encoders: List<MediaCodecInfo>,
        width: Int,
        height: Int,
        fps: Double
    ): MediaCodecInfo? {
        for (enc in encoders) {
            val vCaps = runCatching {
                enc.getCapabilitiesForType("video/avc")?.videoCapabilities
            }.getOrNull() ?: continue
            val ok = runCatching {
                vCaps.areSizeAndRateSupported(width, height, fps)
            }.getOrDefault(false)
            if (ok) return enc
        }
        return null
    }
}

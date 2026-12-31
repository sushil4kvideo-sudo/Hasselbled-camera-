package com.example.camera

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.CamcorderProfile
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.example.data.SlowMoCapabilityInfo
import com.example.data.TimeLapseIntervalOption
import com.example.data.VideoFrameRate
import com.example.data.VideoResolution
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full Camera2 + MediaCodec verified constrained high-speed slow-motion recording option.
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
 * Full Camera2 + MediaCodec verified time-lapse recording target.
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
 * Pure, JVM-testable presentation-timestamp math for Slow Motion encoding.
 * Guarantees strictly monotonic slow-motion PTS regardless of OEM HAL quirks:
 *  - 120 FPS capture -> 30 FPS playback = exact 4x slow motion
 *  - 240 FPS capture -> 30 FPS playback = exact 8x slow motion
 *  - 480 FPS capture -> 30 FPS playback = exact 16x slow motion
 */
object SlowMoTimestampMath {

    /**
     * Computes exact presentation timestamp in microseconds for the N-th encoded frame
     * (0-based) so the finalized MP4 plays back permanently at [playbackFps].
     */
    fun computePlaybackPtsUs(frameIndex: Long, playbackFps: Int): Long {
        val safeFps = playbackFps.coerceAtLeast(1).toLong()
        val safeIdx = frameIndex.coerceAtLeast(0L)
        return (safeIdx * 1_000_000L) / safeFps
    }

    /**
     * Computes expected real-time capture duration (ms) from sensor timestamps and
     * measured effective sensor FPS.
     */
    fun computeMeasuredCaptureFps(
        frameCount: Long,
        firstTimestampNs: Long,
        lastTimestampNs: Long
    ): Double {
        if (frameCount < 2L || lastTimestampNs <= firstTimestampNs) return 0.0
        val elapsedSec = (lastTimestampNs - firstTimestampNs).toDouble() / 1_000_000_000.0
        if (elapsedSec <= 0.0) return 0.0
        return (frameCount - 1L).toDouble() / elapsedSec
    }

    /**
     * Computes expected output MP4 playback duration (ms) for a given encoded frame count.
     */
    fun computeExpectedOutputDurationMs(encodedFrames: Long, playbackFps: Int): Long {
        if (encodedFrames <= 0L) return 0L
        return (encodedFrames * 1000L) / playbackFps.coerceAtLeast(1).toLong()
    }

    /**
     * Computes effective slow-motion ratio from measured capture FPS (or target if unavailable).
     */
    fun computeEffectiveSlowFactor(measuredCaptureFps: Double, targetCaptureFps: Int, playbackFps: Int): Double {
        val effective = if (measuredCaptureFps > 1.0) measuredCaptureFps else targetCaptureFps.toDouble()
        return effective / playbackFps.coerceAtLeast(1).toDouble()
    }

    /**
     * Estimates dropped frame count when comparing camera frames received against target rate.
     */
    fun estimateDroppedFrames(
        capturedFrames: Long,
        firstTimestampNs: Long,
        lastTimestampNs: Long,
        targetCaptureFps: Int
    ): Long {
        if (capturedFrames < 2L || lastTimestampNs <= firstTimestampNs || targetCaptureFps <= 0) return 0L
        val elapsedSec = (lastTimestampNs - firstTimestampNs).toDouble() / 1_000_000_000.0
        val expected = (elapsedSec * targetCaptureFps.toDouble()).roundToInt().toLong() + 1L
        return (expected - capturedFrames).coerceAtLeast(0L)
    }
}

/**
 * Pure, JVM-testable interval scheduling and timestamp math for Time-Lapse encoding.
 */
object TimeLapseScheduleMath {

    fun intervalSecondsToMs(intervalSeconds: Double): Long =
        (intervalSeconds.coerceAtLeast(0.1) * 1000.0).roundToInt().toLong().coerceAtLeast(100L)

    fun computePlaybackPtsUs(frameIndex: Long, outputFps: Int): Long {
        val safeFps = outputFps.coerceAtLeast(1).toLong()
        val safeIdx = frameIndex.coerceAtLeast(0L)
        return (safeIdx * 1_000_000L) / safeFps
    }

    fun computeSpeedupFactor(intervalSeconds: Double, outputFps: Int): Double =
        intervalSeconds.coerceAtLeast(0.05) * outputFps.coerceAtLeast(1).toDouble()

    fun computeExpectedOutputDurationMs(capturedFrames: Long, outputFps: Int): Long {
        if (capturedFrames <= 0L) return 0L
        return (capturedFrames * 1000L) / outputFps.coerceAtLeast(1).toLong()
    }

    /**
     * Formats an interval cleanly for pills and status summaries (e.g., 0.5s, 1s, 30s).
     */
    fun formatIntervalShort(intervalSeconds: Double): String =
        if (intervalSeconds < 1.0) String.format(java.util.Locale.US, "%.1fs", intervalSeconds)
        else if (abs(intervalSeconds - intervalSeconds.roundToInt()) < 0.01) "${intervalSeconds.roundToInt()}s"
        else String.format(java.util.Locale.US, "%.1fs", intervalSeconds)
}

/**
 * Pure, JVM-testable center-crop & rotation transform math for raw Camera2 `TextureView` preview.
 * Prevents horizontal/vertical stretching across ALL aspect ratios (16:9, 19.5:9, 20:9, 4:3)
 * and ALL display rotations (0, 90, 180, 270) for both portrait- and landscape-mounted sensors.
 */
data class PreviewTransformParams(
    val preScaleX: Float,
    val preScaleY: Float,
    val postScale: Float,
    val rotateDegrees: Float,
    val pivotX: Float,
    val pivotY: Float
) {
    /**
     * Total rendered width of the uncropped camera frame in view pixels (after rotation).
     */
    fun renderedContentWidth(viewWidth: Float, viewHeight: Float): Float {
        val rot = ((rotateDegrees % 360f) + 360f) % 360f
        val swapped = abs(rot - 90f) < 1f || abs(rot - 270f) < 1f
        val w = viewWidth * preScaleX * postScale
        val h = viewHeight * preScaleY * postScale
        return if (swapped) h else w
    }

    /**
     * Total rendered height of the uncropped camera frame in view pixels (after rotation).
     */
    fun renderedContentHeight(viewWidth: Float, viewHeight: Float): Float {
        val rot = ((rotateDegrees % 360f) + 360f) % 360f
        val swapped = abs(rot - 90f) < 1f || abs(rot - 270f) < 1f
        val w = viewWidth * preScaleX * postScale
        val h = viewHeight * preScaleY * postScale
        return if (swapped) w else h
    }
}

object NativePreviewTransformMath {

    fun computeTransform(
        viewWidth: Float,
        viewHeight: Float,
        streamWidth: Int,
        streamHeight: Int,
        sensorOrientation: Int,
        displayRotationEnum: Int
    ): PreviewTransformParams? {
        if (viewWidth <= 1f || viewHeight <= 1f || streamWidth <= 0 || streamHeight <= 0) return null

        val normSensor = ((sensorOrientation % 360) + 360) % 360
        val sensorPortraitMounted = (normSensor == 90 || normSensor == 270)
        // Upright content dimensions at display ROTATION_0 (TextureView auto-orients BufferQueue for ROTATION_0)
        val rot0W = (if (sensorPortraitMounted) streamHeight else streamWidth).toFloat()
        val rot0H = (if (sensorPortraitMounted) streamWidth else streamHeight).toFloat()
        val cx = viewWidth * 0.5f
        val cy = viewHeight * 0.5f

        return when (displayRotationEnum) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> {
                // Canonical Android Camera2 TextureView landscape correction:
                // 1. Undo TextureView's implicit stretch by mapping view -> rot0 buffer dims.
                // 2. Uniformly scale so rotated buffer covers the landscape view (center-crop).
                // 3. Rotate +/-90° upright for ROTATION_90 (270° / -90°) or ROTATION_270 (+90°).
                val preSx = rot0W / viewWidth
                val preSy = rot0H / viewHeight
                val coverScale = maxOf(viewWidth / rot0H, viewHeight / rot0W)
                val rotDeg = if (displayRotationEnum == Surface.ROTATION_90) 270f else 90f
                PreviewTransformParams(
                    preScaleX = preSx,
                    preScaleY = preSy,
                    postScale = coverScale,
                    rotateDegrees = rotDeg,
                    pivotX = cx,
                    pivotY = cy
                )
            }
            Surface.ROTATION_180 -> {
                val coverScale = maxOf(viewWidth / rot0W, viewHeight / rot0H)
                PreviewTransformParams(
                    preScaleX = rot0W / viewWidth,
                    preScaleY = rot0H / viewHeight,
                    postScale = coverScale,
                    rotateDegrees = 180f,
                    pivotX = cx,
                    pivotY = cy
                )
            }
            else -> {
                // ROTATION_0: BufferQueue already rotated camera stream upright to (rot0W x rot0H).
                // Apply uniform center-crop so view receives exact sensor aspect with zero stretch.
                val coverScale = maxOf(viewWidth / rot0W, viewHeight / rot0H)
                PreviewTransformParams(
                    preScaleX = rot0W / viewWidth,
                    preScaleY = rot0H / viewHeight,
                    postScale = coverScale,
                    rotateDegrees = 0f,
                    pivotX = cx,
                    pivotY = cy
                )
            }
        }
    }
}

/**
 * Pure, JVM-testable capability math for high-speed Slow Motion and Time-Lapse matrices.
 */
object HighSpeedMatrixMath {

    /** Minimum FPS required to qualify as genuine high-speed slow motion (120 FPS = 4x at 30 FPS). */
    const val MIN_SLOW_MO_CAPTURE_FPS: Int = 120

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
     * Filters raw Camera2 high-speed FPS ranges to genuine slow-motion targets (>= 120 FPS).
     * Never mixes normal video 30/60 FPS ranges into high-speed slow-motion capabilities.
     */
    fun filterGenuineSlowMoFpsTargets(ranges: List<Pair<Int, Int>>): List<Int> =
        ranges.map { it.second }
            .filter { it >= MIN_SLOW_MO_CAPTURE_FPS && isHighSpeedFpsSupportedByEnum(it) }
            .distinct()
            .sorted()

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
 * MediaCodec hardware AVC encoder capabilities.
 *
 * Strictly separates genuine `CONSTRAINED_HIGH_SPEED_VIDEO` Slow Motion (>= 120 FPS)
 * from normal video `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` — zero fake/mixed modes!
 */
class HighSpeedCapabilityDetector(private val cameraManager: CameraManager) {

    private val tag = "[HIGH_SPEED]"

    private val slowMoCache = mutableMapOf<String, List<SlowMoOption>>()
    private val timeLapseCache = mutableMapOf<String, List<TimeLapseResolutionOption>>()

    fun clearCache() {
        slowMoCache.clear()
        timeLapseCache.clear()
    }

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

        if (!hasConstrainedHighSpeed) {
            Log.i(tag, "cam=$metaId lacks REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO — 0 Slow-Mo modes")
            slowMoCache[key] = emptyList()
            return emptyList()
        }

        val avcEncoders = findHardwareAvcEncoders()
        val discovered = linkedMapOf<Pair<VideoResolution, Int>, SlowMoOption>()
        val hsSizes = runCatching { map.highSpeedVideoSizes }.getOrNull().orEmpty()

        for (size in hsSizes) {
            val res = HighSpeedMatrixMath.mapSizeToVideoResolution(size.width, size.height) ?: continue
            val ranges = runCatching { map.getHighSpeedVideoFpsRangesFor(size) }.getOrNull().orEmpty()
            if (ranges.isEmpty()) continue

            // Strictly genuine high-speed slow-motion targets (>= 120 FPS). Never mix 30/60 FPS!
            val targetFpsList = HighSpeedMatrixMath.filterGenuineSlowMoFpsTargets(
                ranges.map { it.lower to it.upper }
            )
            for (fps in targetFpsList) {
                val enumFps = VideoFrameRate.fromValue(fps) ?: continue
                val chosen = HighSpeedMatrixMath.choosePreferredRange(
                    ranges.map { it.lower to it.upper },
                    fps
                ) ?: continue
                val rangeObj = Range(chosen.first, chosen.second)
                // Cross-verify Camera2 accepts this exact (size, fpsRange) pairing
                val supportedSizesForRange = runCatching { map.getHighSpeedVideoSizesFor(rangeObj) }.getOrNull().orEmpty()
                if (supportedSizesForRange.isNotEmpty() && supportedSizesForRange.none {
                        it.width == size.width && it.height == size.height
                    }
                ) {
                    Log.d(tag, "cam=$metaId ${size.width}x${size.height} missing from getHighSpeedVideoSizesFor($rangeObj)")
                    continue
                }
                val matchedCodec = findSupportingEncoder(avcEncoders, size.width, size.height, fps.toDouble())
                if (matchedCodec == null) {
                    Log.d(tag, "cam=$metaId CHS ${size.width}x${size.height}@${fps} rejected by MediaCodec")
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
                    size.width.toLong() * size.height.toLong() > existing.width.toLong() * existing.height.toLong()
                ) {
                    discovered[res to enumFps.value] = option
                }
            }
        }

        val sorted = discovered.values.sortedWith(
            compareBy<SlowMoOption> { it.resolution.ordinal }.thenBy { it.captureFps }
        )
        Log.i(
            tag,
            "cam=$metaId genuine CHS slowMo options (${sorted.size}): " +
                sorted.joinToString { "${it.resolution.label}(${it.width}x${it.height})@${it.captureFps}fps[${it.fpsRange.lower}-${it.fpsRange.upper}]" }
        )
        slowMoCache[key] = sorted
        return sorted
    }

    fun probeTimeLapseOptions(lens: DetectedLensInfo?): List<TimeLapseResolutionOption> {
        if (lens == null) return emptyList()
        val key = lens.identityKey
        timeLapseCache[key]?.let { return it }

        val metaId = lens.physicalId ?: lens.cameraId
        val camIdInt = lens.cameraId.toIntOrNull()
        val chars = runCatching { cameraManager.getCameraCharacteristics(metaId) }.getOrNull()
            ?: runCatching { cameraManager.getCameraCharacteristics(lens.cameraId) }.getOrNull()
            ?: return emptyList()
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val recorderSizes = runCatching { map.getOutputSizes(MediaRecorder::class.java) }.getOrNull().orEmpty()
        val previewSizes = runCatching { map.getOutputSizes(SurfaceTexture::class.java) }.getOrNull().orEmpty()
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
            // Confirm SurfaceTexture preview also supports this exact 16:9 size (prevents HAL crop mismatch)
            val hasMatchingPreview = previewSizes.isEmpty() || previewSizes.any {
                it.width == match.width && it.height == match.height
            }
            if (!hasMatchingPreview) {
                Log.d(tag, "cam=$metaId timeLapse ${match.width}x${match.height} missing matching SurfaceTexture size")
                continue
            }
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

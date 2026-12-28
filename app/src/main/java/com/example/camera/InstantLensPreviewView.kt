package com.example.camera

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.animation.TimeInterpolator
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * Oppo-style persistent dual native preview.
 *
 * Each rear sensor owns a dedicated TextureView/SurfaceTexture. Camera2 keeps both outputs
 * streaming in the background; a lens switch only changes which already-warm TextureView is
 * visible. The YUV/GPU viewfinder remains mounted underneath for the recording pipeline.
 */
class InstantLensPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private data class StreamConfig(
        val size: Size,
        val sensorOrientation: Int
    )

    private val mainTextureView = TextureView(context)
    private val ultraWideTextureView = TextureView(context)

    private var mainConfig: StreamConfig? = null
    private var ultraWideConfig: StreamConfig? = null
    private var displayRotationEnum: Int = Surface.ROTATION_0
    private var mainSurface: Surface? = null
    private var ultraWideSurface: Surface? = null
    private var mainTexture: SurfaceTexture? = null
    private var ultraWideTexture: SurfaceTexture? = null
    private var pendingSurfaceCallback: ((Surface, Surface) -> Unit)? = null

    @Volatile
    private var mainFirstFrame = false
    @Volatile
    private var ultraWideFirstFrame = false
    @Volatile
    private var mainLastFrameTimestampNs: Long = 0L
    @Volatile
    private var ultraWideLastFrameTimestampNs: Long = 0L
    @Volatile
    private var activeUltraWide = false
    @Volatile
    private var handoffZoomRatio = 1.0f
    @Volatile
    private var handoffUltraWideEquivalent = 0.7f
    private var mainPrewarmedFrameCount = 0
    private var ultraWidePrewarmedFrameCount = 0
    private var mainLastFrameUpdateAtMs = 0L
    private var ultraWideLastFrameUpdateAtMs = 0L

    private var lensTransitionRunning = false
    private var awaitingTargetFrame = false
    private var awaitingTargetTimestampNs = 0L
    private var awaitingTargetIsUltraWide = false
    private var awaitingFrameBasedHandoff = true
    private var frameHandoffWarmupCount = 0
    private var frameHandoffBlendCount = 0
    private var frameHandoffEstimatedIntervalNs = 33_333_333L
    private var frameHandoffHasMeasuredInterval = false
    private var frameHandoffPreviousProgress = 0f
    private var holdTimeoutRunnable: Runnable? = null
    private var lensTransitionGeneration = 0
    private var lensTransitionAnimator: ValueAnimator? = null
    private val frameHandoffWarmupFrames = 2
    private var frameHandoffRequiredFrames = 16
    private val maxFrameHoldMs = 900L
    private val maxHandoffAlphaStep = 0.30f
    @Volatile private var lensOverlapDurationMs = 300L
    private val lensTransitionInterpolator = TimeInterpolator { input ->
        evaluateOppoZoomTransitionProgress(input)
    }

    var onPreviewFrameAvailable: ((isUltraWide: Boolean) -> Unit)? = null
    var onPreviewSurfaceDestroyed: ((isUltraWide: Boolean) -> Unit)? = null

    val isMainFrameReady: Boolean get() = mainFirstFrame
    val isUltraWideFrameReady: Boolean get() = ultraWideFirstFrame
    fun isFrameReady(isUltraWide: Boolean): Boolean =
        if (isUltraWide) ultraWideFirstFrame else mainFirstFrame

    val activeTextureView: TextureView
        get() = if (activeUltraWide) ultraWideTextureView else mainTextureView

    init {
        clipChildren = true
        clipToPadding = true
        setBackgroundColor(android.graphics.Color.TRANSPARENT)

        addView(
            mainTextureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            ultraWideTextureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        mainTextureView.isOpaque = true
        ultraWideTextureView.isOpaque = true
        mainTextureView.alpha = 1f
        ultraWideTextureView.alpha = 0f
        mainTextureView.surfaceTextureListener = listener(isUltraWide = false)
        ultraWideTextureView.surfaceTextureListener = listener(isUltraWide = true)
    }

    /**
     * Supplies exact per-sensor PRIVATE preview sizes before either capture session is created.
     * Both SurfaceTextures remain alive and are returned together; callers map the returned
     * main/ultra-wide surfaces to primary/standby according to the selected lens.
     */
    fun providePreviewSurfaces(
        mainSize: Size,
        ultraWideSize: Size,
        mainSensorOrientation: Int,
        ultraWideSensorOrientation: Int,
        displayRotation: Int,
        onReady: (mainSurface: Surface, ultraWideSurface: Surface) -> Unit
    ) {
        mainConfig = StreamConfig(mainSize, mainSensorOrientation)
        ultraWideConfig = StreamConfig(ultraWideSize, ultraWideSensorOrientation)
        displayRotationEnum = displayRotation
        lensTransitionGeneration++
        cancelPendingHold()
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        mainFirstFrame = false
        ultraWideFirstFrame = false
        mainLastFrameTimestampNs = 0L
        ultraWideLastFrameTimestampNs = 0L
        mainPrewarmedFrameCount = 0
        ultraWidePrewarmedFrameCount = 0
        mainLastFrameUpdateAtMs = 0L
        ultraWideLastFrameUpdateAtMs = 0L
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE
        mainTextureView.alpha = 0f
        ultraWideTextureView.alpha = 0f
        pendingSurfaceCallback = onReady

        configureTexture(mainTextureView, mainTexture, mainConfig, isUltraWide = false)
        configureTexture(ultraWideTextureView, ultraWideTexture, ultraWideConfig, isUltraWide = true)
        deliverSurfacesIfReady()
    }

    private fun cancelPendingHold() {
        awaitingTargetFrame = false
        awaitingTargetTimestampNs = 0L
        awaitingFrameBasedHandoff = true
        frameHandoffWarmupCount = 0
        frameHandoffBlendCount = 0
        frameHandoffEstimatedIntervalNs = 33_333_333L
        frameHandoffHasMeasuredInterval = false
        frameHandoffPreviousProgress = 0f
        holdTimeoutRunnable?.let { removeCallbacks(it) }
        holdTimeoutRunnable = null
    }

    private fun finishFrameBasedHandoff(enabled: Boolean, generation: Int) {
        if (generation != lensTransitionGeneration) return
        cancelPendingHold()
        lensTransitionAnimator = null
        applyFinalLensLayer(enabled)
    }

    /**
     * Counts only genuinely new SurfaceTexture buffers from the incoming sensor. Oppo's
     * two-frame warm-up is retained before the 16-frame cosine blend begins; the outgoing
     * TextureView stays fully opaque underneath so the composite never dips to black.
     */
    fun updateHandoffZoomRatio(globalZoom: Float, ultraWideEquivalent: Float) {
        if (globalZoom.isFinite() && globalZoom > 0f) handoffZoomRatio = globalZoom
        if (ultraWideEquivalent.isFinite() && ultraWideEquivalent in 0.1f..1.0f) {
            handoffUltraWideEquivalent = ultraWideEquivalent
        }
    }

    private fun advanceFrameBasedHandoff(isUltraWide: Boolean, frameTimestampNs: Long) {
        if (!awaitingTargetFrame || isUltraWide != awaitingTargetIsUltraWide || frameTimestampNs <= 0L) return
        if (frameTimestampNs <= awaitingTargetTimestampNs) return
        val observedIntervalNs = frameTimestampNs - awaitingTargetTimestampNs
        if (observedIntervalNs in 5_000_000L..100_000_000L) {
            frameHandoffEstimatedIntervalNs = if (frameHandoffHasMeasuredInterval) {
                (frameHandoffEstimatedIntervalNs * 3L + observedIntervalNs) / 4L
            } else {
                observedIntervalNs
            }
            frameHandoffHasMeasuredInterval = true
        }
        awaitingTargetTimestampNs = frameTimestampNs
        if (!awaitingFrameBasedHandoff) {
            finishFrameBasedHandoff(isUltraWide, lensTransitionGeneration)
            return
        }

        val source = if (isUltraWide) mainTextureView else ultraWideTextureView
        val target = if (isUltraWide) ultraWideTextureView else mainTextureView
        source.alpha = 1f
        source.translationZ = 0f
        target.translationZ = 2f

        if (frameHandoffWarmupCount < frameHandoffWarmupFrames) {
            frameHandoffWarmupCount++
            target.alpha = 0f
            return
        }

        if (frameHandoffBlendCount == 0) {
            val desiredFrames = when {
                lensOverlapDurationMs == 300L -> 16
                lensOverlapDurationMs < 300L ->
                    (16f * lensOverlapDurationMs.toFloat() / 300f).roundToInt()
                else -> kotlin.math.ceil(
                    lensOverlapDurationMs.toDouble() * 1_000_000.0 /
                        frameHandoffEstimatedIntervalNs.coerceAtLeast(1L).toDouble()
                ).toInt().coerceAtLeast(16)
            }
            val timeoutFrameLimit = (
                maxFrameHoldMs * 1_000_000L / frameHandoffEstimatedIntervalNs.coerceAtLeast(1L)
            ).toInt().coerceIn(5, 54)
            frameHandoffRequiredFrames = desiredFrames.coerceIn(5, timeoutFrameLimit)
        }
        frameHandoffBlendCount = (frameHandoffBlendCount + 1).coerceAtMost(frameHandoffRequiredFrames)
        // Oppo's real frame-based handoff: cosine frame pacing plus FOV-aware acceleration.
        // The target stream must supply the measured number of fresh blend frames; no stale buffer or timer can finish it.
        val frameProgress = frameHandoffBlendCount.toFloat() / frameHandoffRequiredFrames.toFloat()
        val frameEased = (0.5f * (
            1f - kotlin.math.cos(Math.PI.toDouble() * frameProgress).toFloat()
        )).coerceIn(0f, 1f)

        val zoomProgress = if (isUltraWide) {
            // Reverse handoff: Main cannot widen enough below its 1x field of view.
            ((1f - handoffZoomRatio) /
                (1f - handoffUltraWideEquivalent).coerceAtLeast(0.05f)).coerceIn(0f, 1f)
        } else {
            // Forward handoff: once Main zooms beyond the shared 1x FOV, the old UW view diverges.
            ((handoffZoomRatio - 1f) / 0.20f).coerceIn(0f, 1f)
        }
        val acceleratedZoomProgress =
            1f - (1f - zoomProgress) * (1f - zoomProgress) * (1f - zoomProgress)
        val zoomEased = (0.5f * (
            1f - kotlin.math.cos(Math.PI.toDouble() * acceleratedZoomProgress).toFloat()
        )).coerceIn(0f, 1f)

        val desiredProgress = maxOf(frameEased, zoomEased)
        val progress = minOf(desiredProgress, frameHandoffPreviousProgress + maxHandoffAlphaStep)
            .coerceIn(frameHandoffPreviousProgress, 1f)
        frameHandoffPreviousProgress = progress
        source.alpha = 1f
        target.alpha = progress

        if (frameHandoffBlendCount >= frameHandoffRequiredFrames) {
            finishFrameBasedHandoff(isUltraWide, lensTransitionGeneration)
        }
    }

    /**
     * OPPO-style frame-based crossfade across the two continuously streaming sensors.
     *
     * Stages:
     * 1. With [awaitFreshFrame], keep the outgoing view visible until a fresh target buffer
     *    arrives (900 ms safety timeout). Set [frameBasedHandoff] to false for Oppo's direct
     *    0.7x -> 1x hold route, which reveals the first fresh target frame without overlap.
     * 2. Otherwise, wait for two warm-up buffers and blend up to sixteen incoming frames with
     *    a cosine curve while the outgoing layer remains opaque underneath.
     */
    fun setActiveUltraWide(
        enabled: Boolean,
        animate: Boolean = true,
        awaitFreshFrame: Boolean = false,
        frameBasedHandoff: Boolean = true,
        skipWarmupIfPrewarmed: Boolean = true,
        overlapDurationMs: Long = 300L
    ) {
        lensOverlapDurationMs = overlapDurationMs.coerceIn(100L, 1_000L)
        frameHandoffRequiredFrames = 16
        val previous = activeUltraWide
        if (previous == enabled) {
            // Repeated Compose updates or callbacks must never cancel an in-flight handoff or
            // fresh-frame hold for the active sensor.
            if (!lensTransitionRunning && !awaitingTargetFrame) applyFinalLensLayer(enabled)
            return
        }
        // Keep both views VISIBLE during the crossfade so frames render smoothly.
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE

        val source = if (previous) ultraWideTextureView else mainTextureView
        val target = if (enabled) ultraWideTextureView else mainTextureView
        val generation = ++lensTransitionGeneration
        val preparedTargetFrameCount = if (enabled) ultraWidePrewarmedFrameCount else mainPrewarmedFrameCount
        val preparedTargetLastFrameAtMs = if (enabled) ultraWideLastFrameUpdateAtMs else mainLastFrameUpdateAtMs
        val hasFreshPreparedTargetFrames = preparedTargetFrameCount >= frameHandoffWarmupFrames &&
            preparedTargetLastFrameAtMs > 0L &&
            SystemClock.uptimeMillis() - preparedTargetLastFrameAtMs <= 120L

        cancelPendingHold()
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        activeUltraWide = enabled

        if (!animate || width <= 0 || height <= 0 ||
            !source.isAvailable || !target.isAvailable || !isFrameReady(enabled)
        ) {
            applyFinalLensLayer(enabled)
            return
        }

        if (awaitFreshFrame) {
            val prevTargetTs = if (enabled) ultraWideLastFrameTimestampNs else mainLastFrameTimestampNs
            awaitingTargetFrame = true
            awaitingTargetTimestampNs = prevTargetTs
            awaitingTargetIsUltraWide = enabled
            awaitingFrameBasedHandoff = frameBasedHandoff
            // Hold outgoing sensor crisp and opaque until two fresh target frames arrive.
            // The next sixteen incoming frames drive the blend; no wall-clock crossfade runs
            // against stale buffers while Camera2 is applying the new crop/zoom request.
            source.alpha = 1f
            source.translationZ = 2f
            source.scaleX = 1f
            source.scaleY = 1f
            target.alpha = 0f
            target.translationZ = 0f
            target.scaleX = 1f
            target.scaleY = 1f
            frameHandoffWarmupCount = if (skipWarmupIfPrewarmed && hasFreshPreparedTargetFrames) frameHandoffWarmupFrames else 0
            frameHandoffBlendCount = 0
            frameHandoffEstimatedIntervalNs = 33_333_333L
            frameHandoffHasMeasuredInterval = false
            frameHandoffPreviousProgress = 0f
            if (enabled) ultraWidePrewarmedFrameCount = 0 else mainPrewarmedFrameCount = 0
            lensTransitionRunning = true
            val timeout = Runnable {
                if (generation == lensTransitionGeneration && awaitingTargetFrame) {
                    // Same bounded fallback as Oppo: never pin the outgoing frame forever if
                    // the incoming sensor stops producing valid preview buffers.
                    finishFrameBasedHandoff(enabled, generation)
                }
            }
            holdTimeoutRunnable = timeout
            postDelayed(timeout, maxFrameHoldMs)
            return
        }

        startCrossfade(source, target, enabled, generation)
    }

    private fun startCrossfade(
        source: TextureView,
        target: TextureView,
        enabled: Boolean,
        generation: Int
    ) {
        if (generation != lensTransitionGeneration) return
        if (!source.isAvailable || !target.isAvailable || !isFrameReady(enabled)) {
            applyFinalLensLayer(enabled)
            return
        }
        // Constant-brightness composite: keep outgoing layer fully opaque at z = 0 while the
        // incoming layer fades cleanly from its current alpha -> 1.0 on top at z = 2.
        // Eliminates the 25% black bleed dip caused by fading both opaque TextureViews together.
        val startTargetAlpha = if (target.translationZ >= source.translationZ && source.alpha >= 0.99f) {
            target.alpha.coerceIn(0f, 1f)
        } else {
            0f
        }
        source.alpha = 1f
        source.translationZ = 0f
        source.scaleX = 1f
        source.scaleY = 1f
        target.alpha = startTargetAlpha
        target.translationZ = 2f
        target.scaleX = 1f
        target.scaleY = 1f
        lensTransitionRunning = true

        val animator = ValueAnimator.ofFloat(startTargetAlpha, 1f).apply {
            duration = lensOverlapDurationMs
            interpolator = lensTransitionInterpolator
            addUpdateListener { valueAnimator ->
                if (generation != lensTransitionGeneration) return@addUpdateListener
                val progress = (valueAnimator.animatedValue as Float).coerceIn(0f, 1f)
                source.alpha = 1f
                target.alpha = progress
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (generation == lensTransitionGeneration) {
                        lensTransitionAnimator = null
                        applyFinalLensLayer(enabled)
                    }
                }
            })
        }
        lensTransitionAnimator = animator
        animator.start()
    }
    private fun applyFinalLensLayer(enabled: Boolean) {
        val active = if (enabled) ultraWideTextureView else mainTextureView
        val inactive = if (enabled) mainTextureView else ultraWideTextureView
        active.animate().cancel()
        inactive.animate().cancel()
        // Keep BOTH TextureViews VISIBLE at all times. Setting View.INVISIBLE stops Android
        // TextureView from updating its HardwareLayer/SurfaceTexture consumer, which breaks
        // onSurfaceTextureUpdated() and can stall Camera2's multi-output repeating request
        // (blacking out both native preview and the underlying YUV stream).
        active.visibility = VISIBLE
        inactive.visibility = VISIBLE
        val targetReady = isFrameReady(enabled)
        val fallbackReady = !targetReady && isFrameReady(!enabled)
        if (targetReady) {
            active.alpha = 1f
            inactive.alpha = 0f
            active.translationZ = 2f
            inactive.translationZ = 0f
        } else if (fallbackReady) {
            // Never show a black frame if the target lens briefly lacks a ready frame; keep previous visible.
            inactive.alpha = 1f
            active.alpha = 0f
            inactive.translationZ = 2f
            active.translationZ = 0f
        } else {
            active.alpha = 0f
            inactive.alpha = 0f
            active.translationZ = 2f
            inactive.translationZ = 0f
        }
        active.scaleX = 1f
        active.scaleY = 1f
        inactive.scaleX = 1f
        inactive.scaleY = 1f
        lensTransitionRunning = false
    }

    fun updateDisplayRotation(displayRotation: Int) {
        displayRotationEnum = displayRotation
        mainTexture?.let { configureTexture(mainTextureView, it, mainConfig, false) }
        ultraWideTexture?.let { configureTexture(ultraWideTextureView, it, ultraWideConfig, true) }
    }

    private fun listener(isUltraWide: Boolean) = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (isUltraWide) {
                ultraWideTexture = surface
                configureTexture(ultraWideTextureView, surface, ultraWideConfig, true)
            } else {
                mainTexture = surface
                configureTexture(mainTextureView, surface, mainConfig, false)
            }
            deliverSurfacesIfReady()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTexture(
                if (isUltraWide) ultraWideTextureView else mainTextureView,
                surface,
                if (isUltraWide) ultraWideConfig else mainConfig,
                isUltraWide
            )
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            if (isUltraWide) {
                ultraWideTexture = null
                ultraWideFirstFrame = false
                ultraWideLastFrameTimestampNs = 0L
                ultraWidePrewarmedFrameCount = 0
                ultraWideLastFrameUpdateAtMs = 0L
                runCatching { ultraWideSurface?.release() }
                ultraWideSurface = null
            } else {
                mainTexture = null
                mainFirstFrame = false
                mainLastFrameTimestampNs = 0L
                mainPrewarmedFrameCount = 0
                mainLastFrameUpdateAtMs = 0L
                runCatching { mainSurface?.release() }
                mainSurface = null
            }
            if (awaitingTargetFrame && awaitingTargetIsUltraWide == isUltraWide) {
                val outgoingIsUltraWide = !awaitingTargetIsUltraWide
                cancelPendingHold()
                activeUltraWide = outgoingIsUltraWide
                applyFinalLensLayer(outgoingIsUltraWide)
            }
            onPreviewSurfaceDestroyed?.invoke(isUltraWide)
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            val frameTs = runCatching { surface.timestamp }.getOrDefault(0L)
            val prevTs = if (isUltraWide) ultraWideLastFrameTimestampNs else mainLastFrameTimestampNs
            val isNewFrame = frameTs > 0L && frameTs > prevTs
            if (isNewFrame) {
                val updateAtMs = SystemClock.uptimeMillis()
                if (isUltraWide) {
                    if (updateAtMs - ultraWideLastFrameUpdateAtMs > 120L) ultraWidePrewarmedFrameCount = 0
                    ultraWideLastFrameTimestampNs = frameTs
                    ultraWideLastFrameUpdateAtMs = updateAtMs
                    if (!awaitingTargetFrame && !activeUltraWide) {
                        ultraWidePrewarmedFrameCount = (ultraWidePrewarmedFrameCount + 1)
                            .coerceAtMost(frameHandoffWarmupFrames)
                    }
                } else {
                    if (updateAtMs - mainLastFrameUpdateAtMs > 120L) mainPrewarmedFrameCount = 0
                    mainLastFrameTimestampNs = frameTs
                    mainLastFrameUpdateAtMs = updateAtMs
                    if (!awaitingTargetFrame && activeUltraWide) {
                        mainPrewarmedFrameCount = (mainPrewarmedFrameCount + 1)
                            .coerceAtMost(frameHandoffWarmupFrames)
                    }
                }
            }
            val first = if (isUltraWide) {
                if (ultraWideFirstFrame) false else {
                    ultraWideFirstFrame = true
                    true
                }
            } else {
                if (mainFirstFrame) false else {
                    mainFirstFrame = true
                    true
                }
            }
            if (isNewFrame) advanceFrameBasedHandoff(isUltraWide, frameTs)
            val activeView = if (activeUltraWide) ultraWideTextureView else mainTextureView
            if (isUltraWide == activeUltraWide && !awaitingTargetFrame &&
                !lensTransitionRunning && (first || activeView.alpha < 0.99f)
            ) {
                setActiveUltraWide(activeUltraWide)
            }
            if (first) {
                onPreviewFrameAvailable?.invoke(isUltraWide)
            }
        }
    }

    private fun configureTexture(
        textureView: TextureView,
        texture: SurfaceTexture?,
        config: StreamConfig?,
        isUltraWide: Boolean
    ) {
        if (texture == null || config == null) return
        runCatching {
            texture.setDefaultBufferSize(config.size.width.coerceAtLeast(16), config.size.height.coerceAtLeast(16))
        }
        if (textureView.width > 0 && textureView.height > 0) {
            NativeCamera2VideoRecorder.applyPreviewTransform(
                textureView = textureView,
                streamSize = config.size,
                sensorOrientation = config.sensorOrientation,
                displayRotationEnum = displayRotationEnum,
                isFront = false
            )
        }
    }

    private fun deliverSurfacesIfReady() {
        val callback = pendingSurfaceCallback ?: return
        val main = mainTexture ?: return
        val ultra = ultraWideTexture ?: return
        if (!mainTextureView.isAvailable || !ultraWideTextureView.isAvailable) return
        try {
            val currentMain = mainSurface?.takeIf { it.isValid } ?: Surface(main).also {
                mainSurface = it
            }
            val currentUltra = ultraWideSurface?.takeIf { it.isValid } ?: Surface(ultra).also {
                ultraWideSurface = it
            }
            if (currentMain.isValid && currentUltra.isValid) {
                pendingSurfaceCallback = null
                callback(currentMain, currentUltra)
            }
        } catch (_: Throwable) {
            // The TextureView may be between detach/attach while Compose moves its AndroidView.
            // Its next onSurfaceTextureAvailable event will retry the pending callback.
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        mainTexture?.let { configureTexture(mainTextureView, it, mainConfig, false) }
        ultraWideTexture?.let { configureTexture(ultraWideTextureView, it, ultraWideConfig, true) }
    }

    fun releasePreviewSurfaces() {
        pendingSurfaceCallback = null
        mainTextureView.animate().cancel()
        ultraWideTextureView.animate().cancel()
        lensTransitionGeneration++
        cancelPendingHold()
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        mainTextureView.scaleX = 1f
        mainTextureView.scaleY = 1f
        ultraWideTextureView.scaleX = 1f
        ultraWideTextureView.scaleY = 1f
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE
        mainTextureView.alpha = 0f
        ultraWideTextureView.alpha = 0f
        runCatching { mainSurface?.release() }
        runCatching { ultraWideSurface?.release() }
        mainSurface = null
        ultraWideSurface = null
        mainFirstFrame = false
        ultraWideFirstFrame = false
        mainLastFrameTimestampNs = 0L
        ultraWideLastFrameTimestampNs = 0L
        mainPrewarmedFrameCount = 0
        ultraWidePrewarmedFrameCount = 0
        mainLastFrameUpdateAtMs = 0L
        ultraWideLastFrameUpdateAtMs = 0L
    }
}

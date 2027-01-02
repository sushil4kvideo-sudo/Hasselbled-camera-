package com.example.camera

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware-accelerated `COLOR_FormatSurface` H.264 encoder for Special Video mode,
 * matching Camera Pro's GPU surface encoding architecture.
 *
 * One Camera2 `Surface` feeds an `EGL14` + `GL_TEXTURE_EXTERNAL_OES` pipeline that renders:
 * - Primary stream (`1×` main or `0.5×` ultra-wide) into a hardware `MediaCodec.createInputSurface()`
 * - Optional secondary `3.5×` virtual telephoto center-crop stream from the EXACT same GPU texture
 *   (zero CPU copy, zero extra Camera2 surface, keeps <= 2 surfaces per sensor!)
 * - Optional GPU preview mirror surface for 3-stream logical Camera2 fallback mode (30fps live 0.5× preview)
 *
 * Guarantees valid hardware AVC (`avc1`) MP4 files with proper SPS/PPS (`csd-0`/`csd-1`), keyframes,
 * monotonic BOOTTIME-aligned PTS, and native playback in ExoPlayer & every Android gallery app.
 */
internal class SpecialVideoGlEncoder(
    private val streamId: SpecialVideoRecordingTimeline.StreamId,
    private val outputFile: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val orientationHint: Int,
    private val timeline: SpecialVideoRecordingTimeline,
    private val timestampToBoottimeUs: (rawTimestampNs: Long) -> Long,
    private val resolveOriginUs: (isPrimaryMain: Boolean) -> Long?,
    private val isPrimaryMainStream: Boolean,
    private val isSingleFallbackActive: () -> Boolean,
    private val isDrainCompleted: () -> Boolean,
    private val audioCallbackBinder: ((onFormat: (MediaFormat) -> Unit, onSample: (ByteArray, MediaCodec.BufferInfo) -> Unit) -> Unit)? = null,
    private val audioIsActive: () -> Boolean = { false },
    private val teleOutputFile: File? = null,
    private val teleWidth: Int = 0,
    private val teleHeight: Int = 0,
    private val teleBitrate: Int = 0,
    private val teleCropZoom: Float = 3.5f,
    private val mirrorPreviewSurface: Surface? = null,
    private val extraRotationDeg: Int = 0,
    private val cameraWidth: Int = width,
    private val cameraHeight: Int = height,
    private val isAcceptingRecordingFrames: (() -> Boolean)? = null,
    private val mirrorSensorOrientationDeg: Int = 90,
    private val mirrorDisplayRotationProvider: () -> Int = { 0 },
    private val onFirstFrameRendered: (() -> Unit)? = null,
) {
    private val camW = (cameraWidth / 2) * 2
    private val camH = (cameraHeight / 2) * 2
    private val encW = (width / 2) * 2
    private val encH = (height / 2) * 2
    private val tEncW = (teleWidth / 2) * 2
    private val tEncH = (teleHeight / 2) * 2
    private val hasTeleEncoder = teleOutputFile != null && tEncW >= 64 && tEncH >= 64
    private val normalizedExtraRotationDeg = SpecialVideoMath.normalizeQuarterTurn(extraRotationDeg)
    private var secondaryAnchorOffsetUs: Long? = null

    private val glThread = HandlerThread("SpecialGlEnc_${streamId.logName}").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var primaryEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var teleEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var mirrorEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var glProgram = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uTexMatrixLoc = -1
    private var uCropScaleLoc = -1
    private var uRotTrigLoc = -1
    private var oesTextureId = 0

    private var surfaceTexture: SurfaceTexture? = null
    @Volatile var cameraInputSurface: Surface? = null
        private set

    private val texMatrix = FloatArray(16)
    private val acceptingFrames = AtomicBoolean(false)
    private val recordingStarted = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val cutoffReached = AtomicBoolean(false)
    private val firstFrameNotified = AtomicBoolean(false)

    private var primarySink: HardwareAvcSink? = null
    private var teleSink: HardwareAvcSink? = null

    @Volatile var primaryEncodedFrames: Int = 0
        private set
    @Volatile var teleEncodedFrames: Int = 0
        private set
    @Volatile var primaryLastPtsUs: Long? = null
        private set
    @Volatile var teleLastPtsUs: Long? = null
        private set

    private val quadVertices: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
            position(0)
        }
    private val quadTexCoords: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            position(0)
        }

    /** Prepares EGL, SurfaceTexture, and hardware MediaCodec input surface(s) synchronously. */
    fun start(): Surface {
        val ready = CountDownLatch(1)
        var initError: Throwable? = null
        var createdSurface: Surface? = null

        glHandler.post {
            try {
                initEgl()
                initShaders()
                oesTextureId = createOesTexture()

                val st = SurfaceTexture(oesTextureId)
                // Always keep Camera2's SurfaceTexture at the raw sensor/stream landscape dimensions.
                st.setDefaultBufferSize(camW, camH)
                st.setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
                surfaceTexture = st
                createdSurface = Surface(st)
                cameraInputSurface = createdSurface

                val pSink = HardwareAvcSink(
                    tagName = streamId.logName,
                    file = outputFile,
                    width = encW,
                    height = encH,
                    fps = fps,
                    bitrate = bitrate,
                    orientationHint = orientationHint,
                    audioIsActive = audioIsActive,
                ).also { it.start() }
                primarySink = pSink
                primaryEglSurface = createWindowSurface(pSink.inputSurface)

                if (hasTeleEncoder && teleOutputFile != null) {
                    val tSink = HardwareAvcSink(
                        tagName = SpecialVideoRecordingTimeline.StreamId.TELEPHOTO.logName,
                        file = teleOutputFile,
                        width = tEncW,
                        height = tEncH,
                        fps = fps,
                        bitrate = teleBitrate,
                        orientationHint = orientationHint,
                        audioIsActive = { false },
                    ).also { it.start() }
                    teleSink = tSink
                    teleEglSurface = createWindowSurface(tSink.inputSurface)
                }

                val mirror = mirrorPreviewSurface
                if (mirror != null && mirror.isValid) {
                    runCatching {
                        mirrorEglSurface = createWindowSurface(mirror)
                    }.onFailure {
                        mirrorEglSurface = EGL14.EGL_NO_SURFACE
                    }
                }

                audioCallbackBinder?.invoke(
                    { aFmt ->
                        glHandler.post { pSink.setAudioFormat(aFmt) }
                    },
                    { data, info ->
                        pSink.writeAudioSample(data, info)
                    },
                )

                Matrix.setIdentityM(texMatrix, 0)
                acceptingFrames.set(true)
            } catch (t: Throwable) {
                initError = t
            } finally {
                ready.countDown()
            }
        }

        ready.await(4_000L, TimeUnit.MILLISECONDS)
        initError?.let {
            stopAndRelease()
            throw it
        }
        return createdSurface ?: throw IllegalStateException("Failed to create GL encoder input surface (${streamId.logName})")
    }

    /** Marks that Camera2 repeating capture is live so incoming frames enter the encoder timeline. */
    fun setRecordingActive(active: Boolean) {
        recordingStarted.set(active)
    }

    /**
     * Attaches a GPU preview mirror surface (used ONLY in 3-stream logical fallback where Camera2
     * does not receive widePreviewSurface directly). Safe to call once after 4-stream configure fails.
     */
    fun attachMirrorPreviewSurface(surface: Surface?) {
        if (stopped.get() || surface == null || !surface.isValid) return
        glHandler.post {
            if (stopped.get() || eglDisplay === EGL14.EGL_NO_DISPLAY) return@post
            if (mirrorEglSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, mirrorEglSurface) }
                mirrorEglSurface = EGL14.EGL_NO_SURFACE
            }
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                mirrorEglSurface = createWindowSurface(surface)
            }.onFailure { err ->
                Log.w(TAG, "Unable to attach mirror preview surface: ${err.message}")
                mirrorEglSurface = EGL14.EGL_NO_SURFACE
            }
        }
    }

    /** Cleanly detaches any GPU preview mirror surface when the TextureView is destroyed. */
    fun detachMirrorPreviewSurface() {
        glHandler.post {
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY && mirrorEglSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                    EGL14.eglDestroySurface(eglDisplay, mirrorEglSurface)
                }
                mirrorEglSurface = EGL14.EGL_NO_SURFACE
            }
        }
    }

    private fun onFrameAvailable() {
        if (!acceptingFrames.get() || stopped.get()) return
        val st = surfaceTexture ?: return

        try {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (t: Throwable) {
            Log.w(TAG, "updateTexImage failed (${streamId.logName}): ${t.message}")
            return
        }

        if (firstFrameNotified.compareAndSet(false, true)) {
            onFirstFrameRendered?.invoke()
        }

        val texHasQuarterTurn = SpecialVideoMath.detectQuarterTurnFromTexMatrix(texMatrix)

        // Optional live GPU preview mirror (2-surface logical / dual-device mode: 100% WYSIWYG with MP4!)
        if (mirrorEglSurface !== EGL14.EGL_NO_SURFACE) {
            val swapped = runCatching {
                EGL14.eglMakeCurrent(eglDisplay, mirrorEglSurface, mirrorEglSurface, eglContext)
                val surfW = IntArray(1)
                val surfH = IntArray(1)
                EGL14.eglQuerySurface(eglDisplay, mirrorEglSurface, EGL14.EGL_WIDTH, surfW, 0)
                EGL14.eglQuerySurface(eglDisplay, mirrorEglSurface, EGL14.EGL_HEIGHT, surfH, 0)
                val vpW = surfW[0].takeIf { it > 0 } ?: encW
                val vpH = surfH[0].takeIf { it > 0 } ?: encH
                val mirrorTx = SpecialVideoMath.computeMirrorPreviewTransform(
                    srcWidth = camW,
                    srcHeight = camH,
                    viewWidth = vpW,
                    viewHeight = vpH,
                    sensorOrientationDeg = mirrorSensorOrientationDeg,
                    displayRotationDeg = mirrorDisplayRotationProvider(),
                    texMatrixHasQuarterTurn = texHasQuarterTurn,
                )
                GLES20.glViewport(0, 0, vpW, vpH)
                drawQuad(
                    cropScaleX = mirrorTx.cropScaleX,
                    cropScaleY = mirrorTx.cropScaleY,
                    rotationDeg = mirrorTx.rotationDeg,
                )
                EGL14.eglSwapBuffers(eglDisplay, mirrorEglSurface)
            }.getOrDefault(false)
            if (!swapped) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, mirrorEglSurface) }
                mirrorEglSurface = EGL14.EGL_NO_SURFACE
            }
        }

        val acceptingNow = isAcceptingRecordingFrames?.invoke()
            ?: (recordingStarted.get() && !isDrainCompleted())
        if (!acceptingNow) return
        if (cutoffReached.get()) return

        val rawTsNs = st.timestamp
        val ptsUs = timestampToBoottimeUs(rawTsNs)
        val stopUs = timeline.currentStopTimeUs()
        if (stopUs != null && ptsUs > stopUs) {
            cutoffReached.set(true)
            return
        }

        timeline.reportFirstAcceptedFrame(streamId, ptsUs)
        if (hasTeleEncoder) {
            timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.TELEPHOTO, ptsUs)
        }
        if (isPrimaryMainStream && isSingleFallbackActive()) {
            timeline.reportFirstAcceptedFrame(SpecialVideoRecordingTimeline.StreamId.ULTRA_WIDE, ptsUs)
        }

        val originUs = resolveOriginUs(isPrimaryMainStream) ?: return
        val relPtsUsRaw = if (ptsUs < originUs) {
            if (!isPrimaryMainStream && (originUs - ptsUs) > 300_000L) {
                // Secondary sensor clock lagged/diverged from forced origin: anchor cleanly instead of
                // dropping 100% of ultra-wide frames.
                val anchor = secondaryAnchorOffsetUs ?: (originUs - ptsUs).also {
                    secondaryAnchorOffsetUs = it
                    Log.w(TAG, "Re-anchored ${streamId.logName} PTS delta=+${it}us after clock mismatch")
                }
                (ptsUs + anchor - originUs).coerceAtLeast(0L)
            } else {
                return
            }
        } else {
            val anchor = secondaryAnchorOffsetUs ?: 0L
            (ptsUs + anchor - originUs).coerceAtLeast(0L)
        }
        val stepUs = 1_000_000L / fps.coerceAtLeast(1)

        val primaryTx = SpecialVideoMath.computeShaderCropScale(
            srcWidth = camW,
            srcHeight = camH,
            dstWidth = encW,
            dstHeight = encH,
            rotationDeg = normalizedExtraRotationDeg,
            texMatrixHasQuarterTurn = texHasQuarterTurn,
            cropZoom = 1.0f,
        )

        // Primary track (1× or 0.5×)
        primarySink?.let { pSink ->
            if (primaryEglSurface !== EGL14.EGL_NO_SURFACE) {
                val monotonicPts = pSink.nextMonotonicPtsUs(relPtsUsRaw, stepUs)
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, primaryEglSurface, primaryEglSurface, eglContext)
                    GLES20.glViewport(0, 0, encW, encH)
                    drawQuad(
                        cropScaleX = primaryTx.cropScaleX,
                        cropScaleY = primaryTx.cropScaleY,
                        rotationDeg = primaryTx.rotationDeg,
                    )
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, primaryEglSurface, monotonicPts * 1_000L)
                    EGL14.eglSwapBuffers(eglDisplay, primaryEglSurface)
                    primaryEncodedFrames++
                    primaryLastPtsUs = monotonicPts
                }.onFailure { err ->
                    Log.w(TAG, "Primary GL render failed (${streamId.logName}): ${err.message}")
                }
                pSink.drain(endOfStream = false)
            }
        }

        // Optional 3.5× virtual telephoto track cropped cleanly on GPU from the exact same texture
        teleSink?.let { tSink ->
            if (teleEglSurface !== EGL14.EGL_NO_SURFACE) {
                val monotonicPts = tSink.nextMonotonicPtsUs(relPtsUsRaw, stepUs)
                val teleTx = SpecialVideoMath.computeShaderCropScale(
                    srcWidth = camW,
                    srcHeight = camH,
                    dstWidth = tEncW,
                    dstHeight = tEncH,
                    rotationDeg = normalizedExtraRotationDeg,
                    texMatrixHasQuarterTurn = texHasQuarterTurn,
                    cropZoom = teleCropZoom,
                )
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, teleEglSurface, teleEglSurface, eglContext)
                    GLES20.glViewport(0, 0, tEncW, tEncH)
                    drawQuad(
                        cropScaleX = teleTx.cropScaleX,
                        cropScaleY = teleTx.cropScaleY,
                        rotationDeg = teleTx.rotationDeg,
                    )
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, teleEglSurface, monotonicPts * 1_000L)
                    EGL14.eglSwapBuffers(eglDisplay, teleEglSurface)
                    teleEncodedFrames++
                    teleLastPtsUs = monotonicPts
                }.onFailure { err ->
                    Log.w(TAG, "Tele GL render failed: ${err.message}")
                }
                tSink.drain(endOfStream = false)
            }
        }
    }

    data class StopResult(
        val primaryOk: Boolean,
        val teleOk: Boolean,
        val primaryFrames: Int,
        val teleFrames: Int,
        val primaryLastPtsUs: Long?,
        val teleLastPtsUs: Long?,
    )

    fun stopAndRelease(): StopResult {
        if (!stopped.compareAndSet(false, true)) {
            return StopResult(false, false, primaryEncodedFrames, teleEncodedFrames, primaryLastPtsUs, teleLastPtsUs)
        }
        acceptingFrames.set(false)
        recordingStarted.set(false)

        var primaryOk = false
        var teleOk = false
        val done = CountDownLatch(1)

        glHandler.post {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)

                primaryOk = primarySink?.finishAndRelease() == true
                teleOk = if (teleSink != null) teleSink?.finishAndRelease() == true else false

                timeline.reportVideoEnd(streamId, primaryLastPtsUs)
                if (hasTeleEncoder) {
                    timeline.reportVideoEnd(SpecialVideoRecordingTimeline.StreamId.TELEPHOTO, teleLastPtsUs)
                }
            } finally {
                releaseEglResources()
                primarySink = null
                teleSink = null
                runCatching { cameraInputSurface?.release() }
                cameraInputSurface = null
                runCatching { surfaceTexture?.release() }
                surfaceTexture = null
                done.countDown()
            }
        }

        runCatching { done.await(4_500L, TimeUnit.MILLISECONDS) }
        glThread.quitSafely()
        return StopResult(
            primaryOk = primaryOk,
            teleOk = teleOk,
            primaryFrames = primaryEncodedFrames,
            teleFrames = teleEncodedFrames,
            primaryLastPtsUs = primaryLastPtsUs,
            teleLastPtsUs = teleLastPtsUs,
        )
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay === EGL14.EGL_NO_DISPLAY) throw RuntimeException("No EGL display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }
        val attribsWithRecordable = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val attribsFallback = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribsWithRecordable, 0, configs, 0, 1, numConfigs, 0) ||
            numConfigs[0] <= 0
        ) {
            if (!EGL14.eglChooseConfig(eglDisplay, attribsFallback, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0
            ) {
                throw RuntimeException("eglChooseConfig failed")
            }
        }
        eglConfig = configs[0]

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext === EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")

        val pbufAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufAttribs, 0)
        if (pbufferSurface === EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreatePbufferSurface failed")
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent (pbuffer) failed")
        }
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        val attrs = intArrayOf(EGL14.EGL_NONE)
        val eglSurf = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0)
        if (eglSurf === EGL14.EGL_NO_SURFACE) {
            throw RuntimeException("eglCreateWindowSurface failed (${EGL14.eglGetError()})")
        }
        return eglSurf
    }

    private fun initShaders() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] == 0) {
            val err = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw RuntimeException("GL program link failed: $err")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        glProgram = prog
        aPositionLoc = GLES20.glGetAttribLocation(prog, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(prog, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(prog, "uTexMatrix")
        uCropScaleLoc = GLES20.glGetUniformLocation(prog, "uCropScale")
        uRotTrigLoc = GLES20.glGetUniformLocation(prog, "uRotTrig")
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val err = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("GL shader compile failed: $err")
        }
        return shader
    }

    private fun createOesTexture(): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return tex[0]
    }

    private fun drawQuad(cropScaleX: Float, cropScaleY: Float, rotationDeg: Int) {
        val (cosR, sinR) = when (SpecialVideoMath.normalizeQuarterTurn(rotationDeg)) {
            90 -> 0f to 1f
            180 -> -1f to 0f
            270 -> 0f to -1f
            else -> 1f to 0f
        }
        GLES20.glUseProgram(glProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES20.glUniform2f(uCropScaleLoc, cropScaleX, cropScaleY)
        GLES20.glUniform2f(uRotTrigLoc, cosR, sinR)

        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)

        quadTexCoords.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexCoords)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    private fun releaseEglResources() {
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (primaryEglSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, primaryEglSurface) }
                primaryEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (teleEglSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, teleEglSurface) }
                teleEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (mirrorEglSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, mirrorEglSurface) }
                mirrorEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (pbufferSurface !== EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, pbufferSurface) }
                pbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (oesTextureId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0) }
                oesTextureId = 0
            }
            if (glProgram != 0) {
                runCatching { GLES20.glDeleteProgram(glProgram) }
                glProgram = 0
            }
            if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    /** Hardware AVC (`COLOR_FormatSurface`) encoder + MediaMuxer sink. */
    private class HardwareAvcSink(
        private val tagName: String,
        private val file: File,
        private val width: Int,
        private val height: Int,
        private val fps: Int,
        private val bitrate: Int,
        private val orientationHint: Int,
        private val audioIsActive: () -> Boolean,
    ) {
        private var codec: MediaCodec? = null
        private var muxer: MediaMuxer? = null
        lateinit var inputSurface: Surface
            private set

        private val lock = Any()
        private var videoFormat: MediaFormat? = null
        private var audioFormat: MediaFormat? = null
        private var videoTrackIndex = -1
        private var audioTrackIndex = -1
        private var muxerStarted = false
        private val pendingVideoSamples = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
        private val pendingAudioSamples = ArrayDeque<Pair<ByteArray, MediaCodec.BufferInfo>>()
        private var lastSubmittedPtsUs = -1L
        private var lastVideoMuxPtsUs = -1L
        private var lastAudioMuxPtsUs = -1L
        var muxedVideoSamples = 0
            private set

        fun start() {
            val c = configureAvcEncoderWithFallback()
            inputSurface = c.createInputSurface()
            c.start()

            file.parentFile?.mkdirs()
            if (file.exists()) file.delete()
            val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationHint)

            synchronized(lock) {
                codec = c
                muxer = m
            }
        }

        fun nextMonotonicPtsUs(candidateUs: Long, stepUs: Long): Long {
            val next = if (candidateUs <= lastSubmittedPtsUs) lastSubmittedPtsUs + stepUs else candidateUs
            lastSubmittedPtsUs = next
            return next
        }

        fun setAudioFormat(fmt: MediaFormat) {
            synchronized(lock) {
                audioFormat = fmt
                maybeStartMuxerLocked()
            }
        }

        fun writeAudioSample(bytes: ByteArray, info: MediaCodec.BufferInfo) {
            synchronized(lock) {
                if (info.size <= 0) return
                if (!muxerStarted) {
                    if (pendingAudioSamples.size < 256) {
                        val copyInfo = MediaCodec.BufferInfo().apply {
                            set(0, bytes.size, info.presentationTimeUs, info.flags)
                        }
                        pendingAudioSamples += bytes.copyOf() to copyInfo
                    }
                    return
                }
                if (audioTrackIndex < 0) return
                val m = muxer ?: return
                if (info.presentationTimeUs <= lastAudioMuxPtsUs) return
                lastAudioMuxPtsUs = info.presentationTimeUs
                val copyInfo = MediaCodec.BufferInfo().apply {
                    set(0, bytes.size, info.presentationTimeUs, info.flags)
                }
                runCatching { m.writeSampleData(audioTrackIndex, ByteBuffer.wrap(bytes), copyInfo) }
            }
        }

        private fun maybeStartMuxerLocked(allowWithoutAudio: Boolean = false) {
            if (muxerStarted) return
            val m = muxer ?: return
            val vFmt = videoFormat ?: return
            if (!allowWithoutAudio && audioIsActive() && audioFormat == null) return

            videoTrackIndex = m.addTrack(vFmt)
            if (!allowWithoutAudio) {
                audioFormat?.let { audioTrackIndex = m.addTrack(it) }
            }
            m.start()
            muxerStarted = true

            val vInfo = MediaCodec.BufferInfo()
            while (pendingVideoSamples.isNotEmpty()) {
                val (bytes, origInfo) = pendingVideoSamples.removeFirst()
                if (origInfo.presentationTimeUs <= lastVideoMuxPtsUs) continue
                vInfo.set(0, bytes.size, origInfo.presentationTimeUs, origInfo.flags)
                val ok = runCatching {
                    m.writeSampleData(videoTrackIndex, ByteBuffer.wrap(bytes), vInfo)
                }.isSuccess
                if (ok) {
                    lastVideoMuxPtsUs = origInfo.presentationTimeUs
                    muxedVideoSamples++
                }
            }

            if (audioTrackIndex >= 0) {
                val aInfo = MediaCodec.BufferInfo()
                while (pendingAudioSamples.isNotEmpty()) {
                    val (bytes, origInfo) = pendingAudioSamples.removeFirst()
                    if (origInfo.presentationTimeUs <= lastAudioMuxPtsUs) continue
                    aInfo.set(0, bytes.size, origInfo.presentationTimeUs, origInfo.flags)
                    val ok = runCatching {
                        m.writeSampleData(audioTrackIndex, ByteBuffer.wrap(bytes), aInfo)
                    }.isSuccess
                    if (ok) {
                        lastAudioMuxPtsUs = origInfo.presentationTimeUs
                    }
                }
            } else {
                pendingAudioSamples.clear()
            }
        }

        fun drain(endOfStream: Boolean) {
            synchronized(lock) {
                val c = codec ?: return
                val info = MediaCodec.BufferInfo()
                var tries = 0
                val maxTries = if (endOfStream) 180 else 32
                while (tries++ < maxTries) {
                    val idx = runCatching {
                        c.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)
                    }.getOrDefault(-1)
                    when {
                        idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            if (tries > 60 && muxedVideoSamples >= 2) break
                        }
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            videoFormat = c.outputFormat
                            maybeStartMuxerLocked()
                        }
                        idx >= 0 -> {
                            val outBuf = c.getOutputBuffer(idx)
                            if (outBuf != null && info.size > 0 &&
                                (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                            ) {
                                if (muxerStarted && videoTrackIndex >= 0) {
                                    if (info.presentationTimeUs > lastVideoMuxPtsUs) {
                                        outBuf.position(info.offset)
                                        outBuf.limit(info.offset + info.size)
                                        val ok = runCatching {
                                            muxer?.writeSampleData(videoTrackIndex, outBuf, info)
                                        }.isSuccess
                                        if (ok) {
                                            lastVideoMuxPtsUs = info.presentationTimeUs
                                            muxedVideoSamples++
                                        }
                                    }
                                } else {
                                    val copy = ByteArray(info.size)
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    outBuf.get(copy)
                                    val copyInfo = MediaCodec.BufferInfo().apply {
                                        set(0, copy.size, info.presentationTimeUs, info.flags)
                                    }
                                    pendingVideoSamples += copy to copyInfo
                                    if (pendingVideoSamples.size >= 75 && videoFormat != null) {
                                        // Audio format took too long — start video-only now so we keep the opening IDR keyframe.
                                        maybeStartMuxerLocked(allowWithoutAudio = true)
                                    }
                                }
                            }
                            runCatching { c.releaseOutputBuffer(idx, false) }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                        }
                        else -> break
                    }
                }
            }
        }

        fun finishAndRelease(): Boolean {
            val c: MediaCodec?
            val m: MediaMuxer?
            synchronized(lock) {
                c = codec
                m = muxer
            }
            var ok = false
            try {
                if (c != null) {
                    runCatching { c.signalEndOfInputStream() }
                    drain(endOfStream = true)
                }
                synchronized(lock) {
                    // Fallback: if audio format never arrived, still publish a playable video-only MP4.
                    if (!muxerStarted && m != null && videoFormat != null) {
                        videoTrackIndex = m.addTrack(videoFormat!!)
                        m.start()
                        muxerStarted = true
                        val vInfo = MediaCodec.BufferInfo()
                        while (pendingVideoSamples.isNotEmpty()) {
                            val (bytes, origInfo) = pendingVideoSamples.removeFirst()
                            if (origInfo.presentationTimeUs <= lastVideoMuxPtsUs) continue
                            vInfo.set(0, bytes.size, origInfo.presentationTimeUs, origInfo.flags)
                            val wrote = runCatching {
                                m.writeSampleData(videoTrackIndex, ByteBuffer.wrap(bytes), vInfo)
                            }.isSuccess
                            if (wrote) {
                                lastVideoMuxPtsUs = origInfo.presentationTimeUs
                                muxedVideoSamples++
                            }
                        }
                    }
                    if (muxerStarted) {
                        m?.stop()
                    }
                    ok = muxedVideoSamples >= 2
                }
            } catch (e: Exception) {
                Log.e(TAG, "HardwareAvcSink finalize failed ($tagName): ${e.message}", e)
                ok = false
            } finally {
                synchronized(lock) {
                    codec = null
                    muxer = null
                    muxerStarted = false
                    pendingVideoSamples.clear()
                    pendingAudioSamples.clear()
                }
                runCatching { c?.stop() }
                runCatching { c?.release() }
                runCatching { m?.release() }
                runCatching { inputSurface.release() }
            }
            Log.i(TAG, "HardwareAvcSink finalized ($tagName): muxedSamples=$muxedVideoSamples, ok=$ok, bytes=${file.length()}")
            return ok
        }

        private fun configureAvcEncoderWithFallback(): MediaCodec {
            fun baseFormat(includeColorTags: Boolean, includeOperatingRate: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    if (includeColorTags) {
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        }
                    }
                    if (includeOperatingRate) {
                        setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                    }
                }

            val attempts = listOf(
                baseFormat(includeColorTags = true, includeOperatingRate = true),
                baseFormat(includeColorTags = true, includeOperatingRate = false),
                baseFormat(includeColorTags = false, includeOperatingRate = false),
            )
            var lastError: Throwable? = null
            for (fmt in attempts) {
                val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                try {
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    return codec
                } catch (t: Throwable) {
                    lastError = t
                    runCatching { codec.release() }
                }
            }
            throw (lastError ?: IllegalStateException("Unable to configure AVC encoder ($tagName)"))
        }
    }

    companion object {
        private const val TAG = "SpecialVideoGlEnc"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /** Returns true if a device hardware/platform H.264 encoder supports `width × height`. */
        fun supportsAvcSize(width: Int, height: Int): Boolean {
            val w = (width / 2) * 2
            val h = (height / 2) * 2
            if (w < 64 || h < 64) return false
            return runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos.any { info ->
                    if (!info.isEncoder) return@any false
                    if (info.supportedTypes.none { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) {
                        return@any false
                    }
                    val caps = runCatching {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                    }.getOrNull() ?: return@any false
                    caps.isSizeSupported(w, h)
                }
            }.getOrDefault(false)
        }

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform vec2 uCropScale;
            uniform vec2 uRotTrig;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vec2 d = (aTexCoord - 0.5) * uCropScale;
                vec2 r = vec2(d.x * uRotTrig.x - d.y * uRotTrig.y, d.x * uRotTrig.y + d.y * uRotTrig.x) + 0.5;
                vTexCoord = (uTexMatrix * vec4(r, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}

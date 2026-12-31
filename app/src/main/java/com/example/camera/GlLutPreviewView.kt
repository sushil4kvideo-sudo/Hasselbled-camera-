package com.example.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.camera.core.Preview
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardware-accelerated OpenGL ES 2.0 live viewfinder renderer for Pro Video mode.
 *
 * Provides:
 * - Real-time verified O-Log / Pro Log transfer curve encoding directly in the preview
 *   so operators accurately judge flat logarithmic latitude when Monitoring LUT is OFF.
 * - Real-time GPU 3D LUT preview with TRUE trilinear interpolation across a packed 2D atlas
 *   (universal GLES 2.0/3.0 compatibility — zero extension requirements).
 * - Proper aspect-fill geometry matching PreviewView.ScaleType.FILL_CENTER.
 * - Zero double LUT application: driven explicitly by [applyLutToPreview] computed via
 *   [BuiltInLuts.resolveLutRouting].
 *
 * Note: Because this class extends [TextureView], LiveBackdropState can also sample its
 * rendered output for frosted glass overlays seamlessly!
 */
class GlLutPreviewView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {

    private val tag = "[GL_LUT_PREVIEW]"
    private val glExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ProCamGlPreview") }

    private var renderThread: HandlerThread? = null
    private var renderHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var oesTexId = 0
    private var lutTexId = 0
    private var lutTexSize = 0
    private var uploadedLutKey: String? = null
    private var maskTexId = 0
    private var uploadedMaskSeq = -1L
    private var maskByteBuffer: ByteBuffer? = null
    private var hasUploadedMask = false

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private var outputSurface: Surface? = null
    private val stMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private var quadBuffer: FloatBuffer? = null
    private var texBuffer: FloatBuffer? = null

    // Cached GL locations
    private var uTexMatrixLoc = -1
    private var uMvpMatrixLoc = -1
    private var uCameraTexLoc = -1
    private var uLutTexLoc = -1
    private var uLogModeLoc = -1
    private var uLutEnabledLoc = -1
    private var uLutIntensityLoc = -1
    private var uLutSizeLoc = -1
    private var uUseBt2020Loc = -1
    private var uTexelSizeLoc = -1
    // Master style uniforms
    private var uStyleEnabledLoc = -1
    private var uStyleMonoLoc = -1
    private var uStyleToneLoc = -1       // x=contrast, y=shadowLift, z=highlightRollOff, w=vignette
    private var uStyleColorLoc = -1      // x=saturation, y=vibrance, z=warmth, w=tint
    private var uStyleMonoWLoc = -1      // xyz=monoR,G,B
    private var uStyleShadowTintLoc = -1 // xyz=shadowTintRGB
    private var uStyleHiTintLoc = -1     // xyz=hiTintRGB
    // Face Beauty & Portrait Video uniforms
    private var uBeautyLevelLoc = -1
    private var uFace0Loc = -1           // xy=center, zw=halfSize
    private var uFace1Loc = -1           // xy=center, zw=halfSize
    private var uFaceCountLoc = -1
    private var uBokehLevelLoc = -1
    private var uBokehStyleLoc = -1
    private var uMaskTexLoc = -1
    private var uMaskValidLoc = -1
    private var uMaskConfidenceLoc = -1
    private var aPosLoc = -1
    private var aTexLoc = -1

    private var viewW = 0
    private var viewH = 0
    private var bufferW = 1920
    private var bufferH = 1080
    private var frameAvailable = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)

    // Latest rendering parameters updated lock-free from UI thread
    private data class RenderParams(
        val logProfile: LogProfile = LogProfile.OFF,
        val applyLut: Boolean = false,
        val lutKey: String? = null,
        val lutData: Lut3DData? = null,
        val lutIntensity: Float = 1.0f,
        val useBt2020: Boolean = false,
        val masterStyle: MasterStylePreset? = null,
        val faceBeautyLevel: Float = 0.0f,
        val bokehLevel: Float = 0.0f,
        val bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL,
        val trackedFaces: List<NormalizedFaceRect> = emptyList()
    )

    private val paramsRef = AtomicReference(RenderParams())
    private val pendingMaskRef = AtomicReference<PortraitMaskFrame?>(null)
    @Volatile private var currentMaskConfidence = 0f
    private val hasCameraFrame = AtomicBoolean(false)
    private var onCameraSurfaceReady: ((SurfaceTexture, Int, Int) -> Unit)? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
        Matrix.setIdentityM(stMatrix, 0)
        Matrix.setIdentityM(mvpMatrix, 0)
    }

    /**
     * Updates live shader color/LUT parameters immediately (takes effect on next camera frame).
     */
    fun updateColorState(
        logProfile: LogProfile,
        applyLutToPreview: Boolean,
        lutKey: String?,
        lutData: Lut3DData?,
        lutIntensity: Float,
        useBt2020: Boolean
    ) {
        val prev = paramsRef.get()
        val next = prev.copy(
            logProfile = logProfile,
            applyLut = applyLutToPreview && lutData != null,
            lutKey = lutKey,
            lutData = lutData,
            lutIntensity = lutIntensity.coerceIn(0f, 1f),
            useBt2020 = useBt2020,
            masterStyle = null
        )
        paramsRef.set(next)
        renderHandler?.post { drawFrameIfReady() }
    }

    /**
     * Updates live MASTER rendering style preview (matches [MasterImageProcessor] output).
     */
    fun updateMasterStyle(style: MasterStylePreset?) {
        val prev = paramsRef.get()
        paramsRef.set(
            prev.copy(
                logProfile = LogProfile.OFF,
                applyLut = false,
                masterStyle = if (style != null && !style.isIdentityNeutral) style else null,
                faceBeautyLevel = 0f,
                bokehLevel = 0f
            )
        )
        renderHandler?.post { drawFrameIfReady() }
    }

    /**
     * Updates live Face Beauty smoothing & optional Portrait Video bokeh on the preview shader.
     */
    fun updatePortraitEffects(
        beautyLevel: Float,
        bokehLevel: Float,
        trackedFaces: List<NormalizedFaceRect>,
        bokehStyle: PortraitBokehStyle = PortraitBokehStyle.NATURAL
    ) {
        val prev = paramsRef.get()
        paramsRef.set(
            prev.copy(
                logProfile = LogProfile.OFF,
                applyLut = false,
                masterStyle = null,
                faceBeautyLevel = beautyLevel.coerceIn(0f, 1f),
                bokehLevel = bokehLevel.coerceIn(0f, 1f),
                bokehStyle = bokehStyle,
                trackedFaces = trackedFaces
            )
        )
        renderHandler?.post { drawFrameIfReady() }
    }

    /**
     * Publishes the latest stabilized AI segmentation mask frame from [PortraitAiEngine]
     * for zero-stall GPU upload on the next render tick.
     */
    fun updatePortraitMask(frame: PortraitMaskFrame) {
        pendingMaskRef.set(frame)
        renderHandler?.post { drawFrameIfReady() }
    }

    /**
     * Clears the uploaded portrait mask (call on camera switch or exiting Portrait Mode).
     */
    fun clearPortraitMask() {
        pendingMaskRef.set(null)
        currentMaskConfidence = 0f
        renderHandler?.post {
            hasUploadedMask = false
            uploadedMaskSeq = -1L
        }
    }

    /**
     * Creates a CameraX [Preview.SurfaceProvider] that routes frames directly through this GPU shader.
     */
    fun createSurfaceProvider(): Preview.SurfaceProvider = Preview.SurfaceProvider { request ->
        val res = request.resolution
        bufferW = res.width
        bufferH = res.height
        val attach = { st: SurfaceTexture ->
            st.setDefaultBufferSize(res.width, res.height)
            val surf = Surface(st)
            cameraSurface = surf
            request.provideSurface(surf, glExecutor) { result ->
                Log.i(tag, "CameraX preview surface released (code=${result.resultCode})")
                runCatching { surf.release() }
                if (cameraSurface === surf) cameraSurface = null
            }
        }
        val existing = cameraSurfaceTexture
        if (existing != null) {
            attach(existing)
        } else {
            onCameraSurfaceReady = { st, _, _ -> attach(st) }
            // Also request render thread startup if TextureView is already available
            if (isAvailable && surfaceTexture != null && renderThread == null) {
                startRenderer(surfaceTexture!!, width, height)
            }
        }
    }

    /**
     * Provides a camera input [Surface] backed by this view's OpenGL ES [SurfaceTexture]
     * for native Camera2 physical sessions (when CameraX is unbound).
     */
    fun provideNativeCameraSurface(width: Int, height: Int, onReady: (Surface) -> Unit) {
        bufferW = width.coerceAtLeast(16)
        bufferH = height.coerceAtLeast(16)
        val attach = { st: SurfaceTexture ->
            st.setDefaultBufferSize(bufferW, bufferH)
            val surf = Surface(st)
            cameraSurface = surf
            onReady(surf)
        }
        val existing = cameraSurfaceTexture
        if (existing != null) {
            attach(existing)
        } else {
            onCameraSurfaceReady = { st, _, _ -> attach(st) }
            if (isAvailable && surfaceTexture != null && renderThread == null) {
                startRenderer(surfaceTexture!!, this.width, this.height)
            }
        }
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        viewW = width
        viewH = height
        startRenderer(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        viewW = width
        viewH = height
        renderHandler?.post {
            updateAspectFillMatrix()
            drawFrameIfReady()
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        stopRenderer()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // Rendered frames push straight into this TextureView via eglSwapBuffers
    }

    private fun startRenderer(outputSurfaceTexture: SurfaceTexture, width: Int, height: Int) {
        if (isReleased.get()) return
        stopRenderer()
        viewW = width
        viewH = height

        val thread = HandlerThread("ProCamGlLutPreview").apply { start() }
        renderThread = thread
        val handler = Handler(thread.looper)
        renderHandler = handler

        handler.post {
            try {
                val outSurf = Surface(outputSurfaceTexture)
                outputSurface = outSurf
                initEgl(outSurf)
                initGlResources()
                hasCameraFrame.set(false)
                val camSt = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(bufferW, bufferH)
                    setOnFrameAvailableListener({
                        frameAvailable.set(true)
                        renderHandler?.post { drawFrameIfReady() }
                    }, handler)
                }
                cameraSurfaceTexture = camSt
                updateAspectFillMatrix()
                onCameraSurfaceReady?.let { cb ->
                    onCameraSurfaceReady = null
                    cb(camSt, bufferW, bufferH)
                }
                Log.i(tag, "Started real-time GPU LOG/LUT preview (${width}x${height})")
            } catch (t: Throwable) {
                Log.e(tag, "Failed initializing GL LUT preview", t)
                releaseGlInternal()
            }
        }
    }

    private fun stopRenderer() {
        val handler = renderHandler
        val thread = renderThread
        val oldCameraSurface = cameraSurface
        val oldCameraSt = cameraSurfaceTexture
        val oldOutSurface = outputSurface
        val oldDisplay = eglDisplay
        val oldContext = eglContext
        val oldSurface = eglSurface
        val oldOesTex = oesTexId
        val oldLutTex = lutTexId
        val oldMaskTex = maskTexId
        val oldProgram = program
        renderHandler = null
        renderThread = null
        cameraSurface = null
        cameraSurfaceTexture = null
        outputSurface = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        oesTexId = 0
        lutTexId = 0
        maskTexId = 0
        program = 0
        uploadedLutKey = null
        hasUploadedMask = false
        uploadedMaskSeq = -1L
        hasCameraFrame.set(false)
        if (handler != null && thread != null) {
            handler.post {
                releaseGlHandles(
                    camSurf = oldCameraSurface,
                    camSt = oldCameraSt,
                    outSurf = oldOutSurface,
                    display = oldDisplay,
                    context = oldContext,
                    surface = oldSurface,
                    oesTex = oldOesTex,
                    lutTex = oldLutTex,
                    maskTex = oldMaskTex,
                    prog = oldProgram
                )
                thread.quitSafely()
            }
        } else {
            releaseGlHandles(
                camSurf = oldCameraSurface,
                camSt = oldCameraSt,
                outSurf = oldOutSurface,
                display = oldDisplay,
                context = oldContext,
                surface = oldSurface,
                oesTex = oldOesTex,
                lutTex = oldLutTex,
                maskTex = oldMaskTex,
                prog = oldProgram
            )
        }
    }

    fun release() {
        if (isReleased.getAndSet(true)) return
        stopRenderer()
        runCatching { glExecutor.shutdown() }
    }

    private fun initEgl(outSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL_NO_DISPLAY" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) { "eglInitialize failed" }
        val cfgAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, cfgs, 0, 1, num, 0) && num[0] > 0)
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE)
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext))
    }

    private fun initGlResources() {
        val glRenderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: "unknown"
        val glVendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown"
        val glVersion = GLES20.glGetString(GLES20.GL_VERSION) ?: "unknown"
        Log.i(tag, "Photo/Preview GPU pipeline active: renderer='$glRenderer' vendor='$glVendor' version='$glVersion'")

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val tex = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        quadBuffer = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(quad); position(0) }
        texBuffer = ByteBuffer.allocateDirect(tex.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(tex); position(0) }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMvpMatrix")
        uCameraTexLoc = GLES20.glGetUniformLocation(program, "uCameraTex")
        uLutTexLoc = GLES20.glGetUniformLocation(program, "uLutTex")
        uLogModeLoc = GLES20.glGetUniformLocation(program, "uLogMode")
        uLutEnabledLoc = GLES20.glGetUniformLocation(program, "uLutEnabled")
        uLutIntensityLoc = GLES20.glGetUniformLocation(program, "uLutIntensity")
        uLutSizeLoc = GLES20.glGetUniformLocation(program, "uLutSize")
        uUseBt2020Loc = GLES20.glGetUniformLocation(program, "uUseBt2020")
        uTexelSizeLoc = GLES20.glGetUniformLocation(program, "uTexelSize")
        uStyleEnabledLoc = GLES20.glGetUniformLocation(program, "uStyleEnabled")
        uStyleMonoLoc = GLES20.glGetUniformLocation(program, "uStyleMono")
        uStyleToneLoc = GLES20.glGetUniformLocation(program, "uStyleTone")
        uStyleColorLoc = GLES20.glGetUniformLocation(program, "uStyleColor")
        uStyleMonoWLoc = GLES20.glGetUniformLocation(program, "uStyleMonoW")
        uStyleShadowTintLoc = GLES20.glGetUniformLocation(program, "uStyleShadowTint")
        uStyleHiTintLoc = GLES20.glGetUniformLocation(program, "uStyleHiTint")
        uBeautyLevelLoc = GLES20.glGetUniformLocation(program, "uBeautyLevel")
        uFace0Loc = GLES20.glGetUniformLocation(program, "uFace0")
        uFace1Loc = GLES20.glGetUniformLocation(program, "uFace1")
        uFaceCountLoc = GLES20.glGetUniformLocation(program, "uFaceCount")
        uBokehLevelLoc = GLES20.glGetUniformLocation(program, "uBokehLevel")
        uBokehStyleLoc = GLES20.glGetUniformLocation(program, "uBokehStyle")
        uMaskTexLoc = GLES20.glGetUniformLocation(program, "uMaskTex")
        uMaskValidLoc = GLES20.glGetUniformLocation(program, "uMaskValid")
        uMaskConfidenceLoc = GLES20.glGetUniformLocation(program, "uMaskConfidence")

        val ids = IntArray(3)
        GLES20.glGenTextures(3, ids, 0)
        oesTexId = ids[0]
        lutTexId = ids[1]
        maskTexId = ids[2]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Upload 2x2 fallback white LUT texture so sampler2D is always complete
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val identity = BuiltInLuts.generateIdentity(size = 2)
        val buf = identity.packTo2DAtlasRgba8()
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 2, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        lutTexSize = 2

        // Pre-allocate 256x256 GL_LUMINANCE_ALPHA texture (L=foreground sharpness, A=relative CoC/depth)
        val maskSide = PortraitMaskMath.MODEL_INPUT_SIZE
        val maskBuf = ByteBuffer.allocateDirect(maskSide * maskSide * 2).apply {
            for (i in 0 until maskSide * maskSide) {
                put(0xFF.toByte())
                put(0x00.toByte())
            }
            position(0)
        }
        maskByteBuffer = maskBuf
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
            maskSide, maskSide, 0, GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, maskBuf
        )
        hasUploadedMask = false
        uploadedMaskSeq = -1L
        currentMaskConfidence = 0f
    }

    private fun updateAspectFillMatrix() {
        Matrix.setIdentityM(mvpMatrix, 0)
        if (viewW <= 0 || viewH <= 0 || bufferW <= 0 || bufferH <= 0) return
        // Camera buffers are typically landscape (w > h) while portrait view is (h > w)
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val bufAspect = if (viewH > viewW && bufferW > bufferH) {
            bufferH.toFloat() / bufferW.toFloat()
        } else {
            bufferW.toFloat() / bufferH.toFloat()
        }
        val scaleX: Float
        val scaleY: Float
        if (bufAspect > viewAspect) {
            scaleX = bufAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / bufAspect
        }
        Matrix.scaleM(mvpMatrix, 0, scaleX, scaleY, 1f)
    }

    private fun drawFrameIfReady() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || program == 0) return
        val camSt = cameraSurfaceTexture ?: return
        try {
            if (frameAvailable.getAndSet(false)) {
                camSt.updateTexImage()
                camSt.getTransformMatrix(stMatrix)
                hasCameraFrame.set(true)
            }
            if (!hasCameraFrame.get()) return

            val p = paramsRef.get()
            if (p.applyLut && p.lutData != null && p.lutKey != uploadedLutKey) {
                val atlas = p.lutData.packTo2DAtlasRgba8()
                GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.LUT_3D))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    p.lutData.size * p.lutData.size, p.lutData.size,
                    0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, atlas
                )
                lutTexSize = p.lutData.size
                uploadedLutKey = p.lutKey
            }

            // Upload latest stabilized AI portrait mask/depth frame (GL_LUMINANCE_ALPHA: L=fg, A=CoC)
            val maskFrame = pendingMaskRef.get()
            if (maskFrame != null && maskFrame.sequence != uploadedMaskSeq && maskTexId != 0) {
                val pixelCount = maskFrame.width * maskFrame.height
                val expectedLa = pixelCount * 2
                val buf = maskByteBuffer?.takeIf { it.capacity() >= expectedLa }
                    ?: ByteBuffer.allocateDirect(expectedLa).also { maskByteBuffer = it }
                buf.clear()
                val laSrc = maskFrame.maskDepthLaBytes
                if (laSrc != null && laSrc.size >= expectedLa) {
                    buf.put(laSrc, 0, expectedLa)
                } else {
                    val alphaSrc = maskFrame.alphaBytes
                    for (i in 0 until pixelCount) {
                        val a = alphaSrc[i]
                        buf.put(a)
                        buf.put((255 - (a.toInt() and 0xFF)).toByte())
                    }
                }
                buf.position(0)
                GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0,
                    maskFrame.width, maskFrame.height,
                    GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE, buf
                )
                uploadedMaskSeq = maskFrame.sequence
                hasUploadedMask = true
                currentMaskConfidence = 1f
            }

            GLES20.glViewport(0, 0, viewW.coerceAtLeast(1), viewH.coerceAtLeast(1))
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program)
            GLES20.glEnableVertexAttribArray(aPosLoc)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuffer)
            GLES20.glEnableVertexAttribArray(aTexLoc)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer)

            GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)
            GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvpMatrix, 0)

            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.OES_CAMERA))
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glUniform1i(uCameraTexLoc, VideoTextureUnits.OES_CAMERA)

            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.LUT_3D))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
            GLES20.glUniform1i(uLutTexLoc, VideoTextureUnits.LUT_3D)

            GLES20.glActiveTexture(VideoTextureUnits.glTextureEnum(VideoTextureUnits.PORTRAIT_MASK))
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
            GLES20.glUniform1i(uMaskTexLoc, VideoTextureUnits.PORTRAIT_MASK)
            GLES20.glUniform1f(uMaskValidLoc, if (hasUploadedMask) 1f else 0f)
            if (uMaskConfidenceLoc >= 0) GLES20.glUniform1f(uMaskConfidenceLoc, currentMaskConfidence)

            GLES20.glUniform1i(uLogModeLoc, p.logProfile.shaderMode)
            GLES20.glUniform1f(uLutEnabledLoc, if (p.applyLut && p.lutData != null) 1f else 0f)
            GLES20.glUniform1f(uLutIntensityLoc, p.lutIntensity)
            GLES20.glUniform1f(uLutSizeLoc, lutTexSize.toFloat())
            GLES20.glUniform1f(uUseBt2020Loc, if (p.useBt2020) 1f else 0f)
            GLES20.glUniform2f(
                uTexelSizeLoc,
                1f / bufferW.coerceAtLeast(320).toFloat(),
                1f / bufferH.coerceAtLeast(240).toFloat()
            )

            val st = p.masterStyle
            if (st != null && !st.isIdentityNeutral) {
                GLES20.glUniform1f(uStyleEnabledLoc, 1f)
                GLES20.glUniform1f(uStyleMonoLoc, if (st.isMonochrome) 1f else 0f)
                GLES20.glUniform4f(uStyleToneLoc, st.contrast, st.shadowLift, st.highlightRollOff, st.vignette)
                GLES20.glUniform4f(uStyleColorLoc, st.saturation, st.vibrance, st.warmth, st.tint)
                GLES20.glUniform3f(uStyleMonoWLoc, st.monoR, st.monoG, st.monoB)
                GLES20.glUniform3f(uStyleShadowTintLoc, st.shadowTintR, st.shadowTintG, st.shadowTintB)
                GLES20.glUniform3f(uStyleHiTintLoc, st.highlightTintR, st.highlightTintG, st.highlightTintB)
            } else {
                GLES20.glUniform1f(uStyleEnabledLoc, 0f)
            }

            GLES20.glUniform1f(uBeautyLevelLoc, p.faceBeautyLevel)
            GLES20.glUniform1f(uBokehLevelLoc, p.bokehLevel)
            if (uBokehStyleLoc >= 0) GLES20.glUniform1f(uBokehStyleLoc, p.bokehStyle.shaderFactor)
            val fCount = p.trackedFaces.size.coerceAtMost(2)
            GLES20.glUniform1i(uFaceCountLoc, fCount)
            if (fCount >= 1) {
                val f0 = p.trackedFaces[0]
                GLES20.glUniform4f(uFace0Loc, f0.centerX, f0.centerY, f0.width * 0.56f, f0.height * 0.60f)
            } else {
                GLES20.glUniform4f(uFace0Loc, 0.5f, 0.45f, 0.24f, 0.30f)
            }
            if (fCount >= 2) {
                val f1 = p.trackedFaces[1]
                GLES20.glUniform4f(uFace1Loc, f1.centerX, f1.centerY, f1.width * 0.56f, f1.height * 0.60f)
            } else {
                GLES20.glUniform4f(uFace1Loc, -2f, -2f, 0.01f, 0.01f)
            }

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (t: Throwable) {
            Log.e(tag, "Error drawing GL LUT preview frame", t)
        }
    }

    private fun releaseGlInternal() {
        val oldCameraSurface = cameraSurface
        val oldCameraSt = cameraSurfaceTexture
        val oldOutSurface = outputSurface
        val oldDisplay = eglDisplay
        val oldContext = eglContext
        val oldSurface = eglSurface
        val oldOesTex = oesTexId
        val oldLutTex = lutTexId
        val oldMaskTex = maskTexId
        val oldProgram = program
        cameraSurface = null
        cameraSurfaceTexture = null
        outputSurface = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        oesTexId = 0
        lutTexId = 0
        maskTexId = 0
        program = 0
        uploadedLutKey = null
        hasUploadedMask = false
        uploadedMaskSeq = -1L
        hasCameraFrame.set(false)
        releaseGlHandles(
            camSurf = oldCameraSurface,
            camSt = oldCameraSt,
            outSurf = oldOutSurface,
            display = oldDisplay,
            context = oldContext,
            surface = oldSurface,
            oesTex = oldOesTex,
            lutTex = oldLutTex,
            maskTex = oldMaskTex,
            prog = oldProgram
        )
    }

    private fun releaseGlHandles(
        camSurf: Surface?,
        camSt: SurfaceTexture?,
        outSurf: Surface?,
        display: EGLDisplay,
        context: EGLContext,
        surface: EGLSurface,
        oesTex: Int,
        lutTex: Int,
        maskTex: Int,
        prog: Int
    ) {
        runCatching { camSurf?.release() }
        runCatching { camSt?.release() }
        if (display != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                if (oesTex != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTex), 0)
                if (lutTex != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTex), 0)
                if (maskTex != 0) GLES20.glDeleteTextures(1, intArrayOf(maskTex), 0)
                if (prog != 0) GLES20.glDeleteProgram(prog)
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
        runCatching { outSurf?.release() }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        val st = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("GL LUT preview link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val st = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw IllegalStateException("GL LUT preview shader compile failed: $log")
        }
        return sh
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            uniform mat4 uMvpMatrix;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vScreenUv = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
            }
        """

        /**
         * Shared exact GLSL color math:
         * - Rec.709 -> Linear light
         * - Optional BT.709 -> BT.2020 gamut transform (ITU-R BT.2087)
         * - Verified OPPO O-Log transfer formula (0.139 * ln(16 * r + 0.019) + 0.614)
         *   or wide-latitude Pro Log software curve
         * - Exact trilinear 3D LUT interpolation over packed 2D strip atlas (size*size x size)
         */
        const val GLSL_LOG_AND_LUT_FUNCTIONS = """
            vec3 rec709ToLinear(vec3 c) {
                vec3 lo = c / 4.5;
                vec3 hi = pow((c + 0.099) / 1.099, vec3(1.0 / 0.45));
                return mix(lo, hi, step(vec3(0.081), c));
            }

            vec3 linearToRec709(vec3 c) {
                vec3 x = max(c, vec3(0.0));
                vec3 lo = x * 4.5;
                vec3 hi = 1.099 * pow(x, vec3(0.45)) - 0.099;
                return clamp(mix(lo, hi, step(vec3(0.018), x)), 0.0, 1.0);
            }

            vec3 linearRec709ToBt2020(vec3 c) {
                return vec3(
                    0.6274040 * c.r + 0.3292820 * c.g + 0.0433136 * c.b,
                    0.0690970 * c.r + 0.9195400 * c.g + 0.0113612 * c.b,
                    0.0163916 * c.r + 0.0880132 * c.g + 0.8955950 * c.b
                );
            }

            // Official OPPO O-Log encoding curve: P = 0.139 * ln(16 * R + 0.019) + 0.614
            vec3 encodeOLog(vec3 lin) {
                vec3 r = max(lin, vec3(0.0));
                return clamp(0.139 * log(16.0 * r + 0.019) + 0.614, 0.0, 1.0);
            }

            // Wide-latitude Pro Log software encoding curve
            vec3 encodeProLog(vec3 lin) {
                vec3 r = max(lin, vec3(0.0));
                return clamp(0.165 * log(r + 0.0085) + 0.996, 0.0, 1.0);
            }

            vec3 applyLogCurve(vec3 rec709Rgb, int logMode, float useBt2020) {
                // Critical colour-management fix: NEVER label raw Rec.709 primaries as BT.2020.
                if (logMode == 0 && useBt2020 <= 0.5) return rec709Rgb;
                vec3 lin = rec709ToLinear(clamp(rec709Rgb, 0.0, 1.0));
                if (useBt2020 > 0.5) {
                    lin = max(linearRec709ToBt2020(lin), vec3(0.0));
                }
                if (logMode == 0) {
                    return linearToRec709(lin);
                }
                if (logMode == 1) {
                    return encodeOLog(lin);
                }
                return encodeProLog(lin);
            }

            // Universal exact trilinear 3D LUT sampling from 2D strip atlas (width = N*N, height = N)
            vec3 sampleLut3D(sampler2D lutTex, vec3 color, float lutSize) {
                vec3 c = clamp(color, 0.0, 1.0);
                float maxIdx = lutSize - 1.0;
                float bScaled = c.b * maxIdx;
                float b0 = floor(bScaled);
                float b1 = min(b0 + 1.0, maxIdx);
                float bFrac = bScaled - b0;

                float atlasW = lutSize * lutSize;
                // Center of texel addressing avoids cross-slice bleeding on GL_LINEAR
                float rCoord = (c.r * maxIdx + 0.5);
                float gCoord = (c.g * maxIdx + 0.5) / lutSize;

                vec2 uv0 = vec2((b0 * lutSize + rCoord) / atlasW, gCoord);
                vec2 uv1 = vec2((b1 * lutSize + rCoord) / atlasW, gCoord);

                vec3 col0 = texture2D(lutTex, uv0).rgb;
                vec3 col1 = texture2D(lutTex, uv1).rgb;
                return mix(col0, col1, bFrac);
            }
            vec3 sCurveMaster(vec3 x, float strength) {
                vec3 v = clamp(x, 0.0, 1.0);
                vec3 s = v * v * (3.0 - 2.0 * v);
                return mix(v, s, strength);
            }

            vec3 rollOffMasterHighlight(vec3 v, float strength) {
                vec3 t = max(v - vec3(0.70), vec3(0.0)) / 0.30;
                vec3 comp = t / (vec3(1.0) + t * strength * 1.15);
                vec3 outHi = clamp(vec3(0.70) + comp * 0.30 * (1.0 + strength * 0.35), 0.0, 1.0);
                return mix(v, outHi, step(vec3(0.70), v));
            }

            vec3 applyMasterStyle(
                vec3 rgb,
                vec2 screenUv,
                float isMono,
                vec4 tone,
                vec4 color,
                vec3 monoW,
                vec3 shTint,
                vec3 hiTint
            ) {
                vec3 c = clamp(rgb, 0.0, 1.0);
                // Warmth & tint bias
                float warmth = color.z;
                float tint = color.w;
                c.r = clamp(c.r * (1.0 + warmth * 0.09 + tint * 0.04), 0.0, 1.0);
                c.g = clamp(c.g * (1.0 - tint * 0.05), 0.0, 1.0);
                c.b = clamp(c.b * (1.0 - warmth * 0.09 + tint * 0.04), 0.0, 1.0);

                if (tone.z > 0.001) c = rollOffMasterHighlight(c, tone.z);
                if (tone.x > 0.001) c = sCurveMaster(c, tone.x);
                if (tone.y > 0.001) c = vec3(tone.y) + c * (1.0 - tone.y);

                float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
                if (isMono > 0.5) {
                    float y = clamp(dot(c, monoW), 0.0, 1.0);
                    c = vec3(y);
                } else {
                    float maxC = max(c.r, max(c.g, c.b));
                    float minC = min(c.r, min(c.g, c.b));
                    float satTotal = color.x * (1.0 + color.y * (1.0 - (maxC - minC)));
                    c = clamp(vec3(luma) + (c - vec3(luma)) * satTotal, 0.0, 1.0);
                }

                float shW = pow(clamp(1.0 - luma, 0.0, 1.0), 1.8);
                float hiW = pow(clamp(luma, 0.0, 1.0), 1.5);
                c = clamp(c + shW * shTint + hiW * hiTint, 0.0, 1.0);

                if (tone.w > 0.001) {
                    vec2 d = (screenUv - vec2(0.5)) * 2.0;
                    float d2 = clamp(dot(d, d), 0.0, 2.0);
                    float vig = clamp(1.0 - tone.w * (d2 * 0.48), 0.65, 1.0);
                    c *= vig;
                }
                return c;
            }

            float skinMaskYCbCr(vec3 rgb) {
                float y = dot(rgb, vec3(0.299, 0.587, 0.114));
                float cb = 0.5 - 0.168736 * rgb.r - 0.331264 * rgb.g + 0.5 * rgb.b;
                float cr = 0.5 + 0.5 * rgb.r - 0.418688 * rgb.g - 0.081312 * rgb.b;
                if (y < 0.10 || y > 0.97) return 0.0;
                float cbD = max(0.0, max(0.30 - cb, cb - 0.505));
                float crD = max(0.0, max(0.515 - cr, cr - 0.69));
                float d = length(vec2(cbD, crD));
                float cw = clamp(1.0 - d / 0.065, 0.0, 1.0);
                float warmSep = clamp((cr - cb - 0.039) / 0.055, 0.0, 1.0);
                return cw * cw * warmSep;
            }

            float faceEllipseWeight(vec2 uv, vec4 rect) {
                vec2 d = (uv - rect.xy) / max(rect.zw, vec2(0.01));
                float d2 = dot(d, d);
                return 1.0 - smoothstep(0.52, 1.25, d2);
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uCameraTex;
            uniform sampler2D uLutTex;
            uniform int uLogMode;
            uniform float uLutEnabled;
            uniform float uLutIntensity;
            uniform float uLutSize;
            uniform float uUseBt2020;
            uniform vec2 uTexelSize;
            uniform float uStyleEnabled;
            uniform float uStyleMono;
            uniform vec4 uStyleTone;
            uniform vec4 uStyleColor;
            uniform vec3 uStyleMonoW;
            uniform vec3 uStyleShadowTint;
            uniform vec3 uStyleHiTint;
            uniform float uBeautyLevel;
            uniform float uBokehLevel;
            uniform float uBokehStyle;
            uniform sampler2D uMaskTex;
            uniform float uMaskValid;
            uniform float uMaskConfidence;
            uniform mat4 uTexMatrix;
            uniform int uFaceCount;
            uniform vec4 uFace0;
            uniform vec4 uFace1;
            varying vec2 vTexCoord;
            varying vec2 vScreenUv;
        """ + GLSL_LOG_AND_LUT_FUNCTIONS + """
            void main() {
                vec3 baseRgb = texture2D(uCameraTex, vTexCoord).rgb;
                vec3 workRgb = baseRgb;

                // Live natural Face Beauty (edge-preserving YCbCr skin smoothing inside detected faces)
                if (uBeautyLevel > 0.01) {
                    float fW = faceEllipseWeight(vScreenUv, uFace0);
                    if (uFaceCount > 1) {
                        fW = max(fW, faceEllipseWeight(vScreenUv, uFace1));
                    }
                    // When detector has not yet fired, restrict softly to central portrait region
                    if (uFaceCount == 0) {
                        fW = (1.0 - smoothstep(0.28, 0.72, length((vScreenUv - vec2(0.5, 0.44)) * vec2(1.2, 1.0)))) * 0.45;
                    }
                    float skinW = skinMaskYCbCr(baseRgb);
                    if (fW > 0.01 && skinW > 0.02) {
                        vec2 r = uTexelSize * (2.5 + uBeautyLevel * 3.0);
                        vec3 n1 = texture2D(uCameraTex, vTexCoord + vec2(r.x, 0.0)).rgb;
                        vec3 n2 = texture2D(uCameraTex, vTexCoord - vec2(r.x, 0.0)).rgb;
                        vec3 n3 = texture2D(uCameraTex, vTexCoord + vec2(0.0, r.y)).rgb;
                        vec3 n4 = texture2D(uCameraTex, vTexCoord - vec2(0.0, r.y)).rgb;
                        float cL = dot(baseRgb, vec3(0.299, 0.587, 0.114));
                        float edge = abs(dot(n1 - n2, vec3(0.299, 0.587, 0.114))) +
                                     abs(dot(n3 - n4, vec3(0.299, 0.587, 0.114)));
                        // Keep eyes, brows, lashes, lips sharp
                        float detailKeep = 1.0 - smoothstep(0.05, 0.19, edge);
                        float sig = 0.055 + uBeautyLevel * 0.06;
                        float den = 2.0 * sig * sig;
                        float w1 = exp(-pow(dot(n1, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w2 = exp(-pow(dot(n2, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w3 = exp(-pow(dot(n3, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        float w4 = exp(-pow(dot(n4, vec3(0.299, 0.587, 0.114)) - cL, 2.0) / den);
                        vec3 smoothCol = (baseRgb + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / (1.0 + w1 + w2 + w3 + w4);
                        float blend = fW * skinW * detailKeep * (uBeautyLevel * 0.68);
                        workRgb = mix(baseRgb, smoothCol, clamp(blend, 0.0, 0.72));
                    }
                }

                // TRUE Zero-Fog Depth-Driven Optical Bokeh (unrolled 16-tap Vogel disc, linear light,
                // strict foreground exclusion, and 5-tap joint-bilateral edge snap).
                // Works seamlessly with BOTH Back Camera Depth Anything V2 AND Front Camera selfie_segmenter!
                if (uBokehLevel > 0.05 && uMaskValid > 0.5 && uMaskConfidence > 0.001) {
                    vec4 maskC = texture2D(uMaskTex, vScreenUv);
                    float rawFg = maskC.r;
                    float depthCoc = maskC.a;

                    // 4-tap unrolled joint-bilateral edge refinement on boundary band only
                    float refinedFg = rawFg;
                    if (rawFg > 0.06 && rawFg < 0.94) {
                        vec2 eStep = vec2(0.006, 0.006);
                        float wSum = 1.0;
                        float aSum = rawFg;
                        vec2 nScr;
                        vec2 nCam;
                        vec3 diff;
                        float ew;
                        float na;

                        nScr = clamp(vScreenUv + vec2(eStep.x, eStep.y), vec2(0.001), vec2(0.999));
                        nCam = (uTexMatrix * vec4(nScr.x, 1.0 - nScr.y, 0.0, 1.0)).xy;
                        diff = texture2D(uCameraTex, nCam).rgb - baseRgb;
                        ew = exp(-dot(diff, diff) * 36.0);
                        na = texture2D(uMaskTex, nScr).r;
                        aSum += na * ew; wSum += ew;

                        nScr = clamp(vScreenUv + vec2(-eStep.x, eStep.y), vec2(0.001), vec2(0.999));
                        nCam = (uTexMatrix * vec4(nScr.x, 1.0 - nScr.y, 0.0, 1.0)).xy;
                        diff = texture2D(uCameraTex, nCam).rgb - baseRgb;
                        ew = exp(-dot(diff, diff) * 36.0);
                        na = texture2D(uMaskTex, nScr).r;
                        aSum += na * ew; wSum += ew;

                        nScr = clamp(vScreenUv + vec2(eStep.x, -eStep.y), vec2(0.001), vec2(0.999));
                        nCam = (uTexMatrix * vec4(nScr.x, 1.0 - nScr.y, 0.0, 1.0)).xy;
                        diff = texture2D(uCameraTex, nCam).rgb - baseRgb;
                        ew = exp(-dot(diff, diff) * 36.0);
                        na = texture2D(uMaskTex, nScr).r;
                        aSum += na * ew; wSum += ew;

                        nScr = clamp(vScreenUv + vec2(-eStep.x, -eStep.y), vec2(0.001), vec2(0.999));
                        nCam = (uTexMatrix * vec4(nScr.x, 1.0 - nScr.y, 0.0, 1.0)).xy;
                        diff = texture2D(uCameraTex, nCam).rgb - baseRgb;
                        ew = exp(-dot(diff, diff) * 36.0);
                        na = texture2D(uMaskTex, nScr).r;
                        aSum += na * ew; wSum += ew;

                        refinedFg = clamp(aSum / wSum, 0.0, 1.0);
                    }

                    float bgMask = 1.0 - smoothstep(0.12, 0.88, refinedFg);
                    if (bgMask > 0.008) {
                        float cocScale = mix(0.32, 1.0, smoothstep(0.08, 0.88, depthCoc));
                        float styleScale = mix(0.84, 1.24, uBokehStyle);
                        float aspectCorr = clamp(uTexelSize.y / max(uTexelSize.x, 0.0001), 0.5, 2.0);
                        vec2 rUv = vec2(1.0, aspectCorr) * ((0.0045 + uBokehLevel * 0.022) * styleScale * cocScale);
                        float specGain = mix(0.55, 1.85, uBokehStyle);
                        float specThr = mix(0.46, 0.30, uBokehStyle);
                        float rimBias = mix(-0.10, 0.22, uBokehStyle);

                        float selfBg = smoothstep(0.08, 0.56, 1.0 - rawFg);
                        float selfW = selfBg * selfBg;
                        vec3 linSelf = baseRgb * baseRgb;
                        vec3 accum = linSelf * selfW;
                        float wSum = selfW;

                        vec2 tScr; vec2 tCam; float tBg; vec3 tLin; float tLum; float tSpec; float tw;

                        tScr = clamp(vScreenUv + vec2( 0.1768,  0.0000) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.031, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.2259,  0.2070) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.094, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.0346, -0.3937) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.156, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.2981,  0.3596) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.219, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.5227, -0.0819) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.281, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.4293, -0.3970) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.344, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.0742,  0.6331) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.406, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.4712, -0.4922) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.469, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.7224,  0.0875) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.531, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.5435,  0.5469) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.594, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.0752, -0.8087) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.656, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.5060,  0.6844) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.719, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.8404, -0.2738) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.781, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2( 0.7429, -0.5567) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.844, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.2699,  0.9163) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.906, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        tScr = clamp(vScreenUv + vec2(-0.3712, -0.9039) * rUv, vec2(0.001), vec2(0.999));
                        tCam = (uTexMatrix * vec4(tScr.x, 1.0 - tScr.y, 0.0, 1.0)).xy;
                        tBg = smoothstep(0.08, 0.56, 1.0 - texture2D(uMaskTex, tScr).r);
                        tLin = texture2D(uCameraTex, tCam).rgb; tLin *= tLin;
                        tLum = dot(tLin, vec3(0.2126, 0.7152, 0.0722));
                        tSpec = 1.0 + smoothstep(specThr, 0.96, tLum) * specGain;
                        tw = (tBg * tBg) * tSpec * clamp(1.0 + rimBias * 0.969, 0.65, 1.35);
                        accum += tLin * tw; wSum += tw;

                        if (wSum > 0.001) {
                            vec3 bokehSrgb = sqrt(clamp(accum / wSum, 0.0, 1.0));
                            float onset = smoothstep(0.05, 0.16, uBokehLevel);
                            float finalMix = clamp(bgMask * onset * uMaskConfidence, 0.0, 1.0);
                            workRgb = mix(workRgb, bokehSrgb, finalMix);
                        }
                    }
                }

                // MASTER style rendering mode
                if (uStyleEnabled > 0.5) {
                    workRgb = applyMasterStyle(
                        workRgb, vScreenUv, uStyleMono, uStyleTone, uStyleColor,
                        uStyleMonoW, uStyleShadowTint, uStyleHiTint
                    );
                }

                vec3 logRgb = applyLogCurve(workRgb, uLogMode, uUseBt2020);
                vec3 finalRgb = logRgb;
                if (uLutEnabled > 0.5) {
                    vec3 lutRgb = sampleLut3D(uLutTex, logRgb, uLutSize);
                    finalRgb = mix(logRgb, lutRgb, clamp(uLutIntensity, 0.0, 1.0));
                }
                gl_FragColor = vec4(clamp(finalRgb, 0.0, 1.0), 1.0);
            }
        """
    }
}

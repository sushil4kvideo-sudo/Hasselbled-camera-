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
        val useBt2020: Boolean = false
    )

    private val paramsRef = AtomicReference(RenderParams())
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
        val next = RenderParams(
            logProfile = logProfile,
            applyLut = applyLutToPreview && lutData != null,
            lutKey = lutKey,
            lutData = lutData,
            lutIntensity = lutIntensity.coerceIn(0f, 1f),
            useBt2020 = useBt2020
        )
        paramsRef.set(next)
        renderHandler?.post { drawFrameIfReady() }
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
        renderHandler = null
        renderThread = null
        if (handler != null && thread != null) {
            handler.post {
                releaseGlInternal()
                thread.quitSafely()
            }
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

        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        oesTexId = ids[0]
        lutTexId = ids[1]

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
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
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

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glUniform1i(uCameraTexLoc, 0)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId)
            GLES20.glUniform1i(uLutTexLoc, 1)

            GLES20.glUniform1i(uLogModeLoc, p.logProfile.shaderMode)
            GLES20.glUniform1f(uLutEnabledLoc, if (p.applyLut && p.lutData != null) 1f else 0f)
            GLES20.glUniform1f(uLutIntensityLoc, p.lutIntensity)
            GLES20.glUniform1f(uLutSizeLoc, lutTexSize.toFloat())
            GLES20.glUniform1f(uUseBt2020Loc, if (p.useBt2020) 1f else 0f)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (t: Throwable) {
            Log.e(tag, "Error drawing GL LUT preview frame", t)
        }
    }

    private fun releaseGlInternal() {
        runCatching { cameraSurface?.release() }; cameraSurface = null
        runCatching { cameraSurfaceTexture?.release() }; cameraSurfaceTexture = null
        uploadedLutKey = null
        hasCameraFrame.set(false)
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                if (oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                if (lutTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(lutTexId), 0)
                if (program != 0) GLES20.glDeleteProgram(program)
                oesTexId = 0; lutTexId = 0; program = 0
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        runCatching { outputSurface?.release() }; outputSurface = null
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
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
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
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
                if (logMode == 0) return rec709Rgb;
                vec3 lin = rec709ToLinear(clamp(rec709Rgb, 0.0, 1.0));
                if (useBt2020 > 0.5) {
                    lin = max(linearRec709ToBt2020(lin), vec3(0.0));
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
            varying vec2 vTexCoord;
        """ + GLSL_LOG_AND_LUT_FUNCTIONS + """
            void main() {
                vec3 baseRgb = texture2D(uCameraTex, vTexCoord).rgb;
                vec3 logRgb = applyLogCurve(baseRgb, uLogMode, uUseBt2020);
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

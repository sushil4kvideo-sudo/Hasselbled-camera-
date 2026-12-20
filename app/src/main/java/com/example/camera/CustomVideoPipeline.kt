package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Custom GPU-accelerated video processing & encoding pipeline:
 * Camera2/CameraX Surface -> SurfaceTexture (OES, zero-copy)
 *   -> GLSL Pass 1: Motion-aware Adaptive Temporal NR (ping-pong FBO)
 *                   + Edge-preserving Bilateral Spatial Denoise
 *                   + Highlight Roll-off & Adaptive Low-Light Shadow Lift
 *                   + Edge-gated Adaptive Sharpening
 *   -> GLSL Pass 2: Blit to MediaCodec AVC Input Surface
 *   -> Synchronized AudioRecord + AAC MediaCodec
 *   -> MediaMuxer -> MediaStore MP4
 *
 * All heavy work runs off the main UI thread with bounded ping-pong buffers and clean teardown.
 */
class CustomVideoPipeline(private val context: Context) {

    private val tag = "CustomVideoPipeline"
    private val isRecording = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var audioThread: Thread? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val muxerLock = Any()

    private var encoderInputSurface: Surface? = null
    private var cameraInputTextureId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null
        private set

    private var fboIds = IntArray(2)
    private var fboTexIds = IntArray(2)
    private var writeFboIndex = 0
    private var hasPrevFrame = false

    private var processProgram = 0
    private var blitProgram = 0
    private var vertexBuffer: FloatBuffer? = null
    private var texBuffer: FloatBuffer? = null

    private var frameWidth = 1280
    private var frameHeight = 720
    private var targetFps = 30
    private var lowLightBoostStrength = 0.65f
    private var enableAudio = false
    private val startPtsNs = AtomicLong(-1L)
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    private var droppedFrames = 0
    private var encodedFrames = 0
    private var frameCountTotal = 0L

    private var onSavedCallback: ((Uri) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null

    /**
     * Prepares the EGL/OpenGL ES processing pipeline, MediaCodec encoders, and MediaMuxer.
     * Returns the Surface that CameraX/Camera2 should render frames into.
     */
    @SuppressLint("MissingPermission")
    fun prepareAndStart(
        width: Int,
        height: Int,
        fps: Int,
        bitrateBps: Int,
        recordAudio: Boolean,
        lowLightBoost: Boolean,
        onReadySurface: (Surface) -> Unit,
        onSaved: (Uri) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isRecording.get()) return
        frameWidth = width
        frameHeight = height
        targetFps = fps.coerceIn(24, 60)
        lowLightBoostStrength = if (lowLightBoost) 0.85f else 0.35f
        enableAudio = recordAudio
        onSavedCallback = onSaved
        onErrorCallback = onError
        isStopping.set(false)
        hasPrevFrame = false
        startPtsNs.set(-1L)
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        droppedFrames = 0
        encodedFrames = 0
        frameCountTotal = 0L
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false

        val thread = HandlerThread("ProCamGpuVideo")
        thread.start()
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        handler.post {
            try {
                // 1. Create MediaStore MP4 target
                val uri = createMediaStoreVideoUri()
                outputUri = uri
                val pfd = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.contentResolver.openFileDescriptor(uri, "rw")
                } else null
                if (pfd == null) {
                    throw IllegalStateException("Cannot open MP4 output descriptor")
                }
                outputPfd = pfd
                muxer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                } else {
                    throw IllegalStateException("Custom muxer requires API 26+")
                }

                // 2. Configure AVC hardware video encoder
                val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                    setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val encSurface = vCodec.createInputSurface()
                vCodec.start()
                videoEncoder = vCodec
                encoderInputSurface = encSurface

                // 3. Configure optional AAC audio encoder + AudioRecord
                if (enableAudio) {
                    setupAudioEncoder()
                }

                // 4. Initialize EGL14 offscreen context bound to encoder surface
                initEgl(encSurface)

                // 5. Compile GLSL shaders & allocate ping-pong FBOs
                initGlResources(width, height)

                // 6. Create OES SurfaceTexture for zero-copy camera frame arrival
                val texIds = IntArray(1)
                GLES20.glGenTextures(1, texIds, 0)
                cameraInputTextureId = texIds[0]
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraInputTextureId)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

                val st = SurfaceTexture(cameraInputTextureId).apply {
                    setDefaultBufferSize(width, height)
                    setOnFrameAvailableListener({ surfaceTex ->
                        if (isRecording.get() && !isStopping.get()) {
                            onCameraFrameAvailable(surfaceTex)
                        }
                    }, handler)
                }
                cameraSurfaceTexture = st
                val camSurface = Surface(st)
                inputSurface = camSurface

                isRecording.set(true)
                if (enableAudio) startAudioPump()
                onReadySurface(camSurface)
                Log.i(tag, "GPU Low-Light Video Pipeline started: ${width}x${height} @ ${targetFps}fps, lowLight=$lowLightBoostStrength")
            } catch (t: Throwable) {
                Log.e(tag, "Failed to initialize custom GPU video pipeline", t)
                cleanupInternal()
                onError(t.localizedMessage ?: "Custom GPU pipeline unavailable")
            }
        }
    }

    private fun onCameraFrameAvailable(st: SurfaceTexture) {
        try {
            st.updateTexImage()
            val timestampNs = st.timestamp
            if (timestampNs <= 0L) {
                droppedFrames++
                return
            }
            if (startPtsNs.get() < 0L) startPtsNs.compareAndSet(-1L, timestampNs)
            val relativePtsNs = (timestampNs - startPtsNs.get()).coerceAtLeast(0L)
            val texMatrix = FloatArray(16)
            st.getTransformMatrix(texMatrix)

            // Drain any pending video encoder output packets before pushing next frame
            drainEncoder(videoEncoder, isVideo = true, endOfStream = false)

            // Pass 1: Temporal NR + Bilateral Spatial Denoise + Tone Mapping + Adaptive Sharpen -> FBO[writeIdx]
            val writeFbo = fboIds[writeFboIndex]
            val prevTex = fboTexIds[1 - writeFboIndex]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, writeFbo)
            GLES20.glViewport(0, 0, frameWidth, frameHeight)
            GLES20.glUseProgram(processProgram)

            val posLoc = GLES20.glGetAttribLocation(processProgram, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(processProgram, "aTexCoord")
            bindQuadAttribs(posLoc, texLoc)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraInputTextureId)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(processProgram, "uCurTex"), 0)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(processProgram, "uPrevTex"), 1)

            GLES20.glUniformMatrix4fv(
                GLES20.glGetUniformLocation(processProgram, "uTexMatrix"),
                1, false, texMatrix, 0
            )
            GLES20.glUniform2f(
                GLES20.glGetUniformLocation(processProgram, "uTexelSize"),
                1f / frameWidth, 1f / frameHeight
            )
            GLES20.glUniform1f(
                GLES20.glGetUniformLocation(processProgram, "uHasPrev"),
                if (hasPrevFrame) 1f else 0f
            )
            GLES20.glUniform1f(
                GLES20.glGetUniformLocation(processProgram, "uLowLightBoost"),
                lowLightBoostStrength
            )
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Pass 2: Blit processed frame directly to MediaCodec EGL Surface
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, frameWidth, frameHeight)
            GLES20.glUseProgram(blitProgram)
            val bPos = GLES20.glGetAttribLocation(blitProgram, "aPosition")
            val bTex = GLES20.glGetAttribLocation(blitProgram, "aTexCoord")
            bindQuadAttribs(bPos, bTex)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[writeFboIndex])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProgram, "uTex"), 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Stamp monotonic GPU presentation time & submit to hardware encoder
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, relativePtsNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)

            hasPrevFrame = true
            writeFboIndex = 1 - writeFboIndex
            frameCountTotal++
            encodedFrames++
        } catch (t: Throwable) {
            Log.e(tag, "Frame processing error", t)
            droppedFrames++
        }
    }

    fun stop() {
        if (!isRecording.get() || isStopping.getAndSet(true)) return
        isRecording.set(false)

        val savedUri = outputUri
        glHandler?.post {
            try {
                // Signal end of stream to audio & video encoders cleanly
                audioThread?.join(600)
                videoEncoder?.signalEndOfInputStream()
                drainEncoder(videoEncoder, isVideo = true, endOfStream = true)
                drainEncoder(audioEncoder, isVideo = false, endOfStream = true)

                synchronized(muxerLock) {
                    if (muxerStarted) {
                        runCatching { muxer?.stop() }
                        muxerStarted = false
                    }
                }
                Log.i(tag, "Video finished: encoded=$encodedFrames, dropped=$droppedFrames")
                if (savedUri != null && encodedFrames > 0) {
                    onSavedCallback?.invoke(savedUri)
                } else {
                    savedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                    onErrorCallback?.invoke("No video frames captured")
                }
            } catch (t: Throwable) {
                Log.e(tag, "Error finalizing MP4", t)
                onErrorCallback?.invoke(t.localizedMessage ?: "Failed to save video")
            } finally {
                cleanupInternal()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioEncoder() {
        val sampleRate = 48_000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(4096)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            sampleRate,
            channelConfig,
            encoding,
            minBuf * 2
        )
        val audioFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(audioFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }

    private fun startAudioPump() {
        val rec = audioRecord ?: return
        val enc = audioEncoder ?: return
        val thread = Thread({
            val buf = ByteArray(2048)
            var samplesWritten = 0L
            runCatching { rec.startRecording() }
            while (isRecording.get() && !isStopping.get()) {
                val read = rec.read(buf, 0, buf.size)
                if (read > 0) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)
                        inBuf?.clear()
                        inBuf?.put(buf, 0, read)
                        val ptsUs = (samplesWritten * 1_000_000L) / 48_000L
                        enc.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        samplesWritten += (read / 2)
                    }
                    drainEncoder(enc, isVideo = false, endOfStream = false)
                }
            }
            // Send EOS for audio track
            val eosIdx = enc.dequeueInputBuffer(10_000)
            if (eosIdx >= 0) {
                val ptsUs = (samplesWritten * 1_000_000L) / 48_000L
                enc.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            runCatching { rec.stop() }
        }, "ProCamAudioPump")
        thread.start()
        audioThread = thread
    }

    private fun drainEncoder(codec: MediaCodec?, isVideo: Boolean, endOfStream: Boolean) {
        if (codec == null) return
        val info = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var loops = 0
        while (loops < 32) {
            loops++
            val status = codec.dequeueOutputBuffer(info, timeoutUs)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    if (loops > 6) break
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        val mx = muxer ?: return
                        if (!muxerStarted) {
                            if (isVideo) videoTrackIndex = mx.addTrack(codec.outputFormat)
                            else audioTrackIndex = mx.addTrack(codec.outputFormat)
                            val ready = videoTrackIndex >= 0 && (!enableAudio || audioTrackIndex >= 0)
                            if (ready) {
                                mx.start()
                                muxerStarted = true
                            }
                        }
                    }
                }
                status >= 0 -> {
                    val data = codec.getOutputBuffer(status)
                    if (data != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        synchronized(muxerLock) {
                            val mx = muxer
                            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                            if (muxerStarted && mx != null && trackIdx >= 0) {
                                val prev = if (isVideo) lastVideoPtsUs else lastAudioPtsUs
                                if (info.presentationTimeUs <= prev) {
                                    info.presentationTimeUs = prev + 1L
                                }
                                if (isVideo) lastVideoPtsUs = info.presentationTimeUs
                                else lastAudioPtsUs = info.presentationTimeUs
                                data.position(info.offset)
                                data.limit(info.offset + info.size)
                                mx.writeSampleData(trackIdx, data, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(status, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            }
        }
    }

    private fun initEgl(outputSurface: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface, surfaceAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initGlResources(width: Int, height: Int) {
        val quadCoords = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val texCoords = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        vertexBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(quadCoords); position(0) }
        texBuffer = ByteBuffer.allocateDirect(texCoords.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(texCoords); position(0) }

        processProgram = buildProgram(VERTEX_SHADER, LOW_LIGHT_PROCESS_FRAGMENT_SHADER)
        blitProgram = buildProgram(BLIT_VERTEX_SHADER, BLIT_FRAGMENT_SHADER)

        GLES20.glGenFramebuffers(2, fboIds, 0)
        GLES20.glGenTextures(2, fboTexIds, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexIds[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun bindQuadAttribs(posLoc: Int, texLoc: Int) {
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        return GLES20.glCreateProgram().also { prog ->
            GLES20.glAttachShader(prog, v)
            GLES20.glAttachShader(prog, f)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        return sh
    }

    private fun createMediaStoreVideoUri(): Uri {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_PRO_$ts")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/ProCamera")
            }
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("MediaStore insert returned null")
    }

    private fun cleanupInternal() {
        runCatching { cameraSurfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { inputSurface?.release() }; inputSurface = null
        runCatching { cameraSurfaceTexture?.release() }; cameraSurfaceTexture = null
        runCatching { audioRecord?.release() }; audioRecord = null
        runCatching { audioEncoder?.stop(); audioEncoder?.release() }; audioEncoder = null
        runCatching { videoEncoder?.stop(); videoEncoder?.release() }; videoEncoder = null
        runCatching { encoderInputSurface?.release() }; encoderInputSurface = null
        runCatching { muxer?.release() }; muxer = null
        runCatching { outputPfd?.close() }; outputPfd = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
        glThread?.quitSafely()
        glThread = null
        glHandler = null
        isRecording.set(false)
        isStopping.set(false)
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            varying vec2 vScreenCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                vScreenCoord = aTexCoord;
            }
        """

        /**
         * Flagship low-light GLSL pipeline:
         * 1. 5-tap edge-preserving bilateral spatial denoise (stronger in shadows, preserves skin/hair edges)
         * 2. Motion-aware adaptive temporal noise reduction against previous FBO frame (prevents ghosting)
         * 3. Adaptive shadow lift gated to dark pixels + soft-knee highlight protection
         * 4. Edge-gated adaptive sharpening (avoids amplifying flat shadow noise)
         */
        private const val LOW_LIGHT_PROCESS_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_IMAGE_EXTERNAL : require
            precision mediump float;
            uniform samplerExternalOES uCurTex;
            uniform sampler2D uPrevTex;
            uniform vec2 uTexelSize;
            uniform float uHasPrev;
            uniform float uLowLightBoost;
            varying vec2 vTexCoord;
            varying vec2 vScreenCoord;

            float luma(vec3 c) {
                return dot(c, vec3(0.299, 0.587, 0.114));
            }

            void main() {
                vec3 center = texture2D(uCurTex, vTexCoord).rgb;
                float cL = luma(center);

                // 1. Edge-preserving spatial bilateral filter (5-tap cross)
                vec3 n1 = texture2D(uCurTex, vTexCoord + vec2(uTexelSize.x, 0.0)).rgb;
                vec3 n2 = texture2D(uCurTex, vTexCoord - vec2(uTexelSize.x, 0.0)).rgb;
                vec3 n3 = texture2D(uCurTex, vTexCoord + vec2(0.0, uTexelSize.y)).rgb;
                vec3 n4 = texture2D(uCurTex, vTexCoord - vec2(0.0, uTexelSize.y)).rgb;

                float sigma = mix(0.085, 0.032, smoothstep(0.06, 0.45, cL));
                float w1 = exp(-pow(luma(n1) - cL, 2.0) / (2.0 * sigma * sigma));
                float w2 = exp(-pow(luma(n2) - cL, 2.0) / (2.0 * sigma * sigma));
                float w3 = exp(-pow(luma(n3) - cL, 2.0) / (2.0 * sigma * sigma));
                float w4 = exp(-pow(luma(n4) - cL, 2.0) / (2.0 * sigma * sigma));

                float wSum = 1.0 + w1 + w2 + w3 + w4;
                vec3 denoised = (center + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / wSum;

                // 2. Motion-aware adaptive temporal noise reduction
                vec3 temporal = denoised;
                if (uHasPrev > 0.5) {
                    vec3 prev = texture2D(uPrevTex, vScreenCoord).rgb;
                    float diff = abs(luma(denoised) - luma(prev));
                    float motionAlpha = clamp((diff - 0.012) * 16.0, mix(0.32, 0.58, smoothstep(0.05, 0.40, cL)), 1.0);
                    temporal = mix(prev, denoised, motionAlpha);
                }

                // 3. Adaptive shadow lift (dark scenes only) + soft-knee highlight protection
                float tL = luma(temporal);
                float darkWeight = 1.0 - smoothstep(0.04, 0.36, tL);
                float shadowGain = 1.0 + darkWeight * uLowLightBoost * 0.42;
                vec3 lifted = temporal * shadowGain;
                // Reinhard soft-knee shoulder above 0.72 preserves bright lamps & highlights
                vec3 protectedRgb = lifted / (vec3(1.0) + max(lifted - vec3(0.72), vec3(0.0)) * 0.65);

                // 4. Edge-gated adaptive sharpening (sharpens genuine texture, never flat shadow noise)
                vec3 highPass = center - denoised;
                float edgeMag = length(highPass);
                float sharpAmt = smoothstep(0.025, 0.14, edgeMag) * 0.42;
                vec3 result = clamp(protectedRgb + highPass * sharpAmt, 0.0, 1.0);

                gl_FragColor = vec4(result, 1.0);
            }
        """

        private const val BLIT_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val BLIT_FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTex, vTexCoord);
            }
        """
    }
}

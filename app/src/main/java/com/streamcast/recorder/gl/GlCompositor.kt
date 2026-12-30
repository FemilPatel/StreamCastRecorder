package com.streamcast.recorder.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.streamcast.recorder.model.FrameConfig
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.ScaleMode
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.util.BannerBitmapRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max

class GlCompositor(
    private val context: Context,
    private val layoutConfig: StreamLayoutConfig,
    encoderInputSurface: Surface
) {
    private val outputW = layoutConfig.outputWidth()
    private val outputH = layoutConfig.outputHeight()

    private val eglCore = EglCore()
    private val eglSurface: EGLSurface = eglCore.createWindowSurface(encoderInputSurface)

    private var program2d = 0
    private var programOes = 0

    private data class BannerTexTimeline(
        val frames: List<Pair<Int, Long>>,
        val totalDurationMs: Long
    )

    private var screenTexId = 0
    private var cameraTexId = 0
    private val bannerTimelines = mutableMapOf<FrameType, BannerTexTimeline>()

    val screenSurfaceTexture: SurfaceTexture
    var cameraSurfaceTexture: SurfaceTexture
        private set
    val screenSurface: Surface
    var cameraSurface: Surface
        private set

    private val glHandler: Handler?

    private val screenMatrix = FloatArray(16)
    private val cameraMatrix = FloatArray(16)
    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val workMatrix = FloatArray(16)
    private val userTexMat = FloatArray(16)

    @Volatile
    var screenSourceWidth: Int = outputW

    @Volatile
    var screenSourceHeight: Int = outputH

    @Volatile
    var cameraSourceWidth: Int = 1280

    @Volatile
    var cameraSourceHeight: Int = 720

    @Volatile
    var cameraSensorOrientation: Int = 270

    @Volatile
    var displayRotationDeg: Int = 0

    @Volatile
    var hasCameraFrame: Boolean = false

    @Volatile
    var hasScreenFrame: Boolean = false

    @Volatile
    var lastCameraTextureUpdateMs: Long = 0L

    private var lastCameraTextureTs: Long = 0L
    private val screenPendingCount = AtomicInteger(0)
    private val cameraPendingCount = AtomicInteger(0)
    private var loggedCameraMatrixOnce = false

    private val quadCoords = floatArrayOf(
        -1f, 1f,   // top-left
        -1f, -1f,  // bottom-left
        1f, 1f,    // top-right
        1f, -1f    // bottom-right
    )

    // Standard GL texture coords (bottom-left = 0,0) for SurfaceTexture.getTransformMatrix
    private val oesTexCoords = floatArrayOf(
        0f, 1f,
        0f, 0f,
        1f, 1f,
        1f, 0f
    )

    // Top-left = 0,0 for Bitmap uploaded via GLUtils.texImage2D
    private val bitmapTexCoords = floatArrayOf(
        0f, 0f,
        0f, 1f,
        1f, 0f,
        1f, 1f
    )

    private val vertexBuffer: FloatBuffer = createFloatBuffer(quadCoords)
    private val oesTexBuffer: FloatBuffer = createFloatBuffer(oesTexCoords)
    private val bitmapTexBuffer: FloatBuffer = createFloatBuffer(bitmapTexCoords)

    init {
        eglCore.makeCurrent(eglSurface)
        Matrix.setIdentityM(screenMatrix, 0)
        Matrix.setIdentityM(cameraMatrix, 0)

        program2d = createProgram(VERTEX_SHADER, FRAGMENT_SHADER_2D)
        programOes = createProgram(VERTEX_SHADER, FRAGMENT_SHADER_OES)

        screenTexId = createExternalTexture()
        cameraTexId = createExternalTexture()

        val glLooper = Looper.myLooper()
        val listenerHandler = if (glLooper != null) Handler(glLooper) else null
        glHandler = listenerHandler

        screenSurfaceTexture = SurfaceTexture(screenTexId).apply {
            setDefaultBufferSize(outputW, outputH)
            setOnFrameAvailableListener({ screenPendingCount.incrementAndGet() }, listenerHandler)
        }
        cameraSurfaceTexture = createCameraSurfaceTexture(cameraTexId, 1280, 720)

        screenSurface = Surface(screenSurfaceTexture)
        cameraSurface = Surface(cameraSurfaceTexture)

        uploadBannerTextures()
    }

    private fun uploadBannerTextures() {
        listOf(FrameType.BANNER_1, FrameType.BANNER_2).forEach { type ->
            val frame = layoutConfig.frames[type]
            val banner = layoutConfig.banners[type]
            if (frame != null && frame.visible && banner != null) {
                val pxW = max(64, (frame.rect.width * outputW).toInt())
                val pxH = max(64, (frame.rect.height * outputH).toInt())
                val rendered = BannerBitmapRenderer.renderBannerFrames(context, banner, pxW, pxH)
                var cumMs = 0L
                val uploaded = rendered.map { bf ->
                    val texId = uploadBitmapTexture(bf.bitmap)
                    bf.bitmap.recycle()
                    cumMs += bf.delayMs.coerceAtLeast(0)
                    texId to cumMs
                }
                bannerTimelines[type] = BannerTexTimeline(uploaded, cumMs)
            }
        }
    }

    private fun createCameraSurfaceTexture(texId: Int, w: Int, h: Int): SurfaceTexture {
        return SurfaceTexture(texId).apply {
            setDefaultBufferSize(w, h)
            setOnFrameAvailableListener({ cameraPendingCount.incrementAndGet() }, glHandler)
        }
    }

    /**
     * Must be called on the GL render thread when reopening a stalled Camera2 session
     * so the new CameraCaptureSession gets a clean BufferQueue producer connection.
     */
    fun recreateCameraSurface(width: Int, height: Int): Pair<SurfaceTexture, Surface> {
        eglCore.makeCurrent(eglSurface)
        hasCameraFrame = false
        runCatching { cameraSurfaceTexture.setOnFrameAvailableListener(null) }
        runCatching { cameraSurface.release() }
        runCatching { cameraSurfaceTexture.release() }
        if (cameraTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
        }
        cameraTexId = createExternalTexture()
        cameraPendingCount.set(0)
        lastCameraTextureTs = 0L
        val st = createCameraSurfaceTexture(cameraTexId, width.coerceAtLeast(320), height.coerceAtLeast(240))
        val surf = Surface(st)
        cameraSurfaceTexture = st
        cameraSurface = surf
        return st to surf
    }

    fun updateAvailableTextures() {
        eglCore.makeCurrent(eglSurface)
        consumePendingFrames()
    }

    private fun consumePendingFrames() {
        var screenCount = screenPendingCount.getAndSet(0)
        if (screenCount > 0) {
            runCatching {
                while (screenCount-- > 0) {
                    screenSurfaceTexture.updateTexImage()
                }
                screenSurfaceTexture.getTransformMatrix(screenMatrix)
                hasScreenFrame = true
            }.onFailure {
                Log.w(TAG, "screenSurfaceTexture updateTexImage failed", it)
            }
        }
        var cameraCount = cameraPendingCount.getAndSet(0)
        if (cameraCount > 0) {
            runCatching {
                while (cameraCount-- > 0) {
                    cameraSurfaceTexture.updateTexImage()
                }
                cameraSurfaceTexture.getTransformMatrix(cameraMatrix)
                hasCameraFrame = true
                val ts = cameraSurfaceTexture.timestamp
                if (ts != 0L && ts != lastCameraTextureTs) {
                    lastCameraTextureTs = ts
                }
                lastCameraTextureUpdateMs = SystemClock.elapsedRealtime()
                if (!loggedCameraMatrixOnce) {
                    loggedCameraMatrixOnce = true
                    Log.i(
                        TAG,
                        "Camera first frame matrix=[${cameraMatrix.take(8).joinToString(",") { "%.2f".format(it) }}], " +
                            "sensor=$cameraSensorOrientation, displayDeg=$displayRotationDeg, src=${cameraSourceWidth}x$cameraSourceHeight"
                    )
                }
            }.onFailure {
                Log.w(TAG, "cameraSurfaceTexture updateTexImage failed", it)
            }
        }
    }

    fun renderFrame(presentationTimeNs: Long) {
        eglCore.makeCurrent(eglSurface)
        consumePendingFrames()

        val bg = layoutConfig.canvasBgColor
        GLES20.glViewport(0, 0, outputW, outputH)
        GLES20.glClearColor(
            Color.red(bg) / 255f,
            Color.green(bg) / 255f,
            Color.blue(bg) / 255f,
            1f
        )
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        val ordered = layoutConfig.sortedVisibleFrames()
        for (frame in ordered) {
            when (frame.type) {
                FrameType.SCREEN -> {
                    if (hasScreenFrame) {
                        drawExternalFrame(
                            texId = screenTexId,
                            baseMatrix = screenMatrix,
                            frame = frame,
                            srcW = screenSourceWidth,
                            srcH = screenSourceHeight,
                            rotationDeg = 0,
                            rotSwapped = false,
                            mirror = false
                        )
                    }
                }

                FrameType.CAMERA -> {
                    if (hasCameraFrame) {
                        val (camRotDeg, camSwapped) = computeEffectiveCameraRotation()
                        drawExternalFrame(
                            texId = cameraTexId,
                            baseMatrix = cameraMatrix,
                            frame = frame,
                            srcW = cameraSourceWidth,
                            srcH = cameraSourceHeight,
                            rotationDeg = camRotDeg,
                            rotSwapped = camSwapped,
                            mirror = layoutConfig.mirrorFrontCamera
                        )
                    }
                }

                FrameType.BANNER_1, FrameType.BANNER_2 -> {
                    bannerTimelines[frame.type]?.let { timeline ->
                        drawBannerFrame(timeline, frame, presentationTimeNs)
                    }
                }
            }
        }

        eglCore.setPresentationTime(eglSurface, presentationTimeNs)
        eglCore.swapBuffers(eglSurface)
    }

    /**
     * Handles both AOSP SurfaceTexture (Y-flip only, buffer in sensor orientation)
     * and OEM Camera HALs that bake sensor orientation into SurfaceTexture.getTransformMatrix().
     */
    private fun computeEffectiveCameraRotation(): Pair<Int, Boolean> {
        val baseHas90or270 = abs(cameraMatrix[0]) < 0.25f && abs(cameraMatrix[1]) > 0.5f
        return computeCameraRotationAndSwap(
            baseHas90or270 = baseHas90or270,
            sensorOrientation = cameraSensorOrientation,
            displayRotationDeg = displayRotationDeg
        )
    }

    private fun drawExternalFrame(
        texId: Int,
        baseMatrix: FloatArray,
        frame: FrameConfig,
        srcW: Int,
        srcH: Int,
        rotationDeg: Int,
        rotSwapped: Boolean,
        mirror: Boolean
    ) {
        val dstPxW = frame.rect.width * outputW
        val dstPxH = frame.rect.height * outputH
        val effSrcW = if (rotSwapped) srcH.toFloat() else srcW.toFloat()
        val effSrcH = if (rotSwapped) srcW.toFloat() else srcH.toFloat()

        val srcAspect = effSrcW / effSrcH.coerceAtLeast(1f)
        val dstAspect = dstPxW / dstPxH.coerceAtLeast(1f)

        var quadX = frame.rect.x
        var quadY = frame.rect.y
        var quadW = frame.rect.width
        var quadH = frame.rect.height

        var cropScaleU = 1f
        var cropScaleV = 1f

        if (frame.scaleMode == ScaleMode.FIT) {
            if (srcAspect > dstAspect) {
                val fittedH = quadW * (outputW / outputH.toFloat()) / srcAspect
                val delta = (quadH - fittedH) / 2f
                quadY += delta
                quadH = fittedH
            } else {
                val fittedW = quadH * (outputH / outputW.toFloat()) * srcAspect
                val delta = (quadW - fittedW) / 2f
                quadX += delta
                quadW = fittedW
            }
        } else {
            if (srcAspect > dstAspect) {
                cropScaleU = dstAspect / srcAspect
            } else {
                cropScaleV = srcAspect / dstAspect
            }
        }

        updateQuadBuffer(quadX, quadY, quadW, quadH)

        // Build texture transform around (0.5, 0.5) before applying SurfaceTexture's baseMatrix
        Matrix.setIdentityM(userTexMat, 0)
        Matrix.translateM(userTexMat, 0, 0.5f, 0.5f, 0f)
        if (rotationDeg != 0) {
            Matrix.rotateM(userTexMat, 0, rotationDeg.toFloat(), 0f, 0f, 1f)
        }
        if (mirror) {
            Matrix.scaleM(userTexMat, 0, -1f, 1f, 1f)
        }
        Matrix.scaleM(userTexMat, 0, cropScaleU, cropScaleV, 1f)
        Matrix.translateM(userTexMat, 0, -0.5f, -0.5f, 0f)

        Matrix.multiplyMM(workMatrix, 0, baseMatrix, 0, userTexMat, 0)

        GLES20.glUseProgram(programOes)
        val posHandle = GLES20.glGetAttribLocation(programOes, "aPosition")
        val texHandle = GLES20.glGetAttribLocation(programOes, "aTexCoord")
        val matHandle = GLES20.glGetUniformLocation(programOes, "uTexMatrix")
        val samplerHandle = GLES20.glGetUniformLocation(programOes, "uTexture")

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(texHandle)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, oesTexBuffer)

        GLES20.glUniformMatrix4fv(matHandle, 1, false, workMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(samplerHandle, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(texHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun drawBannerFrame(
        timeline: BannerTexTimeline,
        frame: FrameConfig,
        presentationTimeNs: Long
    ) {
        if (timeline.frames.isEmpty()) return
        val texId = if (timeline.frames.size == 1 || timeline.totalDurationMs <= 0L) {
            timeline.frames[0].first
        } else {
            val loopMs = (presentationTimeNs / 1_000_000L) % timeline.totalDurationMs
            timeline.frames.firstOrNull { loopMs < it.second }?.first ?: timeline.frames[0].first
        }
        updateQuadBuffer(frame.rect.x, frame.rect.y, frame.rect.width, frame.rect.height)

        GLES20.glUseProgram(program2d)
        val posHandle = GLES20.glGetAttribLocation(program2d, "aPosition")
        val texHandle = GLES20.glGetAttribLocation(program2d, "aTexCoord")
        val matHandle = GLES20.glGetUniformLocation(program2d, "uTexMatrix")
        val samplerHandle = GLES20.glGetUniformLocation(program2d, "uTexture")

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)

        GLES20.glEnableVertexAttribArray(texHandle)
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, bitmapTexBuffer)

        GLES20.glUniformMatrix4fv(matHandle, 1, false, identityMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(samplerHandle, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(texHandle)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun updateQuadBuffer(x: Float, y: Float, w: Float, h: Float) {
        val left = x * 2f - 1f
        val right = (x + w) * 2f - 1f
        val top = 1f - y * 2f
        val bottom = 1f - (y + h) * 2f

        quadCoords[0] = left; quadCoords[1] = top
        quadCoords[2] = left; quadCoords[3] = bottom
        quadCoords[4] = right; quadCoords[5] = top
        quadCoords[6] = right; quadCoords[7] = bottom

        vertexBuffer.position(0)
        vertexBuffer.put(quadCoords)
        vertexBuffer.position(0)
    }

    fun release() {
        runCatching { screenSurfaceTexture.setOnFrameAvailableListener(null) }
        runCatching { cameraSurfaceTexture.setOnFrameAvailableListener(null) }
        runCatching { screenSurface.release() }
        runCatching { cameraSurface.release() }
        runCatching { screenSurfaceTexture.release() }
        runCatching { cameraSurfaceTexture.release() }

        val ids = mutableListOf(screenTexId, cameraTexId)
        bannerTimelines.values.forEach { timeline ->
            timeline.frames.forEach { (texId, _) -> ids.add(texId) }
        }
        bannerTimelines.clear()
        if (ids.isNotEmpty()) {
            GLES20.glDeleteTextures(ids.size, ids.toIntArray(), 0)
        }
        if (program2d != 0) GLES20.glDeleteProgram(program2d)
        if (programOes != 0) GLES20.glDeleteProgram(programOes)

        eglCore.releaseSurface(eglSurface)
        eglCore.release()
    }

    private fun createExternalTexture(): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        return tex[0]
    }

    private fun uploadBitmapTexture(bitmap: Bitmap): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        return tex[0]
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        check(linkStatus[0] == GLES20.GL_TRUE) {
            "Could not link GL program: ${GLES20.glGetProgramInfoLog(program)}"
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == GLES20.GL_TRUE) {
            "Could not compile shader: ${GLES20.glGetShaderInfoLog(shader)}"
        }
        return shader
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    companion object {
        private const val TAG = "GlCompositor"

        internal fun computeCameraRotationAndSwap(
            baseHas90or270: Boolean,
            sensorOrientation: Int,
            displayRotationDeg: Int
        ): Pair<Int, Boolean> {
            val dispDeg = ((displayRotationDeg % 360) + 360) % 360
            return if (baseHas90or270) {
                val extraRot = (360 - dispDeg) % 360
                val isPortraitDisplay = (dispDeg == 0 || dispDeg == 180)
                extraRot to isPortraitDisplay
            } else {
                val extraRot = (((sensorOrientation + dispDeg) % 360) + 360) % 360
                val swapped = (extraRot == 90 || extraRot == 270)
                extraRot to swapped
            }
        }

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER_2D = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val FRAGMENT_SHADER_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}

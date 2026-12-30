package com.streamcast.recorder.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

class FrontCameraController(
    context: Context,
    initialSurfaceTexture: SurfaceTexture,
    initialSurface: Surface,
    private val targetFps: Int,
    private val requestFreshSurface: (width: Int, height: Int, callback: (SurfaceTexture, Surface) -> Unit) -> Unit,
    private val onConfigured: (width: Int, height: Int, sensorOrientation: Int) -> Unit,
    private val onSessionActive: () -> Unit = {},
    private val onStatusChanged: (String) -> Unit = {}
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var targetSurfaceTexture: SurfaceTexture = initialSurfaceTexture

    @Volatile
    private var targetSurface: Surface = initialSurface

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270

    @Volatile
    private var isStopped = false

    @Volatile
    private var isReopening = false

    @Volatile
    private var lastCaptureTimeMs = 0L

    @Volatile
    private var sessionOpenedTimeMs = 0L

    private var reconnectAttempts = 0
    private var consecutiveFailures = 0
    private var chosenSize = Size(1280, 720)
    private var bestFpsRange: Range<Int>? = null
    private var supportsContinuousAf = false
    private var frontCameraId: String? = null
    private var notifiedSessionActive = false
    private var availabilityRegistered = false

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (!isStopped && cameraId == frontCameraId && cameraDevice == null && !isReopening) {
                Log.i(TAG, "Front camera became available; reopening")
                scheduleReconnect(immediate = true, recreateSurface = true)
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val wasRecovering = reconnectAttempts > 0 || consecutiveFailures > 0
            lastCaptureTimeMs = SystemClock.elapsedRealtime()
            reconnectAttempts = 0
            consecutiveFailures = 0
            if (wasRecovering) {
                onStatusChanged("Active")
            }
            if (!notifiedSessionActive) {
                notifiedSessionActive = true
                onStatusChanged("Active")
                onSessionActive()
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            if (++consecutiveFailures >= 15) {
                Log.w(TAG, "Repeated capture failures ($consecutiveFailures); recovering camera")
                onStatusChanged("Recovering...")
                scheduleReconnect(recreateSurface = true)
            }
        }

        override fun onCaptureBufferLost(
            session: CameraCaptureSession,
            request: CaptureRequest,
            target: Surface,
            frameNumber: Long
        ) {
            if (++consecutiveFailures >= 20) {
                Log.w(TAG, "Repeated buffer loss ($consecutiveFailures); recovering camera")
                onStatusChanged("Recovering...")
                scheduleReconnect(recreateSurface = true)
            }
        }
    }

    fun start() {
        isStopped = false
        reconnectAttempts = 0
        consecutiveFailures = 0
        notifiedSessionActive = false
        thread = HandlerThread("FrontCameraThread").apply { start() }
        handler = Handler(thread!!.looper)

        val id = findFrontCameraId()
        frontCameraId = id
        if (id == null) {
            Log.w(TAG, "No front camera found on device")
            onStatusChanged("No front camera")
            onSessionActive()
            return
        }

        runCatching {
            val characteristics = cameraManager.getCameraCharacteristics(id)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val outputSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            chosenSize = chooseOptimalSize(outputSizes)
            targetSurfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)

            val fpsRanges =
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            bestFpsRange = chooseFpsRange(fpsRanges, targetFps)
            val afModes =
                characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            supportsContinuousAf =
                afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

            cameraManager.registerAvailabilityCallback(availabilityCallback, handler)
            availabilityRegistered = true

            openCameraInternal()
        }.onFailure { err ->
            Log.e(TAG, "Failed to initialize front camera", err)
            onStatusChanged("Init failed")
            onSessionActive()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        if (isStopped) return
        val id = frontCameraId ?: return
        val camHandler = handler ?: return

        runCatching {
            targetSurfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
            cameraManager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (isStopped) {
                            runCatching { camera.close() }
                            return
                        }
                        isReopening = false
                        cameraDevice = camera
                        createSession(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Front camera disconnected; scheduling reconnect")
                        onStatusChanged("Reconnecting...")
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                            captureSession = null
                        }
                        scheduleReconnect(recreateSurface = true)
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Front camera error=$error; scheduling reconnect")
                        val reason = if (error == ERROR_CAMERA_DISABLED) "Paused by OS" else "Reconnecting..."
                        onStatusChanged(reason)
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                            captureSession = null
                        }
                        scheduleReconnect(recreateSurface = true)
                    }
                },
                camHandler
            )
        }.onFailure { err ->
            Log.e(TAG, "openCameraInternal failed", err)
            onStatusChanged("Waiting for camera...")
            isReopening = false
            scheduleReconnect(recreateSurface = true)
        }
    }

    private fun createSession(camera: CameraDevice) {
        val camHandler = handler ?: return
        val surface = targetSurface
        if (!surface.isValid) {
            scheduleReconnect(recreateSurface = true)
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isStopped) {
                            runCatching { session.close() }
                            return
                        }
                        runCatching {
                            captureSession = session
                            sessionOpenedTimeMs = SystemClock.elapsedRealtime()
                            lastCaptureTimeMs = sessionOpenedTimeMs

                            val request =
                                camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                    addTarget(surface)
                                    set(
                                        CaptureRequest.CONTROL_MODE,
                                        CaptureRequest.CONTROL_MODE_AUTO
                                    )
                                    if (supportsContinuousAf) {
                                        set(
                                            CaptureRequest.CONTROL_AF_MODE,
                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                        )
                                    }
                                    bestFpsRange?.let {
                                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                                    }
                                }
                            session.setRepeatingRequest(request.build(), captureCallback, camHandler)
                            onConfigured(chosenSize.width, chosenSize.height, sensorOrientation)
                            onStatusChanged("Active")
                            if (!notifiedSessionActive) {
                                notifiedSessionActive = true
                                onSessionActive()
                            }
                        }.onFailure { err ->
                            Log.e(TAG, "Error starting repeating camera request", err)
                            scheduleReconnect(recreateSurface = true)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Front camera capture session configuration failed")
                        onStatusChanged("Reconnecting...")
                        scheduleReconnect(recreateSurface = true)
                    }

                    override fun onClosed(session: CameraCaptureSession) {
                        if (captureSession === session) {
                            captureSession = null
                        }
                    }
                },
                camHandler
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed to create camera capture session", err)
            scheduleReconnect(recreateSurface = true)
        }
    }

    /**
     * Checks BOTH Camera2 capture completions AND actual GL SurfaceTexture timestamp updates.
     * Even if Camera2 keeps firing onCaptureCompleted with a stale BufferQueue, a frozen
     * texture feed (> 2.5s without a new frame timestamp) triggers a fresh Surface + reopen.
     */
    fun checkHealthAndRecoverIfStalled(lastTextureFrameMs: Long, hasAnyTextureFrame: Boolean) {
        if (isStopped || frontCameraId == null || isReopening) return
        val now = SystemClock.elapsedRealtime()
        if (cameraDevice == null || captureSession == null) {
            if (sessionOpenedTimeMs == 0L || now - sessionOpenedTimeMs > 2500L) {
                scheduleReconnect(recreateSurface = true)
            }
            return
        }
        val captureStalled = lastCaptureTimeMs > 0L && now - lastCaptureTimeMs > 3000L
        val textureStalled = hasAnyTextureFrame &&
            lastTextureFrameMs > 0L &&
            sessionOpenedTimeMs > 0L &&
            now - sessionOpenedTimeMs > 3000L &&
            now - lastTextureFrameMs > 2500L

        if (captureStalled || textureStalled) {
            Log.w(
                TAG,
                "Front camera stalled (captureDelta=${now - lastCaptureTimeMs}ms, texDelta=${now - lastTextureFrameMs}ms); reopening with fresh Surface"
            )
            onStatusChanged("Recovering...")
            scheduleReconnect(recreateSurface = true)
        }
    }

    private fun scheduleReconnect(immediate: Boolean = false, recreateSurface: Boolean = false) {
        if (isStopped || isReopening) return
        isReopening = true
        reconnectAttempts++
        if (!notifiedSessionActive && reconnectAttempts >= 2) {
            notifiedSessionActive = true
            onSessionActive()
        }
        val delayMs = if (immediate) 200L else (700L * reconnectAttempts.coerceAtMost(5)).coerceAtMost(3500L)
        val camHandler = handler ?: return
        camHandler.postDelayed({
            if (isStopped) {
                isReopening = false
                return@postDelayed
            }
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null

            if (recreateSurface) {
                requestFreshSurface(chosenSize.width, chosenSize.height) { newSt, newSurf ->
                    handler?.post {
                        if (isStopped) {
                            isReopening = false
                            return@post
                        }
                        targetSurfaceTexture = newSt
                        targetSurface = newSurf
                        openCameraInternal()
                    }
                }
            } else {
                openCameraInternal()
            }
        }, delayMs)
    }

    fun stop() {
        isStopped = true
        isReopening = false
        if (availabilityRegistered) {
            runCatching { cameraManager.unregisterAvailabilityCallback(availabilityCallback) }
            availabilityRegistered = false
        }
        runCatching { handler?.removeCallbacksAndMessages(null) }
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }

    private fun findFrontCameraId(): String? {
        return runCatching {
            cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }
        }.getOrNull()
    }

    private fun chooseOptimalSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        val candidates = sizes.filter { it.width <= 1280 && it.height <= 960 }
        val pool = if (candidates.isNotEmpty()) candidates.toTypedArray() else sizes
        return pool.minByOrNull { abs(it.width * it.height - 1280 * 720) } ?: Size(1280, 720)
    }

    private fun chooseFpsRange(ranges: Array<Range<Int>>?, target: Int): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        return ranges.filter { it.upper >= target }
            .minByOrNull { abs(it.upper - target) + if (it.lower < it.upper) 0 else 5 }
            ?: ranges.maxByOrNull { it.upper }
    }

    companion object {
        private const val TAG = "FrontCameraController"
    }
}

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
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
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
    private enum class CamState {
        IDLE,
        OPENING,
        ACTIVE,
        RECONNECT_WAIT,
        STOPPED
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var targetSurfaceTexture: SurfaceTexture = initialSurfaceTexture

    @Volatile
    private var targetSurface: Surface = initialSurface

    @Volatile
    private var state: CamState = CamState.IDLE

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270

    @Volatile
    private var lastCaptureTimeMs = 0L

    @Volatile
    private var stateChangedTimeMs = 0L

    @Volatile
    private var lastHealthRecoveryPostMs = 0L

    @Volatile
    private var surfaceBoundToSession = false

    @Volatile
    private var openEpoch = 0L

    @Volatile
    private var closingCamera: CameraDevice? = null

    @Volatile
    private var onClosedAction: (() -> Unit)? = null

    @Volatile
    private var stopCloseLatch: CountDownLatch? = null

    @Volatile
    private var reconnectAttempts = 0
    private var consecutiveFailures = 0
    private var chosenSize = Size(640, 480)
    private var bestFpsRange: Range<Int>? = null
    private var supportsContinuousAf = false
    private var frontCameraId: String? = null
    private var notifiedSessionActive = false
    private var availabilityRegistered = false

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            // Only wake up from RECONNECT_WAIT, preserving pendingRecreateSurface and avoiding rapid tight loops
            if (state == CamState.RECONNECT_WAIT && cameraId == frontCameraId) {
                val sinceStateMs = SystemClock.elapsedRealtime() - stateChangedTimeMs
                if (sinceStateMs >= 450L) {
                    Log.i(TAG, "Front camera became available while waiting; reopening")
                    scheduleReconnect(immediate = true, recreateSurface = false)
                }
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (state == CamState.STOPPED) return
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
            if (state != CamState.ACTIVE) return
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
            if (state != CamState.ACTIVE) return
            if (++consecutiveFailures >= 20) {
                Log.w(TAG, "Repeated buffer loss ($consecutiveFailures); recovering camera")
                onStatusChanged("Recovering...")
                scheduleReconnect(recreateSurface = true)
            }
        }
    }

    fun start() {
        state = CamState.IDLE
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
        if (state == CamState.STOPPED) return
        val id = frontCameraId ?: return
        val camHandler = handler ?: return

        state = CamState.OPENING
        stateChangedTimeMs = SystemClock.elapsedRealtime()
        val epoch = ++openEpoch

        runCatching {
            targetSurfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
            cameraManager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (state == CamState.STOPPED || epoch != openEpoch) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        createSession(camera, epoch)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Front camera disconnected (epoch=$epoch)")
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                            captureSession = null
                        }
                        if (state != CamState.STOPPED && epoch == openEpoch) {
                            onStatusChanged("Reconnecting...")
                            scheduleReconnect(recreateSurface = true)
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Front camera error=$error (epoch=$epoch)")
                        runCatching { camera.close() }
                        if (cameraDevice === camera) {
                            cameraDevice = null
                            captureSession = null
                        }
                        if (state != CamState.STOPPED && epoch == openEpoch) {
                            val reason = if (error == ERROR_CAMERA_DISABLED) "Paused by OS" else "Reconnecting..."
                            onStatusChanged(reason)
                            scheduleReconnect(recreateSurface = true)
                        }
                    }

                    override fun onClosed(camera: CameraDevice) {
                        if (closingCamera === camera) {
                            closingCamera = null
                            stopCloseLatch?.countDown()
                            val action = onClosedAction
                            onClosedAction = null
                            if (action != null && state != CamState.STOPPED) {
                                camHandler.removeCallbacks(closeWaitTimeoutRunnable)
                                action()
                            }
                        }
                    }
                },
                camHandler
            )
        }.onFailure { err ->
            Log.e(TAG, "openCameraInternal failed", err)
            if (state != CamState.STOPPED && epoch == openEpoch) {
                onStatusChanged("Waiting for camera...")
                scheduleReconnect(recreateSurface = surfaceBoundToSession)
            }
        }
    }

    private fun createSession(camera: CameraDevice, epoch: Long) {
        val camHandler = handler ?: return
        val surface = targetSurface
        if (!surface.isValid) {
            scheduleReconnect(recreateSurface = true)
            return
        }
        surfaceBoundToSession = true
        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (state == CamState.STOPPED || epoch != openEpoch) {
                    runCatching { session.close() }
                    return
                }
                runCatching {
                    captureSession = session
                    state = CamState.ACTIVE
                    stateChangedTimeMs = SystemClock.elapsedRealtime()
                    lastCaptureTimeMs = stateChangedTimeMs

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
                }.onFailure { err ->
                    Log.e(TAG, "Error starting repeating camera request", err)
                    scheduleReconnect(recreateSurface = true)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Front camera capture session configuration failed")
                if (state != CamState.STOPPED) {
                    onStatusChanged("Reconnecting...")
                    scheduleReconnect(recreateSurface = true)
                }
            }

            override fun onClosed(session: CameraCaptureSession) {
                if (captureSession === session) {
                    captureSession = null
                }
            }
        }

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    Executor { cmd -> camHandler.post(cmd) },
                    sessionCallback
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(
                    listOf(surface),
                    sessionCallback,
                    camHandler
                )
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed to create camera capture session", err)
            scheduleReconnect(recreateSurface = true)
        }
    }

    /**
     * Checks Camera2 health from the GL render loop and dispatches recovery onto FrontCameraThread.
     * Detects stalled capture callbacks, stalled SurfaceTexture timestamps, and hung openings/reconnects.
     */
    fun checkHealthAndRecoverIfStalled(lastTextureFrameMs: Long, hasAnyTextureFrame: Boolean) {
        if (state == CamState.STOPPED || frontCameraId == null) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHealthRecoveryPostMs < 1500L) return

        val needsRecovery = when (state) {
            CamState.OPENING -> stateChangedTimeMs > 0L && now - stateChangedTimeMs > 5000L
            CamState.RECONNECT_WAIT -> stateChangedTimeMs > 0L && now - stateChangedTimeMs > 7000L
            CamState.ACTIVE -> {
                val missingObjects = (cameraDevice == null || captureSession == null)
                val captureStalled = lastCaptureTimeMs > 0L && now - lastCaptureTimeMs > 3000L
                val textureStalled = now - stateChangedTimeMs > 3500L && (
                    (hasAnyTextureFrame && lastTextureFrameMs > 0L && now - lastTextureFrameMs > 3000L) ||
                        (!hasAnyTextureFrame && now - stateChangedTimeMs > 4000L)
                    )
                missingObjects || captureStalled || textureStalled
            }
            CamState.IDLE, CamState.STOPPED -> false
        }

        if (needsRecovery) {
            lastHealthRecoveryPostMs = now
            Log.w(
                TAG,
                "Front camera stall detected (state=$state, captureDelta=${now - lastCaptureTimeMs}ms, texDelta=${now - lastTextureFrameMs}ms); recovering"
            )
            handler?.post {
                if (state == CamState.STOPPED) return@post
                onStatusChanged("Recovering...")
                scheduleReconnect(immediate = true, recreateSurface = true)
            }
        }
    }

    private fun scheduleReconnect(immediate: Boolean = false, recreateSurface: Boolean = false) {
        val camHandler = handler ?: return
        val postReconnect: () -> Unit = {
            if (state != CamState.STOPPED) {
                if (recreateSurface) {
                    pendingRecreateSurface = true
                }
                val alreadyWaiting = (state == CamState.RECONNECT_WAIT && !immediate)
                if (!alreadyWaiting) {
                    state = CamState.RECONNECT_WAIT
                    stateChangedTimeMs = SystemClock.elapsedRealtime()
                    reconnectAttempts++

                    if (!notifiedSessionActive && reconnectAttempts >= 2) {
                        notifiedSessionActive = true
                        onSessionActive()
                    }

                    camHandler.removeCallbacks(reconnectRunnable)
                    val delayMs = if (immediate) {
                        250L
                    } else {
                        (800L * reconnectAttempts.coerceAtMost(5)).coerceAtMost(4000L)
                    }
                    camHandler.postDelayed(reconnectRunnable, delayMs)
                }
            }
        }
        if (android.os.Looper.myLooper() == camHandler.looper) {
            postReconnect()
        } else {
            camHandler.post(postReconnect)
        }
    }

    @Volatile
    private var pendingRecreateSurface = false

    private val closeWaitTimeoutRunnable = Runnable {
        val action = onClosedAction
        onClosedAction = null
        closingCamera = null
        if (action != null && state != CamState.STOPPED) {
            action()
        }
    }

    private val reconnectRunnable = Runnable {
        if (state != CamState.RECONNECT_WAIT) return@Runnable
        val needFreshSurface = pendingRecreateSurface || surfaceBoundToSession
        pendingRecreateSurface = false
        val camHandler = handler ?: return@Runnable

        // Invalidate previous camera callbacks immediately before closing
        openEpoch++
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        val prevCamera = cameraDevice
        cameraDevice = null

        val proceedReopen: () -> Unit = {
            if (state != CamState.STOPPED) {
                if (needFreshSurface) {
                    requestFreshSurface(chosenSize.width, chosenSize.height) { newSt, newSurf ->
                        handler?.post {
                            if (state == CamState.STOPPED) return@post
                            targetSurfaceTexture = newSt
                            targetSurface = newSurf
                            surfaceBoundToSession = false
                            openCameraInternal()
                        }
                    }
                } else {
                    openCameraInternal()
                }
            }
        }

        if (prevCamera != null) {
            closingCamera = prevCamera
            onClosedAction = proceedReopen
            camHandler.removeCallbacks(closeWaitTimeoutRunnable)
            camHandler.postDelayed(closeWaitTimeoutRunnable, 450L)
            runCatching { prevCamera.close() }.onFailure {
                camHandler.removeCallbacks(closeWaitTimeoutRunnable)
                onClosedAction = null
                closingCamera = null
                proceedReopen()
            }
        } else {
            proceedReopen()
        }
    }

    fun stop() {
        state = CamState.STOPPED
        openEpoch++
        onClosedAction = null
        if (availabilityRegistered) {
            runCatching { cameraManager.unregisterAvailabilityCallback(availabilityCallback) }
            availabilityRegistered = false
        }

        val camHandler = handler
        val camThread = thread
        val prevSession = captureSession
        val prevCamera = cameraDevice
        captureSession = null
        cameraDevice = null

        runCatching { camHandler?.removeCallbacksAndMessages(null) }

        if (prevCamera != null) {
            val latch = CountDownLatch(1)
            closingCamera = prevCamera
            stopCloseLatch = latch

            val closeTask = Runnable {
                runCatching { prevSession?.stopRepeating() }
                runCatching { prevSession?.close() }
                runCatching { prevCamera.close() }.onFailure { latch.countDown() }
            }

            if (camHandler != null && Looper.myLooper() != camHandler.looper) {
                if (camHandler.post(closeTask)) {
                    runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
                } else {
                    closeTask.run()
                }
            } else {
                closeTask.run()
            }
            stopCloseLatch = null
            closingCamera = null
        } else {
            runCatching { prevSession?.stopRepeating() }
            runCatching { prevSession?.close() }
        }

        runCatching { camThread?.quitSafely() }
        if (camThread != null && Thread.currentThread() !== camThread) {
            runCatching { camThread.join(250L) }
        }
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
        if (sizes.isEmpty()) return Size(640, 480)
        val candidates = sizes.filter { it.width in 480..1280 && it.height in 360..720 }
        val pool = if (candidates.isNotEmpty()) candidates.toTypedArray() else sizes
        // Prefer ~640x480..960x720 for crisp corner PIP without overloading ISP/game bandwidth
        return pool.minByOrNull { abs(it.width * it.height - 800 * 600) } ?: Size(640, 480)
    }

    private fun chooseFpsRange(ranges: Array<Range<Int>>?, target: Int): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        val cappedTarget = target.coerceAtMost(30)
        val valid = ranges.filter { it.upper >= cappedTarget }
        val pool = if (valid.isNotEmpty()) valid else ranges.toList()
        return pool.minByOrNull { range ->
            val upperPenalty = abs(range.upper - cappedTarget) * 10
            val lowFloorPenalty = if (range.lower < 15) (15 - range.lower) * 4 else 0
            upperPenalty + lowFloorPenalty
        } ?: ranges.maxByOrNull { it.upper }
    }

    companion object {
        private const val TAG = "FrontCameraController"
    }
}

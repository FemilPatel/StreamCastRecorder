package com.streamcast.recorder.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

class FrontCameraController(
    private val context: Context,
    private val targetSurfaceTexture: SurfaceTexture,
    private val targetSurface: Surface,
    private val targetFps: Int,
    private val onConfigured: (width: Int, height: Int, sensorOrientation: Int) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var sensorOrientation = 270
    private var isStopped = false

    @SuppressLint("MissingPermission")
    fun start() {
        isStopped = false
        thread = HandlerThread("FrontCameraThread").apply { start() }
        handler = Handler(thread!!.looper)

        runCatching {
            val frontCameraId = findFrontCameraId()
            if (frontCameraId == null) {
                Log.w(TAG, "No front camera found on device")
                return
            }

            val characteristics = cameraManager.getCameraCharacteristics(frontCameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val outputSizes = streamMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val chosen = chooseOptimalSize(outputSizes)
            targetSurfaceTexture.setDefaultBufferSize(chosen.width, chosen.height)

            val fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val bestFpsRange = chooseFpsRange(fpsRanges, targetFps)
            val afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
            val supportsContinuousAf = afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

            cameraManager.openCamera(
                frontCameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (isStopped) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createSession(camera, chosen, bestFpsRange, supportsContinuousAf)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Front camera error: $error")
                        camera.close()
                        cameraDevice = null
                    }
                },
                handler
            )
        }.onFailure { err ->
            Log.e(TAG, "Failed to open front camera", err)
        }
    }

    private fun createSession(
        camera: CameraDevice,
        size: Size,
        fpsRange: Range<Int>?,
        supportsContinuousAf: Boolean
    ) {
        runCatching {
            @Suppress("DEPRECATION")
            camera.createCaptureSession(
                listOf(targetSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isStopped) {
                            session.close()
                            return
                        }
                        runCatching {
                            captureSession = session
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(targetSurface)
                                if (supportsContinuousAf) {
                                    set(
                                        CaptureRequest.CONTROL_AF_MODE,
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                    )
                                }
                                if (fpsRange != null) {
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                }
                            }
                            session.setRepeatingRequest(request.build(), null, handler)
                            onConfigured(size.width, size.height, sensorOrientation)
                        }.onFailure { err ->
                            Log.e(TAG, "Error configuring front camera callback", err)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Front camera capture session configuration failed")
                    }
                },
                handler
            )
        }.onFailure {
            Log.e(TAG, "Failed to create camera capture session", it)
        }
    }

    fun stop() {
        isStopped = true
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
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT) {
                return id
            }
        }
        return null
    }

    private fun chooseOptimalSize(sizes: Array<Size>): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        // Prefer ~720p or 480p so facecam stays crisp without thermal throttling or lag
        val candidates = sizes.filter { it.width <= 1280 && it.height <= 960 }
        val pool = if (candidates.isNotEmpty()) candidates.toTypedArray() else sizes
        return pool.minByOrNull {
            val areaDiff = abs(it.width * it.height - 1280 * 720)
            areaDiff
        } ?: Size(1280, 720)
    }

    private fun chooseFpsRange(ranges: Array<Range<Int>>?, target: Int): Range<Int>? {
        if (ranges == null || ranges.isEmpty()) return null
        return ranges.filter { it.upper >= target }
            .minByOrNull { abs(it.upper - target) + abs(it.lower - target) }
            ?: ranges.maxByOrNull { it.upper }
    }

    companion object {
        private const val TAG = "FrontCameraController"
    }
}

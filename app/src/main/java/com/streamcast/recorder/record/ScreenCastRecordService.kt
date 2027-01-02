package com.streamcast.recorder.record

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.streamcast.recorder.R
import com.streamcast.recorder.audio.AudioMixerProcessor
import com.streamcast.recorder.audio.PcmRingBuffer
import com.streamcast.recorder.capture.FrontCameraController
import com.streamcast.recorder.gl.GlCompositor
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.ui.MainActivity
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastRecordService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var frontCameraController: FrontCameraController? = null
    private var glCompositor: GlCompositor? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var playbackAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null
    private var micNoiseSuppressor: NoiseSuppressor? = null
    private var micEchoCanceler: AcousticEchoCanceler? = null
    private var mediaMuxer: MediaMuxer? = null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var audioThread: Thread? = null
    private var micReaderThread: Thread? = null
    private var mainHandler: Handler? = null

    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputDisplayName: String = ""

    private lateinit var layoutConfig: StreamLayoutConfig

    private val isRecording = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)
    private val isFinalized = AtomicBoolean(true)
    private val recordingStateSignaled = AtomicBoolean(false)

    @Volatile
    private var finalizeDoneLatch: CountDownLatch? = null

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var expectAudioTrack = false
    private var videoEosReached = false
    private var audioEosReached = false
    private val pendingSamples = mutableListOf<PendingSample>()

    private data class PendingSample(
        val isVideo: Boolean,
        val buffer: ByteBuffer,
        val info: MediaCodec.BufferInfo
    )

    private val micRingBuffer = PcmRingBuffer(98304)
    private var audioMixerProcessor: AudioMixerProcessor? = null
    private var actualAudioSampleRate = 48000

    private var startTimeNs = 0L
    private var pauseStartedNs = 0L
    private var totalPausedNs = 0L
    private var lastFrameTickMs = 0L
    private var lastTimerSecond = -1L
    private var lastHealthCheckMs = 0L
    private var lastKnownDisplayDeg = -1
    private var keepAliveOverlayView: View? = null

    @Volatile
    private var cameraStatusLabel: String = ""

    private val displayManager by lazy {
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    private val defaultDisplay: Display?
        get() = displayManager.getDisplay(Display.DEFAULT_DISPLAY)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && isRecording.get()) {
                updateDisplayMetricsAndRotation()
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped externally")
            stopRecordingAsync()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        mainHandler = Handler(mainLooper)
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (isRecording.get() || isStopping.get()) return START_NOT_STICKY
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val configJson = intent.getStringExtra(EXTRA_LAYOUT_JSON)
                if (resultCode != Activity.RESULT_OK || data == null || configJson == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                layoutConfig = StreamLayoutConfig.fromJsonString(configJson)
                if (layoutConfig.frames[FrameType.CAMERA]?.visible == true) {
                    attachKeepAliveOverlayIfAllowed()
                }
                startForegroundWithTypes()
                startRecording(resultCode, data)
            }

            ACTION_PAUSE -> {
                if (isRecording.get() && !isPaused.get()) {
                    isPaused.set(true)
                    pauseStartedNs = System.nanoTime()
                    RecorderStateHolder.update { it.copy(state = RecordingState.PAUSED) }
                    updateNotification()
                }
            }

            ACTION_RESUME -> {
                if (isRecording.get() && isPaused.get()) {
                    micRingBuffer.clear()
                    totalPausedNs += (System.nanoTime() - pauseStartedNs)
                    isPaused.set(false)
                    RecorderStateHolder.update { it.copy(state = RecordingState.RECORDING) }
                    updateNotification()
                }
            }

            ACTION_STOP -> {
                if (!isRecording.get() && !isStopping.get()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                stopRecordingAsync()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "App task removed; releasing active camera and recorder resources")
        if (isRecording.get() || isStopping.get()) {
            val latch = finalizeDoneLatch
            stopRecordingAsync()
            if (latch != null) {
                runCatching { latch.await(1500L, TimeUnit.MILLISECONDS) }
            }
        }
        forceReleaseRemainingResources()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler?.removeCallbacksAndMessages(null)
        if (isRecording.get() || !isFinalized.get()) {
            isRecording.set(false)
            forceReleaseRemainingResources()
        } else {
            detachKeepAliveOverlay()
        }
        super.onDestroy()
    }

    private fun startForegroundWithTypes() {
        val notif = buildRecordingNotification("Preparing recording...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            val cameraVisible = layoutConfig.frames[FrameType.CAMERA]?.visible == true
            val hasCamPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (cameraVisible && hasCamPerm) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            val hasAudioPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if ((layoutConfig.recordMic || layoutConfig.recordScreenAudio) && hasAudioPerm) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIF_ID_RECORDING, notif, types)
            } catch (secEx: SecurityException) {
                Log.w(TAG, "FGS type restricted ($types), retrying without mic", secEx)
                val camOnly = if (cameraVisible && hasCamPerm) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                try {
                    startForeground(NOTIF_ID_RECORDING, notif, camOnly)
                } catch (secEx2: SecurityException) {
                    Log.w(TAG, "Camera FGS type restricted, retrying mediaProjection only", secEx2)
                    cameraStatusLabel = "Blocked by OS"
                    startForeground(
                        NOTIF_ID_RECORDING,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                }
            }
        } else {
            startForeground(NOTIF_ID_RECORDING, notif)
        }
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        RecorderStateHolder.clearError()
        isFinalized.set(false)
        finalizeDoneLatch = CountDownLatch(1)
        val projectionMgr =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionMgr.getMediaProjection(resultCode, data)
        if (projection == null) {
            failAndStop("Could not obtain screen capture permission.")
            return
        }
        mediaProjection = projection

        glThread = HandlerThread("GlRenderThread", Process.THREAD_PRIORITY_DISPLAY).apply {
            start()
        }
        glHandler = Handler(glThread!!.looper)

        glHandler?.post {
            runCatching {
                initOutputAndEncoders(projection)
            }.onFailure { err ->
                Log.e(TAG, "Failed to start recording", err)
                failAndStop(err.message ?: "Failed to initialize recorder")
            }
        }
    }

    private fun initOutputAndEncoders(projection: MediaProjection) {
        val outW = layoutConfig.outputWidth()
        val outH = layoutConfig.outputHeight()
        val fps = layoutConfig.fps.coerceIn(24, 60)
        val bitrate = if (layoutConfig.resolutionShortSide >= 1080) 10_000_000 else 6_000_000

        prepareMediaMuxer()

        // 1. Video MediaCodec (H.264 hardware surface input)
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val vEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderInputSurface = vEncoder.createInputSurface()
        vEncoder.start()
        videoEncoder = vEncoder

        // 2. OpenGL ES Compositor on encoder input surface
        val compositor = GlCompositor(this, layoutConfig, encoderInputSurface)
        glCompositor = compositor

        // 3. Audio: Internal Screen Audio (Android 10+) + Optional Mic
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        setupAudioCaptureAndEncoder(projection, hasAudioPerm)

        // 4. Register MediaProjection callback & create off-screen VirtualDisplay
        projection.registerCallback(projectionCallback, glHandler)
        val screenDims = getCurrentScreenDimensions()
        val initDispDeg = getCurrentDisplayRotationDeg()
        lastKnownDisplayDeg = initDispDeg
        compositor.displayRotationDeg = initDispDeg
        compositor.screenSourceWidth = screenDims.first
        compositor.screenSourceHeight = screenDims.second
        compositor.screenSurfaceTexture.setDefaultBufferSize(screenDims.first, screenDims.second)

        virtualDisplay = projection.createVirtualDisplay(
            "StreamCastVirtualDisplay",
            screenDims.first,
            screenDims.second,
            screenDims.third,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            compositor.screenSurface,
            null,
            glHandler
        )

        // 5. Front Camera2 -> off-screen SurfaceTexture
        val cameraVisible = layoutConfig.frames[FrameType.CAMERA]?.visible == true
        val hasCamPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val needCameraReadyGate = cameraVisible && hasCamPerm

        recordingStateSignaled.set(false)
        isRecording.set(true)
        isPaused.set(false)
        isStopping.set(false)
        startTimeNs = System.nanoTime()
        totalPausedNs = 0L
        lastTimerSecond = -1L
        lastFrameTickMs = SystemClock.uptimeMillis()
        lastHealthCheckMs = SystemClock.elapsedRealtime()

        if (needCameraReadyGate) {
            mainHandler?.post { attachKeepAliveOverlayIfAllowed() }
            frontCameraController = FrontCameraController(
                context = this,
                initialSurfaceTexture = compositor.cameraSurfaceTexture,
                initialSurface = compositor.cameraSurface,
                targetFps = fps,
                requestFreshSurface = { reqW, reqH, cb ->
                    glHandler?.post {
                        val comp = glCompositor ?: return@post
                        val (newSt, newSurf) = comp.recreateCameraSurface(reqW, reqH)
                        cb(newSt, newSurf)
                    }
                },
                onConfigured = { camW, camH, sensorOrient ->
                    compositor.cameraSourceWidth = camW
                    compositor.cameraSourceHeight = camH
                    compositor.cameraSensorOrientation = sensorOrient
                    compositor.displayRotationDeg = getCurrentDisplayRotationDeg()
                },
                onSessionActive = {
                    signalRecordingActive()
                },
                onStatusChanged = { label ->
                    cameraStatusLabel = label
                    if (isRecording.get()) {
                        mainHandler?.post { updateNotification() }
                    }
                }
            ).also { it.start() }

            // Safety fallback so recording starts even if camera takes longer to warm up
            mainHandler?.postDelayed({
                if (isRecording.get() && !isStopping.get()) {
                    signalRecordingActive()
                }
            }, 2000L)
        } else {
            signalRecordingActive()
        }

        displayManager.registerDisplayListener(displayListener, glHandler)

        if (expectAudioTrack) {
            startAudioLoops()
        }
        scheduleNextFrame(fps)
    }

    private fun signalRecordingActive() {
        if (recordingStateSignaled.compareAndSet(false, true)) {
            RecorderStateHolder.update {
                it.copy(
                    state = RecordingState.RECORDING,
                    elapsedSeconds = 0L,
                    errorMessage = null
                )
            }
            mainHandler?.post { updateNotification() }
        }
    }

    private fun scheduleNextFrame(fps: Int) {
        val frameIntervalMs = (1000L / fps).coerceAtLeast(16L)
        val renderRunnable = object : Runnable {
            override fun run() {
                if (!isRecording.get() || isStopping.get()) return
                val compositor = glCompositor ?: return

                // Periodically sync display rotation & camera health even if OEM suppresses display callback
                val elapsedNowMs = SystemClock.elapsedRealtime()
                if (elapsedNowMs - lastHealthCheckMs >= 500L) {
                    lastHealthCheckMs = elapsedNowMs
                    val curDeg = getCurrentDisplayRotationDeg()
                    if (curDeg != lastKnownDisplayDeg) {
                        lastKnownDisplayDeg = curDeg
                        updateDisplayMetricsAndRotation()
                    }
                    frontCameraController?.checkHealthAndRecoverIfStalled(
                        lastTextureFrameMs = compositor.lastCameraTextureUpdateMs,
                        hasAnyTextureFrame = compositor.hasCameraFrame
                    )
                }

                if (isPaused.get()) {
                    compositor.updateAvailableTextures()
                } else {
                    val nowNs = System.nanoTime()
                    val ptsNs = (nowNs - startTimeNs - totalPausedNs).coerceAtLeast(0L)
                    compositor.renderFrame(ptsNs)
                    drainVideoEncoder(endOfStream = false)

                    val sec = ptsNs / 1_000_000_000L
                    if (sec != lastTimerSecond) {
                        lastTimerSecond = sec
                        RecorderStateHolder.update { it.copy(elapsedSeconds = sec) }
                        if (sec % 2L == 0L) {
                            mainHandler?.post { updateNotification() }
                        }
                    }
                }

                lastFrameTickMs += frameIntervalMs
                val nowMs = SystemClock.uptimeMillis()
                val delay = (lastFrameTickMs - nowMs).coerceIn(0L, frameIntervalMs)
                if (nowMs - lastFrameTickMs > frameIntervalMs * 2) {
                    lastFrameTickMs = nowMs
                }
                glHandler?.postDelayed(this, delay)
            }
        }
        glHandler?.post(renderRunnable)
    }

    private fun prepareMediaMuxer() {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        outputDisplayName = "StreamCast_$timestamp.mp4"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outputDisplayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/StreamCastRecorder"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create MediaStore video entry")
            val pfd = contentResolver.openFileDescriptor(uri, "w")
                ?: error("Could not open MediaStore file descriptor")
            outputUri = uri
            outputPfd = pfd
            mediaMuxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            @Suppress("DEPRECATION")
            val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            val dir = File(baseDir, "StreamCastRecorder").apply { mkdirs() }
            val file = File(dir, outputDisplayName)
            outputFile = file
            mediaMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

        synchronized(muxerLock) {
            videoTrackIndex = -1
            audioTrackIndex = -1
            muxerStarted = false
            videoEosReached = false
            audioEosReached = false
            pendingSamples.clear()
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioCaptureAndEncoder(projection: MediaProjection, hasAudioPerm: Boolean) {
        if (!hasAudioPerm || (!layoutConfig.recordScreenAudio && !layoutConfig.recordMic)) {
            expectAudioTrack = false
            audioEosReached = true
            return
        }

        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf48 = AudioRecord.getMinBufferSize(48000, channelConfig, encoding)
        val sampleRate = if (minBuf48 > 0) 48000 else 44100
        actualAudioSampleRate = sampleRate
        val minBuf = if (sampleRate == 48000) minBuf48 else AudioRecord.getMinBufferSize(44100, channelConfig, encoding)
        val bufferSize = (minBuf * 4).coerceAtLeast(16384)

        micRingBuffer.clear()
        audioMixerProcessor = AudioMixerProcessor(sampleRate)

        // 1. Internal Screen / Game / Media audio (Android 10+)
        if (layoutConfig.recordScreenAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val format = AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .build()

                val rec = AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    playbackAudioRecord = rec
                } else {
                    rec.release()
                }
            }.onFailure {
                Log.w(TAG, "Playback AudioRecord unavailable", it)
            }
        }

        // 2. Microphone audio (optional) with hardware NoiseSuppressor when available
        // Avoid attaching AcousticEchoCanceler to AudioSource.MIC (without a call playback
        // reference loop it causes voice pumping/gating artifacts).
        if (layoutConfig.recordMic) {
            runCatching {
                val mic = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelConfig,
                    encoding,
                    bufferSize
                )
                if (mic.state == AudioRecord.STATE_INITIALIZED) {
                    micAudioRecord = mic
                    attachMicEffects(mic.audioSessionId)
                } else {
                    mic.release()
                }
            }.onFailure {
                Log.w(TAG, "Mic AudioRecord unavailable", it)
            }
        }

        if (playbackAudioRecord == null && micAudioRecord == null) {
            expectAudioTrack = false
            audioEosReached = true
            Log.w(TAG, "No audio capture source initialized; continuing video-only")
            return
        }

        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            1
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
        }
        val aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aEncoder.start()
        audioEncoder = aEncoder
        expectAudioTrack = true
    }

    private fun attachMicEffects(sessionId: Int) {
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                micNoiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }.onFailure { Log.w(TAG, "NoiseSuppressor init failed", it) }
    }

    private fun releaseMicEffects() {
        runCatching { micNoiseSuppressor?.release() }
        micNoiseSuppressor = null
        runCatching { micEchoCanceler?.release() }
        micEchoCanceler = null
    }

    private fun startAudioLoops() {
        val aEncoder = audioEncoder ?: return
        val playbackRec = playbackAudioRecord
        val micRec = micAudioRecord
        val mixer = audioMixerProcessor ?: AudioMixerProcessor(actualAudioSampleRate)

        // When both playback capture and mic are active, MicReaderThread streams sequentially into PcmRingBuffer
        if (playbackRec != null && micRec != null) {
            micReaderThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val micBuf = ByteArray(AUDIO_CHUNK_BYTES)
                runCatching {
                    micRec.startRecording()
                    while (isRecording.get() && !isStopping.get()) {
                        val r = micRec.read(micBuf, 0, micBuf.size)
                        if (r > 0 && !isPaused.get()) {
                            micRingBuffer.write(micBuf, r)
                        } else if (r < 0) {
                            Thread.sleep(20)
                        }
                    }
                }.onFailure {
                    Log.w(TAG, "Mic reader error (playback audio continues)", it)
                }
                runCatching { micRec.stop() }
                runCatching { micRec.release() }
            }, "MicReaderThread").apply { start() }
        }

        val primaryRec = playbackRec ?: micRec ?: return
        val usingPlaybackPrimary = (playbackRec != null)

        val audioThreadSampleRate = actualAudioSampleRate
        val chunkSamples = AUDIO_CHUNK_BYTES / 2
        val chunkDurationUs = (chunkSamples * 1_000_000L) / audioThreadSampleRate

        audioThread = Thread({
            var totalSamplesEncoded = 0L
            val basePtsOffsetUs = ((System.nanoTime() - startTimeNs - totalPausedNs) / 1000L)
                .coerceAtLeast(0L)

            fun queuePcmChunk(pcmData: ByteArray, byteLen: Int, ptsUs: Long): Boolean {
                for (attempt in 0 until 4) {
                    drainAudioEncoder(endOfStream = false)
                    val inIdx = aEncoder.dequeueInputBuffer(15_000)
                    if (inIdx >= 0) {
                        val inBuf = aEncoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toWrite = byteLen.coerceAtMost(inBuf.remaining())
                            inBuf.put(pcmData, 0, toWrite)
                            aEncoder.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                            totalSamplesEncoded += (toWrite / 2)
                            return true
                        }
                    }
                }
                return false
            }

            fun syncWithWallClockIfBehind(maxChunks: Int) {
                val wallUs = ((System.nanoTime() - startTimeNs - totalPausedNs) / 1000L)
                    .coerceAtLeast(0L)
                val encodedEndUs = basePtsOffsetUs + (totalSamplesEncoded * 1_000_000L) / audioThreadSampleRate
                val padChunks = AudioMixerProcessor.computeSyncPadChunks(
                    wallElapsedUs = wallUs,
                    encodedEndUs = encodedEndUs + chunkDurationUs,
                    chunkDurationUs = chunkDurationUs,
                    maxChunksPerStep = maxChunks
                )
                if (padChunks <= 0) return

                val silenceBuf = ByteArray(AUDIO_CHUNK_BYTES)
                val padMicBuf = ByteArray(AUDIO_CHUNK_BYTES)
                for (p in 0 until padChunks) {
                    if (!isRecording.get() || isStopping.get() || isPaused.get()) break
                    silenceBuf.fill(0)
                    val micAvail = if (usingPlaybackPrimary && micRec != null) {
                        micRingBuffer.read(padMicBuf, AUDIO_CHUNK_BYTES)
                    } else {
                        0
                    }
                    mixer.processAndMix(
                        gamePcm = silenceBuf,
                        micPcm = if (usingPlaybackPrimary) padMicBuf else null,
                        byteCount = AUDIO_CHUNK_BYTES,
                        micBytesAvailable = if (usingPlaybackPrimary) micAvail else AUDIO_CHUNK_BYTES,
                        hasGameAudio = usingPlaybackPrimary,
                        hasMicAudio = (micRec != null)
                    )
                    val padPtsUs = basePtsOffsetUs + (totalSamplesEncoded * 1_000_000L) / audioThreadSampleRate
                    if (!queuePcmChunk(silenceBuf, AUDIO_CHUNK_BYTES, padPtsUs)) break
                }
            }

            runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val pcmBuf = ByteArray(AUDIO_CHUNK_BYTES)
                val mixMicBuf = ByteArray(AUDIO_CHUNK_BYTES)
                primaryRec.startRecording()

                while (isRecording.get() && !isStopping.get()) {
                    val read = primaryRec.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 1 && !isPaused.get()) {
                        val alignedRead = read and 1.inv()

                        // Catch up smoothly if AudioPlaybackCapture stalled during silence or app launch
                        syncWithWallClockIfBehind(maxChunks = 240)

                        val micBytes = if (usingPlaybackPrimary && micRec != null) {
                            micRingBuffer.read(mixMicBuf, alignedRead)
                        } else {
                            0
                        }

                        mixer.processAndMix(
                            gamePcm = pcmBuf,
                            micPcm = if (usingPlaybackPrimary) mixMicBuf else null,
                            byteCount = alignedRead,
                            micBytesAvailable = if (usingPlaybackPrimary) micBytes else alignedRead,
                            hasGameAudio = usingPlaybackPrimary,
                            hasMicAudio = (micRec != null)
                        )

                        val ptsUs = basePtsOffsetUs + (totalSamplesEncoded * 1_000_000L) / audioThreadSampleRate
                        queuePcmChunk(pcmBuf, alignedRead, ptsUs)
                    } else if (read < 0) {
                        Thread.sleep(15)
                    }
                    drainAudioEncoder(endOfStream = false)
                }

                // Pad any final trailing gap before EOS so audio and video durations match closely
                if (!isPaused.get()) {
                    syncWithWallClockIfBehind(maxChunks = 24)
                }

                // Signal audio EOS
                drainAudioEncoder(endOfStream = false)
                val eosIdx = aEncoder.dequeueInputBuffer(15_000)
                if (eosIdx >= 0) {
                    val eosPtsUs = basePtsOffsetUs + (totalSamplesEncoded * 1_000_000L) / audioThreadSampleRate
                    aEncoder.queueInputBuffer(
                        eosIdx,
                        0,
                        0,
                        eosPtsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainAudioEncoder(endOfStream = true)
            }.onFailure { err ->
                Log.e(TAG, "Audio capture loop error", err)
            }

            runCatching { primaryRec.stop() }
            runCatching { primaryRec.release() }
        }, "AudioCaptureThread").apply { start() }
    }

    private fun drainVideoEncoder(endOfStream: Boolean) {
        val encoder = videoEncoder ?: return
        if (endOfStream) {
            runCatching { encoder.signalEndOfInputStream() }
        }
        val info = MediaCodec.BufferInfo()
        var retryCount = 0
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++retryCount > 80) break
                }

                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (!muxerStarted && mediaMuxer != null) {
                            videoTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                            maybeStartMuxerLocked()
                        }
                    }
                }

                outIdx >= 0 -> {
                    val buf = encoder.getOutputBuffer(outIdx)
                    if (buf != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        synchronized(muxerLock) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            if (muxerStarted && videoTrackIndex >= 0) {
                                mediaMuxer?.writeSampleData(videoTrackIndex, buf, info)
                            } else if (pendingSamples.size < MAX_PENDING_SAMPLES) {
                                queuePendingSampleLocked(isVideo = true, buf = buf, info = info)
                            }
                            Unit
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        videoEosReached = true
                        break
                    }
                }
            }
        }
    }

    private fun drainAudioEncoder(endOfStream: Boolean) {
        val encoder = audioEncoder ?: return
        val info = MediaCodec.BufferInfo()
        var retryCount = 0
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++retryCount > 80) break
                }

                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (!muxerStarted && mediaMuxer != null) {
                            audioTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                            maybeStartMuxerLocked()
                        }
                    }
                }

                outIdx >= 0 -> {
                    val buf = encoder.getOutputBuffer(outIdx)
                    if (buf != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        synchronized(muxerLock) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            if (muxerStarted && audioTrackIndex >= 0) {
                                mediaMuxer?.writeSampleData(audioTrackIndex, buf, info)
                            } else if (pendingSamples.size < MAX_PENDING_SAMPLES) {
                                queuePendingSampleLocked(isVideo = false, buf = buf, info = info)
                            }
                            Unit
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        audioEosReached = true
                        break
                    }
                }
            }
        }
    }

    private fun queuePendingSampleLocked(
        isVideo: Boolean,
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        val copyBuf = ByteBuffer.allocateDirect(info.size)
        copyBuf.put(buf)
        copyBuf.flip()
        val copyInfo = MediaCodec.BufferInfo().apply {
            set(0, info.size, info.presentationTimeUs, info.flags)
        }
        pendingSamples.add(PendingSample(isVideo, copyBuf, copyInfo))
    }

    private fun maybeStartMuxerLocked() {
        val ready = videoTrackIndex >= 0 && (!expectAudioTrack || audioTrackIndex >= 0)
        if (ready && !muxerStarted) {
            mediaMuxer?.start()
            muxerStarted = true
            for (sample in pendingSamples) {
                val track = if (sample.isVideo) videoTrackIndex else audioTrackIndex
                if (track >= 0) {
                    sample.buffer.position(0)
                    mediaMuxer?.writeSampleData(track, sample.buffer, sample.info)
                }
            }
            pendingSamples.clear()
        }
    }

    private fun stopRecordingAsync() {
        if (isStopping.getAndSet(true)) return
        isRecording.set(false)
        RecorderStateHolder.update { it.copy(state = RecordingState.STOPPING) }

        val handler = glHandler
        if (handler != null) {
            handler.post { finalizeRecording() }
        } else {
            Thread { finalizeRecording() }.start()
        }
    }

    private fun finalizeRecording() {
        if (!isFinalized.compareAndSet(false, true)) {
            finalizeDoneLatch?.countDown()
            return
        }
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { frontCameraController?.stop() }
        frontCameraController = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { micReaderThread?.join(1000) }
        micReaderThread = null
        runCatching { audioThread?.join(1500) }
        audioThread = null
        releaseMicEffects()
        micRingBuffer.clear()
        audioMixerProcessor = null
        playbackAudioRecord = null
        micAudioRecord = null

        runCatching { drainVideoEncoder(endOfStream = true) }

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        runCatching { glCompositor?.release() }
        glCompositor = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { mediaMuxer?.stop() }
            }
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
            pendingSamples.clear()
        }

        runCatching { outputPfd?.close() }
        outputPfd = null

        val savedUriString = publishSavedVideo()

        runCatching { glThread?.quitSafely() }
        glThread = null
        glHandler = null
        isStopping.set(false)
        finalizeDoneLatch?.countDown()

        RecorderStateHolder.update {
            it.copy(
                state = RecordingState.IDLE,
                lastSavedTitle = outputDisplayName.ifBlank { null },
                lastSavedUri = savedUriString
            )
        }

        mainHandler?.post {
            detachKeepAliveOverlay()
            if (outputDisplayName.isNotBlank() && savedUriString != null) {
                showSavedNotification(outputDisplayName, savedUriString)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun publishSavedVideo(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = outputUri ?: return null
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            runCatching { contentResolver.update(uri, values, null, null) }
            return uri.toString()
        } else {
            val file = outputFile ?: return null
            MediaScannerConnection.scanFile(
                this,
                arrayOf(file.absolutePath),
                arrayOf("video/mp4"),
                null
            )
            return Uri.fromFile(file).toString()
        }
    }

    private fun failAndStop(message: String) {
        isRecording.set(false)
        isStopping.set(false)

        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { frontCameraController?.stop() }
        frontCameraController = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        runCatching { playbackAudioRecord?.stop() }
        runCatching { playbackAudioRecord?.release() }
        playbackAudioRecord = null
        runCatching { micAudioRecord?.stop() }
        runCatching { micAudioRecord?.release() }
        micAudioRecord = null
        releaseMicEffects()
        micRingBuffer.clear()
        audioMixerProcessor = null
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
        runCatching { glCompositor?.release() }
        glCompositor = null
        synchronized(muxerLock) {
            if (muxerStarted) runCatching { mediaMuxer?.stop() }
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
            pendingSamples.clear()
        }
        runCatching { outputPfd?.close() }
        outputPfd = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let { uri -> runCatching { contentResolver.delete(uri, null, null) } }
        } else {
            outputFile?.let { file -> runCatching { if (file.exists()) file.delete() } }
        }
        outputUri = null
        outputFile = null
        runCatching { glThread?.quitSafely() }
        glThread = null
        glHandler = null
        isFinalized.set(true)
        finalizeDoneLatch?.countDown()

        RecorderStateHolder.update {
            it.copy(state = RecordingState.IDLE, errorMessage = message)
        }
        mainHandler?.post {
            detachKeepAliveOverlay()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun forceReleaseRemainingResources() {
        isRecording.set(false)
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { frontCameraController?.stop() }
        frontCameraController = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { micReaderThread?.join(400) }
        micReaderThread = null
        runCatching { audioThread?.join(500) }
        audioThread = null
        runCatching { playbackAudioRecord?.stop() }
        runCatching { playbackAudioRecord?.release() }
        playbackAudioRecord = null
        runCatching { micAudioRecord?.stop() }
        runCatching { micAudioRecord?.release() }
        micAudioRecord = null
        releaseMicEffects()
        micRingBuffer.clear()
        audioMixerProcessor = null

        val gHandler = glHandler
        if (gHandler != null && Looper.myLooper() != gHandler.looper) {
            val glLatch = CountDownLatch(1)
            if (gHandler.post {
                    runCatching { glCompositor?.release() }
                    glCompositor = null
                    glLatch.countDown()
                }
            ) {
                runCatching { glLatch.await(600L, TimeUnit.MILLISECONDS) }
            }
        } else {
            runCatching { glCompositor?.release() }
            glCompositor = null
        }

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        synchronized(muxerLock) {
            if (muxerStarted) runCatching { mediaMuxer?.stop() }
            runCatching { mediaMuxer?.release() }
            mediaMuxer = null
            muxerStarted = false
            pendingSamples.clear()
        }
        runCatching { outputPfd?.close() }
        outputPfd = null

        runCatching { glThread?.quitSafely() }
        glThread = null
        glHandler = null
        detachKeepAliveOverlay()
        isFinalized.set(true)
        isStopping.set(false)
        finalizeDoneLatch?.countDown()

        if (RecorderStateHolder.status.value.state != RecordingState.IDLE) {
            RecorderStateHolder.update { it.copy(state = RecordingState.IDLE) }
        }
    }

    /**
     * Attaches an invisible 1x1 non-touchable overlay window (only if user granted
     * "Display over other apps") so Android / OEM background managers keep front camera
     * access alive while other fullscreen apps or games are in the foreground.
     */
    private fun attachKeepAliveOverlayIfAllowed() {
        if (keepAliveOverlayView != null) return
        if (!Settings.canDrawOverlays(this)) return

        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = View(this).apply {
                // Non-zero 8-bit alpha (0x14 = ~8%) ensures SurfaceFlinger keeps an active layer
                // while remaining visually imperceptible on a 2x2 corner dot.
                setBackgroundColor(0x14000000)
                alpha = 1.0f
            }
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
            val params = WindowManager.LayoutParams(
                2,
                2,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            wm.addView(view, params)
            keepAliveOverlayView = view
        }.onFailure {
            Log.w(TAG, "Could not attach 1x1 keep-alive overlay", it)
        }
    }

    private fun detachKeepAliveOverlay() {
        val view = keepAliveOverlayView ?: return
        keepAliveOverlayView = null
        runCatching {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        }
    }

    private fun updateDisplayMetricsAndRotation() {
        val compositor = glCompositor ?: return
        val dims = getCurrentScreenDimensions()
        compositor.screenSourceWidth = dims.first
        compositor.screenSourceHeight = dims.second
        compositor.screenSurfaceTexture.setDefaultBufferSize(dims.first, dims.second)
        virtualDisplay?.resize(dims.first, dims.second, dims.third)
        val dispDeg = getCurrentDisplayRotationDeg()
        lastKnownDisplayDeg = dispDeg
        compositor.displayRotationDeg = dispDeg
    }

    private fun getCurrentScreenDimensions(): Triple<Int, Int, Int> {
        val disp = defaultDisplay
        val metrics = DisplayMetrics()
        val densityDpi: Int
        val rawW: Int
        val rawH: Int

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && disp != null) {
            val displayCtx = createDisplayContext(disp)
            val wm = displayCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.currentWindowMetrics.bounds
            rawW = bounds.width()
            rawH = bounds.height()
            densityDpi = displayCtx.resources.displayMetrics.densityDpi
        } else if (disp != null) {
            @Suppress("DEPRECATION")
            disp.getRealMetrics(metrics)
            rawW = metrics.widthPixels
            rawH = metrics.heightPixels
            densityDpi = metrics.densityDpi
        } else {
            val resMetrics = resources.displayMetrics
            rawW = resMetrics.widthPixels
            rawH = resMetrics.heightPixels
            densityDpi = resMetrics.densityDpi
        }

        // Preserve exact aspect ratio if screen exceeds 1920px on its long edge
        val maxEdge = maxOf(rawW, rawH).coerceAtLeast(1)
        val scale = if (maxEdge > 1920) 1920f / maxEdge else 1f
        val w = makeEven((rawW * scale).toInt().coerceAtLeast(2))
        val h = makeEven((rawH * scale).toInt().coerceAtLeast(2))
        return Triple(w, h, densityDpi)
    }

    private fun makeEven(v: Int): Int = if (v % 2 == 0) v else v - 1

    private fun getCurrentDisplayRotationDeg(): Int {
        return when (defaultDisplay?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val recChannel = NotificationChannel(
                CHANNEL_RECORDING,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            val savedChannel = NotificationChannel(
                CHANNEL_SAVED,
                getString(R.string.notif_saved_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(recChannel)
            nm.createNotificationChannel(savedChannel)
        }
    }

    private fun updateNotification() {
        val status = RecorderStateHolder.status.value
        val mins = status.elapsedSeconds / 60
        val secs = status.elapsedSeconds % 60
        val timeText = String.format(Locale.US, "%02d:%02d", mins, secs)
        val camSuffix = if (cameraStatusLabel.isNotBlank()) " • Cam: $cameraStatusLabel" else ""
        val text = if (isPaused.get()) {
            "Paused at $timeText • Tap Stop when finished"
        } else {
            "Recording ($timeText)$camSuffix • Hidden on screen"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID_RECORDING, buildRecordingNotification(text))
    }

    private fun buildRecordingNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCastRecordService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("StreamCast Recording")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)

        if (isPaused.get()) {
            val resumeIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, ScreenCastRecordService::class.java).apply { action = ACTION_RESUME },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_media_play, "Resume", resumeIntent)
        } else {
            val pauseIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, ScreenCastRecordService::class.java).apply { action = ACTION_PAUSE },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Pause", pauseIntent)
        }

        return builder.build()
    }

    private fun showSavedNotification(fileName: String, uriString: String?) {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_SAVED)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Recording Saved")
            .setContentText("$fileName saved to Movies/StreamCastRecorder")
            .setAutoCancel(true)
            .setContentIntent(openIntent)

        if (uriString != null) {
            val playIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(uriString), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val playPending = PendingIntent.getActivity(
                this,
                11,
                playIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_media_play, "Watch Video", playPending)
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID_SAVED, builder.build())
    }

    companion object {
        private const val TAG = "ScreenCastService"
        private const val CHANNEL_RECORDING = "streamcast_recording"
        private const val CHANNEL_SAVED = "streamcast_saved"
        private const val NOTIF_ID_RECORDING = 1001
        private const val NOTIF_ID_SAVED = 1002
        private const val AUDIO_CHUNK_BYTES = 2048 // 1024 mono 16-bit samples = 1 AAC-LC frame
        private const val AUDIO_BITRATE = 192_000
        private const val MAX_PENDING_SAMPLES = 1024

        const val ACTION_START = "com.streamcast.recorder.START"
        const val ACTION_PAUSE = "com.streamcast.recorder.PAUSE"
        const val ACTION_RESUME = "com.streamcast.recorder.RESUME"
        const val ACTION_STOP = "com.streamcast.recorder.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_LAYOUT_JSON = "layout_json"
    }
}

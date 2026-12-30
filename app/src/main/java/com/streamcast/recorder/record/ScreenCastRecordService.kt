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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.streamcast.recorder.R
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
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastRecordService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var frontCameraController: FrontCameraController? = null
    private var glCompositor: GlCompositor? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var audioThread: Thread? = null
    private var mainHandler: Handler? = null

    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputDisplayName: String = ""

    private lateinit var layoutConfig: StreamLayoutConfig

    private val isRecording = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isStopping = AtomicBoolean(false)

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

    private var startTimeNs = 0L
    private var pauseStartedNs = 0L
    private var totalPausedNs = 0L
    private var lastFrameTickMs = 0L
    private var cameraSensorOrientation = 270
    private var lastTimerSecond = -1L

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
            val hasMicPerm = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (layoutConfig.recordMic && hasMicPerm) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIF_ID_RECORDING, notif, types)
            } catch (secEx: SecurityException) {
                Log.w(TAG, "FGS type restricted ($types), retrying mediaProjection only", secEx)
                startForeground(
                    NOTIF_ID_RECORDING,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
        } else {
            startForeground(NOTIF_ID_RECORDING, notif)
        }
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        RecorderStateHolder.clearError()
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

        // 3. Optional Audio (Mic -> AAC)
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        expectAudioTrack = layoutConfig.recordMic && hasMicPerm
        if (expectAudioTrack) {
            setupAudioEncoderAndRecord()
        } else {
            audioEosReached = true
        }

        // 4. Register MediaProjection callback & create off-screen VirtualDisplay
        projection.registerCallback(projectionCallback, glHandler)
        val screenDims = getCurrentScreenDimensions()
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

        // 5. Optional Front Camera2 -> off-screen SurfaceTexture
        val cameraVisible = layoutConfig.frames[FrameType.CAMERA]?.visible == true
        val hasCamPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (cameraVisible && hasCamPerm) {
            frontCameraController = FrontCameraController(
                context = this,
                targetSurfaceTexture = compositor.cameraSurfaceTexture,
                targetSurface = compositor.cameraSurface,
                targetFps = fps
            ) { camW, camH, sensorOrient ->
                cameraSensorOrientation = sensorOrient
                compositor.cameraSourceWidth = camW
                compositor.cameraSourceHeight = camH
                compositor.cameraRotationDeg = computeCameraRotation(sensorOrient)
            }.also { it.start() }
        }

        displayManager.registerDisplayListener(displayListener, glHandler)

        isRecording.set(true)
        isPaused.set(false)
        isStopping.set(false)
        startTimeNs = System.nanoTime()
        totalPausedNs = 0L
        lastTimerSecond = -1L
        lastFrameTickMs = SystemClock.uptimeMillis()

        RecorderStateHolder.update {
            it.copy(
                state = RecordingState.RECORDING,
                elapsedSeconds = 0L,
                errorMessage = null
            )
        }
        mainHandler?.post { updateNotification() }

        if (expectAudioTrack) {
            startAudioLoop()
        }
        scheduleNextFrame(fps)
    }

    private fun scheduleNextFrame(fps: Int) {
        val frameIntervalMs = (1000L / fps).coerceAtLeast(16L)
        val renderRunnable = object : Runnable {
            override fun run() {
                if (!isRecording.get() || isStopping.get()) return
                val compositor = glCompositor ?: return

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
    private fun setupAudioEncoderAndRecord() {
        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        val bufferSize = (minBuf * 2).coerceAtLeast(4096)

        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            channelConfig,
            encoding,
            bufferSize
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            expectAudioTrack = false
            audioEosReached = true
            Log.w(TAG, "AudioRecord failed to initialize; continuing video-only")
            return
        }

        val audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRate,
            1
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
        }
        val aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        aEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        aEncoder.start()

        audioRecord = record
        audioEncoder = aEncoder
    }

    private fun startAudioLoop() {
        val record = audioRecord ?: return
        val aEncoder = audioEncoder ?: return

        audioThread = Thread({
            runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val pcmBuf = ByteArray(2048)
                record.startRecording()

                while (isRecording.get() && !isStopping.get()) {
                    val read = record.read(pcmBuf, 0, pcmBuf.size)
                    if (read > 0 && !isPaused.get()) {
                        val ptsUs = ((System.nanoTime() - startTimeNs - totalPausedNs) / 1000L)
                            .coerceAtLeast(0L)
                        val inIdx = aEncoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = aEncoder.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcmBuf, 0, read)
                            aEncoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        }
                    }
                    drainAudioEncoder(endOfStream = false)
                }

                // Signal audio EOS
                val eosIdx = aEncoder.dequeueInputBuffer(10_000)
                if (eosIdx >= 0) {
                    val ptsUs = ((System.nanoTime() - startTimeNs - totalPausedNs) / 1000L)
                        .coerceAtLeast(0L)
                    aEncoder.queueInputBuffer(
                        eosIdx,
                        0,
                        0,
                        ptsUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainAudioEncoder(endOfStream = true)
            }.onFailure { err ->
                Log.e(TAG, "Audio capture loop error", err)
            }
            runCatching { record.stop() }
            runCatching { record.release() }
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
                        if (!muxerStarted) {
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
                        if (!muxerStarted) {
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
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { frontCameraController?.stop() }
        frontCameraController = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { audioThread?.join(1500) }
        audioThread = null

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

        RecorderStateHolder.update {
            it.copy(
                state = RecordingState.IDLE,
                lastSavedTitle = outputDisplayName.ifBlank { null },
                lastSavedUri = savedUriString
            )
        }

        mainHandler?.post {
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
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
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

        RecorderStateHolder.update {
            it.copy(state = RecordingState.IDLE, errorMessage = message)
        }
        mainHandler?.post {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun updateDisplayMetricsAndRotation() {
        val compositor = glCompositor ?: return
        val dims = getCurrentScreenDimensions()
        compositor.screenSourceWidth = dims.first
        compositor.screenSourceHeight = dims.second
        compositor.screenSurfaceTexture.setDefaultBufferSize(dims.first, dims.second)
        virtualDisplay?.resize(dims.first, dims.second, dims.third)
        compositor.cameraRotationDeg = computeCameraRotation(cameraSensorOrientation)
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

    private fun computeCameraRotation(sensorOrientation: Int): Int {
        val surfaceRotation = defaultDisplay?.rotation ?: Surface.ROTATION_0
        val displayDeg = when (surfaceRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation + displayDeg) % 360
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
        val text = if (isPaused.get()) {
            "Paused at $timeText • Tap Stop when finished"
        } else {
            "Recording ($timeText) • Camera & banners hidden on screen"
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

        const val ACTION_START = "com.streamcast.recorder.START"
        const val ACTION_PAUSE = "com.streamcast.recorder.PAUSE"
        const val ACTION_RESUME = "com.streamcast.recorder.RESUME"
        const val ACTION_STOP = "com.streamcast.recorder.STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_LAYOUT_JSON = "layout_json"
        private const val MAX_PENDING_SAMPLES = 240
    }
}

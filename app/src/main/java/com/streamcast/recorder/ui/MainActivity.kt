package com.streamcast.recorder.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.streamcast.recorder.R
import com.streamcast.recorder.data.LayoutRepository
import com.streamcast.recorder.databinding.ActivityMainBinding
import com.streamcast.recorder.model.BannerConfig
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.LayoutPreset
import com.streamcast.recorder.model.ScaleMode
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation
import com.streamcast.recorder.record.RecorderStateHolder
import com.streamcast.recorder.record.RecordingState
import com.streamcast.recorder.record.ScreenCastRecordService
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LayoutRepository
    private lateinit var currentConfig: StreamLayoutConfig

    private var selectedFrame: FrameType = FrameType.SCREEN
    private var suppressChipCallback = false
    private var pendingMinimizeOnStart = false
    private var skippedOverlayPrompt = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        launchScreenCaptureConsent()
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camGranted = results[Manifest.permission.CAMERA]
            ?: hasPermission(Manifest.permission.CAMERA)
        val camNeeded = currentConfig.frames[FrameType.CAMERA]?.visible == true
        if (camNeeded && !camGranted) {
            Toast.makeText(
                this,
                "Camera permission is required to record Front Camera frame",
                Toast.LENGTH_LONG
            ).show()
            return@registerForActivityResult
        }
        if ((currentConfig.recordMic || (currentConfig.recordScreenAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)) &&
            !hasPermission(Manifest.permission.RECORD_AUDIO)
        ) {
            currentConfig.recordMic = false
            currentConfig.recordScreenAudio = false
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
            Toast.makeText(this, "Audio permission denied — continuing video-only", Toast.LENGTH_SHORT).show()
        }
        checkOverlayAndLaunchCapture()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            repository.saveConfig(currentConfig)
            pendingMinimizeOnStart = currentConfig.minimizeOnStart
            val resultCode = result.resultCode
            val resultData = result.data
            lifecycleScope.launch {
                lifecycle.withResumed {
                    val serviceIntent = Intent(
                        this@MainActivity,
                        ScreenCastRecordService::class.java
                    ).apply {
                        action = ScreenCastRecordService.ACTION_START
                        putExtra(ScreenCastRecordService.EXTRA_RESULT_CODE, resultCode)
                        putExtra(ScreenCastRecordService.EXTRA_RESULT_DATA, resultData)
                        putExtra(ScreenCastRecordService.EXTRA_LAYOUT_JSON, currentConfig.toJsonString())
                    }
                    ContextCompat.startForegroundService(this@MainActivity, serviceIntent)
                }
            }
        } else {
            Toast.makeText(this, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = LayoutRepository(this)
        currentConfig = repository.loadConfig(repository.getSelectedOrientation())
        selectedFrame = savedInstanceState?.getString(STATE_SELECTED_FRAME)
            ?.let { runCatching { FrameType.valueOf(it) }.getOrNull() }
            ?: FrameType.SCREEN

        supportFragmentManager.setFragmentResultListener(
            BannerEditorBottomSheet.REQUEST_KEY,
            this
        ) { _, result ->
            val typeName = result.getString(BannerEditorBottomSheet.RESULT_FRAME_TYPE) ?: return@setFragmentResultListener
            val bannerJson = result.getString(BannerEditorBottomSheet.RESULT_BANNER_JSON) ?: return@setFragmentResultListener
            val type = runCatching { FrameType.valueOf(typeName) }.getOrNull() ?: return@setFragmentResultListener
            val updatedBanner = BannerConfig.fromJson(JSONObject(bannerJson))
            currentConfig.banners[type] = updatedBanner
            repository.updateBannerAcrossOrientations(type, updatedBanner)
            repository.saveConfig(currentConfig)
            binding.frameEditor.invalidate()
        }

        setupEditor()
        setupControls()
        observeRecorderState()
        refreshAllUi()
    }

    private fun setupEditor() {
        binding.frameEditor.layoutConfig = currentConfig
        binding.frameEditor.selectedFrame = selectedFrame

        binding.frameEditor.onFrameSelected = { frame ->
            selectedFrame = frame
            syncFrameChip(frame)
            refreshInspector()
        }

        binding.frameEditor.onLayoutChanged = { updated ->
            currentConfig = updated
            repository.saveConfig(currentConfig)
        }

        binding.chipGroupFrames.setOnCheckedStateChangeListener { _, checkedIds ->
            if (suppressChipCallback) return@setOnCheckedStateChangeListener
            val frame = when (checkedIds.firstOrNull()) {
                R.id.chipScreen -> FrameType.SCREEN
                R.id.chipCamera -> FrameType.CAMERA
                R.id.chipBanner1 -> FrameType.BANNER_1
                R.id.chipBanner2 -> FrameType.BANNER_2
                else -> return@setOnCheckedStateChangeListener
            }
            selectedFrame = frame
            binding.frameEditor.selectedFrame = frame
            refreshInspector()
        }
    }

    private fun setupControls() {
        binding.btnOrientation.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            val next = if (currentConfig.orientation == VideoOrientation.LANDSCAPE) {
                VideoOrientation.PORTRAIT
            } else {
                VideoOrientation.LANDSCAPE
            }
            repository.setSelectedOrientation(next)
            currentConfig = repository.loadConfig(next)
            binding.frameEditor.layoutConfig = currentConfig
            refreshAllUi()
        }

        binding.btnPresets.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            val presets = LayoutPreset.values()
            val names = presets.map { it.label }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Choose Layout Preset")
                .setItems(names) { _, which ->
                    val chosen = presets[which]
                    val newFrames = StreamLayoutConfig.presetFrames(currentConfig.orientation, chosen)
                    currentConfig.frames.clear()
                    currentConfig.frames.putAll(newFrames)
                    repository.saveConfig(currentConfig)
                    binding.frameEditor.layoutConfig = currentConfig
                    binding.frameEditor.invalidate()
                    refreshInspector()
                }
                .show()
        }

        binding.btnRecordings.setOnClickListener {
            RecordingsDialog.show(this)
        }

        binding.switchFrameVisible.setOnCheckedChangeListener { _, isChecked ->
            val frame = currentConfig.frames[selectedFrame] ?: return@setOnCheckedChangeListener
            if (frame.visible != isChecked) {
                frame.visible = isChecked
                repository.saveConfig(currentConfig)
                binding.frameEditor.invalidate()
            }
        }

        binding.btnScaleMode.setOnClickListener {
            val frame = currentConfig.frames[selectedFrame] ?: return@setOnClickListener
            frame.scaleMode = if (frame.scaleMode == ScaleMode.CROP) ScaleMode.FIT else ScaleMode.CROP
            repository.saveConfig(currentConfig)
            refreshInspector()
        }

        binding.btnBringFront.setOnClickListener {
            val frame = currentConfig.frames[selectedFrame] ?: return@setOnClickListener
            val maxZ = currentConfig.frames.values.maxOfOrNull { it.zOrder } ?: 0
            frame.zOrder = maxZ + 1
            repository.saveConfig(currentConfig)
            binding.frameEditor.invalidate()
        }

        binding.btnEditBanner.setOnClickListener {
            if (selectedFrame != FrameType.BANNER_1 && selectedFrame != FrameType.BANNER_2) return@setOnClickListener
            val banner = currentConfig.banners[selectedFrame] ?: return@setOnClickListener
            val frameRect = currentConfig.frames[selectedFrame]?.rect
            val recW = ((frameRect?.width ?: 0.5f) * currentConfig.outputWidth()).toInt().coerceAtLeast(64)
            val recH = ((frameRect?.height ?: 0.2f) * currentConfig.outputHeight()).toInt().coerceAtLeast(64)
            BannerEditorBottomSheet.newInstance(selectedFrame, banner, recW, recH)
                .show(supportFragmentManager, "BannerEditor")
        }

        binding.btnScreenAudioToggle.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Toast.makeText(this, "Internal screen audio requires Android 10+", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            currentConfig.recordScreenAudio = !currentConfig.recordScreenAudio
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
        }

        binding.btnMicToggle.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            currentConfig.recordMic = !currentConfig.recordMic
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
        }

        binding.btnResolution.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            currentConfig.resolutionShortSide =
                if (currentConfig.resolutionShortSide >= 1080) 720 else 1080
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
        }

        binding.btnFps.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            currentConfig.fps = if (currentConfig.fps >= 60) 30 else 60
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
        }

        binding.btnMirrorCam.setOnClickListener {
            if (isRecordingActive()) return@setOnClickListener
            currentConfig.mirrorFrontCamera = !currentConfig.mirrorFrontCamera
            repository.saveConfig(currentConfig)
            refreshSettingsButtons()
        }

        binding.btnRecord.setOnClickListener {
            val state = RecorderStateHolder.status.value.state
            if (state == RecordingState.RECORDING || state == RecordingState.PAUSED) {
                val stopIntent = Intent(this, ScreenCastRecordService::class.java).apply {
                    action = ScreenCastRecordService.ACTION_STOP
                }
                startService(stopIntent)
            } else if (state == RecordingState.IDLE) {
                requestPermissionsAndStart()
            }
        }
    }

    private fun observeRecorderState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecorderStateHolder.status.collect { status ->
                    val active = status.state != RecordingState.IDLE
                    binding.frameEditor.isLocked = active
                    binding.btnOrientation.isEnabled = !active
                    binding.btnPresets.isEnabled = !active
                    binding.btnScreenAudioToggle.isEnabled = !active
                    binding.btnMicToggle.isEnabled = !active
                    binding.btnResolution.isEnabled = !active
                    binding.btnFps.isEnabled = !active
                    binding.btnMirrorCam.isEnabled = !active

                    when (status.state) {
                        RecordingState.IDLE -> {
                            binding.tvRecBadge.visibility = View.GONE
                            binding.btnRecord.text = "Start Screen Record"
                            binding.btnRecord.setBackgroundColor(
                                ContextCompat.getColor(this@MainActivity, R.color.accent_red)
                            )
                            binding.btnRecord.isEnabled = true
                        }

                        RecordingState.RECORDING, RecordingState.PAUSED -> {
                            val mins = status.elapsedSeconds / 60
                            val secs = status.elapsedSeconds % 60
                            val prefix = if (status.state == RecordingState.PAUSED) "PAUSED" else "REC"
                            binding.tvRecBadge.text =
                                String.format(Locale.US, "%s %02d:%02d", prefix, mins, secs)
                            binding.tvRecBadge.visibility = View.VISIBLE
                            binding.btnRecord.text = "Stop Recording"
                            binding.btnRecord.setBackgroundColor(
                                ContextCompat.getColor(this@MainActivity, R.color.accent_blue)
                            )
                            binding.btnRecord.isEnabled = true

                            if (pendingMinimizeOnStart && status.state == RecordingState.RECORDING) {
                                pendingMinimizeOnStart = false
                                moveTaskToBack(true)
                            }
                        }

                        RecordingState.STOPPING -> {
                            binding.btnRecord.text = "Saving Video..."
                            binding.btnRecord.isEnabled = false
                        }
                    }

                    status.errorMessage?.let { err ->
                        pendingMinimizeOnStart = false
                        Toast.makeText(this@MainActivity, err, Toast.LENGTH_LONG).show()
                        RecorderStateHolder.clearError()
                    }
                }
            }
        }
    }

    private fun refreshAllUi() {
        binding.btnOrientation.text =
            if (currentConfig.orientation == VideoOrientation.LANDSCAPE) "Landscape" else "Portrait"
        syncFrameChip(selectedFrame)
        refreshInspector()
        refreshSettingsButtons()
    }

    private fun syncFrameChip(frame: FrameType) {
        suppressChipCallback = true
        val chipId = when (frame) {
            FrameType.SCREEN -> R.id.chipScreen
            FrameType.CAMERA -> R.id.chipCamera
            FrameType.BANNER_1 -> R.id.chipBanner1
            FrameType.BANNER_2 -> R.id.chipBanner2
        }
        binding.chipGroupFrames.check(chipId)
        suppressChipCallback = false
    }

    private fun refreshInspector() {
        val frame = currentConfig.frames[selectedFrame] ?: return
        binding.tvSelectedFrame.text = selectedFrame.label
        binding.switchFrameVisible.isChecked = frame.visible

        val isMediaFrame = selectedFrame == FrameType.SCREEN || selectedFrame == FrameType.CAMERA
        binding.btnScaleMode.visibility = if (isMediaFrame) View.VISIBLE else View.GONE
        binding.btnScaleMode.text = frame.scaleMode.label

        val isBanner = selectedFrame == FrameType.BANNER_1 || selectedFrame == FrameType.BANNER_2
        binding.btnEditBanner.visibility = if (isBanner) View.VISIBLE else View.GONE
    }

    private fun refreshSettingsButtons() {
        val screenAudioSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        binding.btnScreenAudioToggle.visibility = if (screenAudioSupported) View.VISIBLE else View.GONE
        binding.btnScreenAudioToggle.text =
            if (currentConfig.recordScreenAudio) "Audio: ON" else "Audio: OFF"
        binding.btnMicToggle.text = if (currentConfig.recordMic) "Mic: ON" else "Mic: OFF"
        binding.btnResolution.text = "${currentConfig.resolutionShortSide}p"
        binding.btnFps.text = "${currentConfig.fps} fps"
        binding.btnMirrorCam.text = if (currentConfig.mirrorFrontCamera) "Mirror: ON" else "Mirror: OFF"
    }

    private fun requestPermissionsAndStart() {
        val needed = mutableListOf<String>()
        val cameraVisible = currentConfig.frames[FrameType.CAMERA]?.visible == true
        if (cameraVisible && !hasPermission(Manifest.permission.CAMERA)) {
            needed.add(Manifest.permission.CAMERA)
        }
        val needAudio = currentConfig.recordMic ||
            (currentConfig.recordScreenAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        if (needAudio && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            !hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            checkOverlayAndLaunchCapture()
        }
    }

    private fun checkOverlayAndLaunchCapture() {
        val cameraVisible = currentConfig.frames[FrameType.CAMERA]?.visible == true
        if (cameraVisible && !Settings.canDrawOverlays(this) && !skippedOverlayPrompt) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Keep Front Camera Active")
                .setMessage(
                    "Android stops background cameras after a few seconds when switching to games or other apps. " +
                        "Allow 'Display over other apps' so StreamCast can keep your camera running invisibly " +
                        "(nothing will appear on your screen)."
                )
                .setPositiveButton("Allow") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermissionLauncher.launch(intent)
                }
                .setNegativeButton("Skip") { _, _ ->
                    skippedOverlayPrompt = true
                    launchScreenCaptureConsent()
                }
                .show()
        } else {
            launchScreenCaptureConsent()
        }
    }

    private fun launchScreenCaptureConsent() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(captureIntent)
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun isRecordingActive(): Boolean {
        return RecorderStateHolder.status.value.state != RecordingState.IDLE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_FRAME, selectedFrame.name)
    }

    companion object {
        private const val STATE_SELECTED_FRAME = "state_selected_frame"
    }
}

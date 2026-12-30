package com.streamcast.recorder.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.streamcast.recorder.databinding.BottomSheetBannerEditorBinding
import com.streamcast.recorder.model.BannerConfig
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.util.BannerBitmapRenderer
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class BannerEditorBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetBannerEditorBinding? = null
    private val binding get() = _binding!!

    private lateinit var frameType: FrameType
    private lateinit var workingBanner: BannerConfig
    private var recWidthPx: Int = 640
    private var recHeightPx: Int = 180

    private val previewHandler = Handler(Looper.getMainLooper())
    private var previewFrames: List<BannerBitmapRenderer.BannerFrame> = emptyList()
    private var previewFrameIdx = 0
    private var isPreviewDestroyed = false

    private val gifAnimRunnable = object : Runnable {
        override fun run() {
            if (isPreviewDestroyed || _binding == null || previewFrames.size <= 1) return
            previewFrameIdx = (previewFrameIdx + 1) % previewFrames.size
            val frame = previewFrames[previewFrameIdx]
            binding.ivBannerPreview.setImageBitmap(frame.bitmap)
            previewHandler.postDelayed(this, frame.delayMs.coerceIn(40, 500).toLong())
        }
    }

    private val refreshPreviewDebounced = Runnable {
        if (!isPreviewDestroyed && _binding != null) {
            renderLivePreview()
        }
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            handlePickedImage(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        val typeName = args.getString(ARG_FRAME_TYPE, FrameType.BANNER_1.name)
        frameType = runCatching { FrameType.valueOf(typeName) }.getOrDefault(FrameType.BANNER_1)
        recWidthPx = args.getInt(ARG_REC_WIDTH, 640).coerceAtLeast(64)
        recHeightPx = args.getInt(ARG_REC_HEIGHT, 180).coerceAtLeast(64)

        val savedJson = savedInstanceState?.getString(STATE_BANNER_JSON)
            ?: args.getString(ARG_BANNER_JSON)
        workingBanner = if (savedJson != null) {
            BannerConfig.fromJson(JSONObject(savedJson))
        } else {
            BannerConfig(
                "CHANNEL",
                "",
                Color.parseColor("#181B24"),
                Color.WHITE,
                Color.parseColor("#EF4444")
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetBannerEditorBinding.inflate(inflater, container, false)
        isPreviewDestroyed = false
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvBannerTitleHeader.text = "Edit ${frameType.label}"
        val aspectText = BannerBitmapRenderer.formatAspectRatio(recWidthPx, recHeightPx)
        binding.tvBannerSpecDimensions.text = "Recommended Size: $recWidthPx × $recHeightPx px"
        binding.tvBannerSpecAspect.text = "Aspect Ratio: $aspectText"
        binding.tvPreviewHeader.text = "Live Preview ($recWidthPx × $recHeightPx px)"

        sizePreviewContainerToAspect()

        binding.etBannerTitle.setText(workingBanner.title)
        binding.etBannerSubtitle.setText(workingBanner.subtitle)
        binding.sliderTextSize.value = workingBanner.textSizeSp.coerceIn(12f, 34f)
        binding.switchBorder.isChecked = workingBanner.showBorder

        updateAttachmentInfoFromUri()
        setupColorSwatches()
        setupLiveListeners()
        renderLivePreview()

        binding.btnPickBannerImage.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        binding.btnClearBannerImage.setOnClickListener {
            workingBanner.imageUri = null
            updateAttachmentInfoFromUri()
            renderLivePreview()
        }

        binding.btnSaveBanner.setOnClickListener {
            syncFieldsFromUi()
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                bundleOf(
                    RESULT_FRAME_TYPE to frameType.name,
                    RESULT_BANNER_JSON to workingBanner.toJson().toString()
                )
            )
            dismiss()
        }
    }

    private fun handlePickedImage(uri: Uri) {
        val ctx = requireContext()
        val meta = BannerBitmapRenderer.inspectBannerImage(ctx, uri)
        if (meta == null || (!meta.isGif && !BannerBitmapRenderer.isSupportedMime(meta.mimeType))) {
            Toast.makeText(
                ctx,
                "Unsupported file. Please choose PNG, JPG, WebP, or GIF.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (meta.sizeBytes > BannerBitmapRenderer.MAX_BANNER_FILE_BYTES) {
            val actualSize = BannerBitmapRenderer.formatFileSize(meta.sizeBytes)
            Toast.makeText(
                ctx,
                "File too large ($actualSize). Maximum allowed size is 10 MB.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        runCatching {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        workingBanner.imageUri = uri.toString()
        updateAttachmentInfoFromUri()
        renderLivePreview()
    }

    private fun updateAttachmentInfoFromUri() {
        val uriStr = workingBanner.imageUri
        if (uriStr.isNullOrBlank()) {
            binding.tvBannerImageStatus.text = "No image or GIF selected"
            binding.tvBannerAspectHint.visibility = View.GONE
            return
        }

        val meta = BannerBitmapRenderer.inspectBannerImage(requireContext(), Uri.parse(uriStr))
        if (meta == null) {
            binding.tvBannerImageStatus.text = "Image attached (unable to read details)"
            binding.tvBannerAspectHint.visibility = View.GONE
            return
        }

        val kind = if (meta.isGif) "Animated GIF" else meta.mimeType.substringAfter('/').uppercase()
        val dims = if (meta.width > 0 && meta.height > 0) "${meta.width}×${meta.height} px" else "Unknown size"
        val sizeText = BannerBitmapRenderer.formatFileSize(meta.sizeBytes)
        binding.tvBannerImageStatus.text = "Attached: ${meta.displayName} • $dims • $sizeText • $kind"

        if (meta.width > 0 && meta.height > 0) {
            val targetAspect = recWidthPx.toFloat() / recHeightPx.toFloat()
            val imgAspect = meta.width.toFloat() / meta.height.toFloat()
            val diff = abs(targetAspect - imgAspect) / max(targetAspect, imgAspect)
            val hasText = workingBanner.title.isNotBlank() || workingBanner.subtitle.isNotBlank()
            if (!hasText && diff > 0.35f) {
                binding.tvBannerAspectHint.text =
                    "Tip: Uploaded ratio (${BannerBitmapRenderer.formatAspectRatio(meta.width, meta.height)}) " +
                        "differs from banner frame ($recWidthPx×$recHeightPx) and will be center-cropped."
                binding.tvBannerAspectHint.visibility = View.VISIBLE
            } else {
                binding.tvBannerAspectHint.visibility = View.GONE
            }
        } else {
            binding.tvBannerAspectHint.visibility = View.GONE
        }
    }

    private fun sizePreviewContainerToAspect() {
        val density = resources.displayMetrics.density
        val maxW = 280f * density
        val maxH = 148f * density
        val aspect = recWidthPx.toFloat() / recHeightPx.toFloat().coerceAtLeast(1f)
        val drawW: Float
        val drawH: Float
        if (maxW / maxH > aspect) {
            drawH = maxH
            drawW = (drawH * aspect).coerceAtLeast(48f * density)
        } else {
            drawW = maxW
            drawH = (drawW / aspect).coerceAtLeast(40f * density)
        }
        val lp = binding.ivBannerPreview.layoutParams
        lp.width = drawW.roundToInt()
        lp.height = drawH.roundToInt()
        binding.ivBannerPreview.layoutParams = lp
    }

    private fun setupLiveListeners() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                syncFieldsFromUi()
                scheduleDebouncedPreview()
            }
        }
        binding.etBannerTitle.addTextChangedListener(watcher)
        binding.etBannerSubtitle.addTextChangedListener(watcher)

        binding.sliderTextSize.addOnChangeListener { _, value, _ ->
            workingBanner.textSizeSp = value
            scheduleDebouncedPreview()
        }

        binding.switchBorder.setOnCheckedChangeListener { _, isChecked ->
            workingBanner.showBorder = isChecked
            renderLivePreview()
        }
    }

    private fun scheduleDebouncedPreview() {
        previewHandler.removeCallbacks(refreshPreviewDebounced)
        previewHandler.postDelayed(refreshPreviewDebounced, 120L)
    }

    private fun renderLivePreview() {
        if (isPreviewDestroyed || _binding == null) return
        stopAndRecyclePreviewFrames()

        // Render preview at proportional resolution (capped at 720px long edge for fast UI updates)
        val maxEdge = max(recWidthPx, recHeightPx).coerceAtLeast(1)
        val scale = if (maxEdge > 720) 720f / maxEdge else 1f
        val prevW = (recWidthPx * scale).roundToInt().coerceAtLeast(64)
        val prevH = (recHeightPx * scale).roundToInt().coerceAtLeast(64)

        val frames = BannerBitmapRenderer.renderBannerFrames(
            context = requireContext(),
            banner = workingBanner,
            widthPx = prevW,
            heightPx = prevH,
            maxGifFrames = 30
        )
        previewFrames = frames
        previewFrameIdx = 0
        if (frames.isNotEmpty()) {
            binding.ivBannerPreview.setImageBitmap(frames[0].bitmap)
            if (frames.size > 1) {
                previewHandler.postDelayed(
                    gifAnimRunnable,
                    frames[0].delayMs.coerceIn(40, 500).toLong()
                )
            }
        }
    }

    private fun stopAndRecyclePreviewFrames() {
        previewHandler.removeCallbacks(gifAnimRunnable)
        if (_binding != null) {
            binding.ivBannerPreview.setImageDrawable(null)
        }
        previewFrames.forEach { frame ->
            runCatching {
                if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
            }
        }
        previewFrames = emptyList()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            syncFieldsFromUi()
        }
        outState.putString(STATE_BANNER_JSON, workingBanner.toJson().toString())
    }

    private fun syncFieldsFromUi() {
        workingBanner.title = binding.etBannerTitle.text?.toString()?.trim().orEmpty()
        workingBanner.subtitle = binding.etBannerSubtitle.text?.toString()?.trim().orEmpty()
        workingBanner.textSizeSp = binding.sliderTextSize.value
        workingBanner.showBorder = binding.switchBorder.isChecked
    }

    private fun setupColorSwatches() {
        val presets = listOf(
            Color.parseColor("#181B24") to Color.parseColor("#EF4444"),
            Color.parseColor("#0F172A") to Color.parseColor("#3B82F6"),
            Color.parseColor("#14291E") to Color.parseColor("#22C55E"),
            Color.parseColor("#2A1525") to Color.parseColor("#EC4899"),
            Color.parseColor("#261D0D") to Color.parseColor("#F59E0B"),
            Color.parseColor("#000000") to Color.WHITE
        )
        val density = resources.displayMetrics.density
        val size = (38 * density).toInt()
        val margin = (8 * density).toInt()

        binding.colorSwatchRow.removeAllViews()
        presets.forEach { (bg, accent) ->
            val swatch = View(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = margin
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(bg)
                    setStroke((3 * density).toInt(), accent)
                }
                setOnClickListener {
                    workingBanner.backgroundColor = bg
                    workingBanner.accentColor = accent
                    workingBanner.textColor = Color.WHITE
                    renderLivePreview()
                }
            }
            binding.colorSwatchRow.addView(swatch)
        }
    }

    override fun onDestroyView() {
        isPreviewDestroyed = true
        previewHandler.removeCallbacks(refreshPreviewDebounced)
        stopAndRecyclePreviewFrames()
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val REQUEST_KEY = "banner_editor_result"
        const val RESULT_FRAME_TYPE = "result_frame_type"
        const val RESULT_BANNER_JSON = "result_banner_json"
        private const val ARG_FRAME_TYPE = "arg_frame_type"
        private const val ARG_BANNER_JSON = "arg_banner_json"
        private const val ARG_REC_WIDTH = "arg_rec_width"
        private const val ARG_REC_HEIGHT = "arg_rec_height"
        private const val STATE_BANNER_JSON = "state_banner_json"

        fun newInstance(
            frameType: FrameType,
            banner: BannerConfig,
            recWidthPx: Int,
            recHeightPx: Int
        ): BannerEditorBottomSheet {
            return BannerEditorBottomSheet().apply {
                arguments = bundleOf(
                    ARG_FRAME_TYPE to frameType.name,
                    ARG_BANNER_JSON to banner.toJson().toString(),
                    ARG_REC_WIDTH to recWidthPx,
                    ARG_REC_HEIGHT to recHeightPx
                )
            }
        }
    }
}

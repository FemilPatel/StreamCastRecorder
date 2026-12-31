package com.streamcast.recorder.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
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

    private var currentPreviewBitmap: Bitmap? = null
    private var isPreviewDestroyed = false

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
                "",
                "",
                Color.parseColor("#181B24"),
                Color.WHITE,
                Color.parseColor("#EF4444")
            )
        }
        workingBanner.title = ""
        workingBanner.subtitle = ""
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
        binding.switchBorder.isChecked = workingBanner.showBorder

        updateAttachmentInfoFromUri()
        setupColorSwatches()
        renderLivePreview()

        binding.switchBorder.setOnCheckedChangeListener { _, isChecked ->
            workingBanner.showBorder = isChecked
            renderLivePreview()
        }

        binding.btnPickBannerImage.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/png", "image/jpeg", "image/webp"))
        }

        binding.btnClearBannerImage.setOnClickListener {
            workingBanner.imageUri = null
            updateAttachmentInfoFromUri()
            renderLivePreview()
        }

        binding.btnSaveBanner.setOnClickListener {
            workingBanner.title = ""
            workingBanner.subtitle = ""
            workingBanner.showBorder = binding.switchBorder.isChecked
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
        if (meta == null || !BannerBitmapRenderer.isSupportedMime(meta.mimeType)) {
            Toast.makeText(
                ctx,
                "Unsupported file. Please choose PNG, JPG, or WebP.",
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
            binding.tvBannerImageStatus.text = "No image selected"
            binding.tvBannerAspectHint.visibility = View.GONE
            return
        }

        val meta = BannerBitmapRenderer.inspectBannerImage(requireContext(), Uri.parse(uriStr))
        if (meta == null) {
            binding.tvBannerImageStatus.text = "Image attached (unable to read details)"
            binding.tvBannerAspectHint.visibility = View.GONE
            return
        }

        val formatLabel = meta.mimeType.substringAfter('/').uppercase()
        val dims = if (meta.width > 0 && meta.height > 0) "${meta.width}×${meta.height} px" else "Unknown size"
        val sizeText = BannerBitmapRenderer.formatFileSize(meta.sizeBytes)
        binding.tvBannerImageStatus.text = "Attached: ${meta.displayName} • $dims • $sizeText • $formatLabel"

        if (meta.width > 0 && meta.height > 0) {
            val targetAspect = recWidthPx.toFloat() / recHeightPx.toFloat()
            val imgAspect = meta.width.toFloat() / meta.height.toFloat()
            val diff = abs(targetAspect - imgAspect) / max(targetAspect, imgAspect)
            if (diff > 0.25f) {
                binding.tvBannerAspectHint.text =
                    "Note: Full image will fit inside ($recWidthPx×$recHeightPx) keeping its original " +
                        "${BannerBitmapRenderer.formatAspectRatio(meta.width, meta.height)} ratio."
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

    private fun renderLivePreview() {
        if (isPreviewDestroyed || _binding == null) return
        recyclePreviewBitmap()

        val maxEdge = max(recWidthPx, recHeightPx).coerceAtLeast(1)
        val scale = if (maxEdge > 720) 720f / maxEdge else 1f
        val prevW = (recWidthPx * scale).roundToInt().coerceAtLeast(64)
        val prevH = (recHeightPx * scale).roundToInt().coerceAtLeast(64)

        val bmp = BannerBitmapRenderer.renderBanner(
            context = requireContext(),
            banner = workingBanner,
            widthPx = prevW,
            heightPx = prevH
        )
        currentPreviewBitmap = bmp
        binding.ivBannerPreview.setImageBitmap(bmp)
    }

    private fun recyclePreviewBitmap() {
        if (_binding != null) {
            binding.ivBannerPreview.setImageDrawable(null)
        }
        currentPreviewBitmap?.let { bmp ->
            runCatching {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        currentPreviewBitmap = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (_binding != null) {
            workingBanner.showBorder = binding.switchBorder.isChecked
        }
        outState.putString(STATE_BANNER_JSON, workingBanner.toJson().toString())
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
        recyclePreviewBitmap()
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

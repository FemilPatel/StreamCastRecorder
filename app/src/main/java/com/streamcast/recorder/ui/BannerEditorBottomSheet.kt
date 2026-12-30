package com.streamcast.recorder.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.streamcast.recorder.databinding.BottomSheetBannerEditorBinding
import com.streamcast.recorder.model.BannerConfig
import com.streamcast.recorder.model.FrameType
import org.json.JSONObject

class BannerEditorBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetBannerEditorBinding? = null
    private val binding get() = _binding!!

    private lateinit var frameType: FrameType
    private lateinit var workingBanner: BannerConfig

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                requireContext().contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            workingBanner.imageUri = uri.toString()
            _binding?.tvBannerImageStatus?.text = "Image attached"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = requireArguments()
        val typeName = args.getString(ARG_FRAME_TYPE, FrameType.BANNER_1.name)
        frameType = runCatching { FrameType.valueOf(typeName) }.getOrDefault(FrameType.BANNER_1)

        val savedJson = savedInstanceState?.getString(STATE_BANNER_JSON)
            ?: args.getString(ARG_BANNER_JSON)
        workingBanner = if (savedJson != null) {
            BannerConfig.fromJson(JSONObject(savedJson))
        } else {
            BannerConfig("CHANNEL", "", Color.parseColor("#181B24"), Color.WHITE, Color.parseColor("#EF4444"))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetBannerEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.tvBannerTitleHeader.text = "Edit ${frameType.label}"
        binding.etBannerTitle.setText(workingBanner.title)
        binding.etBannerSubtitle.setText(workingBanner.subtitle)
        binding.sliderTextSize.value = workingBanner.textSizeSp.coerceIn(12f, 34f)
        binding.switchBorder.isChecked = workingBanner.showBorder
        binding.tvBannerImageStatus.text =
            if (workingBanner.imageUri != null) "Image attached" else "No image selected"

        setupColorSwatches()

        binding.btnPickBannerImage.setOnClickListener {
            pickImageLauncher.launch(arrayOf("image/*"))
        }

        binding.btnClearBannerImage.setOnClickListener {
            workingBanner.imageUri = null
            binding.tvBannerImageStatus.text = "No image selected"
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
                }
            }
            binding.colorSwatchRow.addView(swatch)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val REQUEST_KEY = "banner_editor_result"
        const val RESULT_FRAME_TYPE = "result_frame_type"
        const val RESULT_BANNER_JSON = "result_banner_json"
        private const val ARG_FRAME_TYPE = "arg_frame_type"
        private const val ARG_BANNER_JSON = "arg_banner_json"
        private const val STATE_BANNER_JSON = "state_banner_json"

        fun newInstance(frameType: FrameType, banner: BannerConfig): BannerEditorBottomSheet {
            return BannerEditorBottomSheet().apply {
                arguments = bundleOf(
                    ARG_FRAME_TYPE to frameType.name,
                    ARG_BANNER_JSON to banner.toJson().toString()
                )
            }
        }
    }
}

package com.streamcast.recorder.data

import android.content.Context
import com.streamcast.recorder.model.BannerConfig
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation

class LayoutRepository(context: Context) {

    private val prefs = context.getSharedPreferences("streamcast_layouts", Context.MODE_PRIVATE)

    fun getSelectedOrientation(): VideoOrientation {
        val raw = prefs.getString(KEY_ORIENTATION, VideoOrientation.LANDSCAPE.name)
        return runCatching { VideoOrientation.valueOf(raw ?: "") }
            .getOrDefault(VideoOrientation.LANDSCAPE)
    }

    fun setSelectedOrientation(orientation: VideoOrientation) {
        prefs.edit().putString(KEY_ORIENTATION, orientation.name).apply()
    }

    fun loadConfig(orientation: VideoOrientation): StreamLayoutConfig {
        val key = keyFor(orientation)
        val raw = prefs.getString(key, null) ?: return StreamLayoutConfig.defaultConfig(orientation)
        return runCatching { StreamLayoutConfig.fromJsonString(raw) }
            .getOrElse { StreamLayoutConfig.defaultConfig(orientation) }
    }

    fun saveConfig(config: StreamLayoutConfig) {
        prefs.edit()
            .putString(KEY_ORIENTATION, config.orientation.name)
            .putString(keyFor(config.orientation), config.toJsonString())
            .apply()
    }

    fun updateBannerAcrossOrientations(type: FrameType, banner: BannerConfig) {
        VideoOrientation.values().forEach { orientation ->
            val cfg = loadConfig(orientation)
            cfg.banners[type] = banner.copyBanner()
            prefs.edit().putString(keyFor(orientation), cfg.toJsonString()).apply()
        }
    }

    private fun keyFor(orientation: VideoOrientation): String {
        return "layout_${orientation.name.lowercase()}"
    }

    companion object {
        private const val KEY_ORIENTATION = "selected_orientation"
    }
}

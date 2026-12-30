package com.streamcast.recorder.model

import android.graphics.Color
import org.json.JSONObject

enum class FrameType(val label: String, val defaultColor: Int) {
    SCREEN("Screen Share", Color.parseColor("#84CC16")),
    CAMERA("Front Camera", Color.parseColor("#22C55E")),
    BANNER_1("Banner 1 (Side)", Color.parseColor("#EF4444")),
    BANNER_2("Banner 2 (Bottom)", Color.parseColor("#EF4444"))
}

enum class ScaleMode(val label: String) {
    CROP("Fill (Crop)"),
    FIT("Fit Inside")
}

enum class VideoOrientation(val label: String) {
    LANDSCAPE("Landscape (16:9)"),
    PORTRAIT("Portrait (9:16)")
}

enum class LayoutPreset(val label: String) {
    STREAMER_DEFAULT("Streamer Frame (Default)"),
    PIP_OVERLAY("Picture-in-Picture"),
    SIDE_BY_SIDE("Side by Side")
}

data class NormalizedRect(
    var x: Float,
    var y: Float,
    var width: Float,
    var height: Float
) {
    fun clamp(minSize: Float = 0.08f) {
        width = width.coerceIn(minSize, 1f)
        height = height.coerceIn(minSize, 1f)
        x = x.coerceIn(0f, 1f - width)
        y = y.coerceIn(0f, 1f - height)
    }

    fun copyRect(): NormalizedRect = NormalizedRect(x, y, width, height)

    fun toJson(): JSONObject = JSONObject().apply {
        put("x", x.toDouble())
        put("y", y.toDouble())
        put("width", width.toDouble())
        put("height", height.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject): NormalizedRect {
            return NormalizedRect(
                x = obj.optDouble("x", 0.0).toFloat(),
                y = obj.optDouble("y", 0.0).toFloat(),
                width = obj.optDouble("width", 0.5).toFloat(),
                height = obj.optDouble("height", 0.5).toFloat()
            ).apply { clamp() }
        }
    }
}

data class FrameConfig(
    val type: FrameType,
    var rect: NormalizedRect,
    var visible: Boolean = true,
    var zOrder: Int,
    var scaleMode: ScaleMode = ScaleMode.CROP
) {
    fun copyConfig(): FrameConfig = FrameConfig(
        type = type,
        rect = rect.copyRect(),
        visible = visible,
        zOrder = zOrder,
        scaleMode = scaleMode
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type.name)
        put("rect", rect.toJson())
        put("visible", visible)
        put("zOrder", zOrder)
        put("scaleMode", scaleMode.name)
    }

    companion object {
        fun fromJson(obj: JSONObject): FrameConfig {
            val type = FrameType.valueOf(obj.getString("type"))
            val rect = NormalizedRect.fromJson(obj.getJSONObject("rect"))
            val visible = obj.optBoolean("visible", true)
            val zOrder = obj.optInt("zOrder", type.ordinal)
            val scaleMode = runCatching {
                ScaleMode.valueOf(obj.optString("scaleMode", ScaleMode.CROP.name))
            }.getOrDefault(ScaleMode.CROP)
            return FrameConfig(type, rect, visible, zOrder, scaleMode)
        }
    }
}

data class BannerConfig(
    var title: String,
    var subtitle: String,
    var backgroundColor: Int,
    var textColor: Int,
    var accentColor: Int,
    var imageUri: String? = null,
    var textSizeSp: Float = 18f,
    var showBorder: Boolean = true
) {
    fun copyBanner(): BannerConfig = copy()

    fun toJson(): JSONObject = JSONObject().apply {
        put("title", title)
        put("subtitle", subtitle)
        put("backgroundColor", backgroundColor)
        put("textColor", textColor)
        put("accentColor", accentColor)
        put("imageUri", imageUri ?: JSONObject.NULL)
        put("textSizeSp", textSizeSp.toDouble())
        put("showBorder", showBorder)
    }

    companion object {
        fun fromJson(obj: JSONObject): BannerConfig {
            val rawUri = obj.opt("imageUri")
            val uri = if (rawUri == null || rawUri == JSONObject.NULL) null else rawUri.toString()
            return BannerConfig(
                title = obj.optString("title", "STREAM BANNER"),
                subtitle = obj.optString("subtitle", ""),
                backgroundColor = obj.optInt("backgroundColor", Color.parseColor("#1A1D26")),
                textColor = obj.optInt("textColor", Color.WHITE),
                accentColor = obj.optInt("accentColor", Color.parseColor("#EF4444")),
                imageUri = uri,
                textSizeSp = obj.optDouble("textSizeSp", 18.0).toFloat(),
                showBorder = obj.optBoolean("showBorder", true)
            )
        }
    }
}

data class StreamLayoutConfig(
    var orientation: VideoOrientation = VideoOrientation.LANDSCAPE,
    var resolutionShortSide: Int = 720,
    var fps: Int = 30,
    var recordScreenAudio: Boolean = true,
    var recordMic: Boolean = true,
    var minimizeOnStart: Boolean = true,
    var mirrorFrontCamera: Boolean = true,
    var canvasBgColor: Int = Color.parseColor("#0B0D12"),
    val frames: MutableMap<FrameType, FrameConfig> = mutableMapOf(),
    val banners: MutableMap<FrameType, BannerConfig> = mutableMapOf()
) {
    fun outputWidth(): Int {
        return if (orientation == VideoOrientation.LANDSCAPE) {
            if (resolutionShortSide >= 1080) 1920 else 1280
        } else {
            if (resolutionShortSide >= 1080) 1080 else 720
        }
    }

    fun outputHeight(): Int {
        return if (orientation == VideoOrientation.LANDSCAPE) {
            if (resolutionShortSide >= 1080) 1080 else 720
        } else {
            if (resolutionShortSide >= 1080) 1920 else 1280
        }
    }

    fun sortedVisibleFrames(): List<FrameConfig> {
        return frames.values
            .filter { it.visible }
            .sortedBy { it.zOrder }
    }

    fun deepCopy(): StreamLayoutConfig {
        return StreamLayoutConfig(
            orientation = orientation,
            resolutionShortSide = resolutionShortSide,
            fps = fps,
            recordScreenAudio = recordScreenAudio,
            recordMic = recordMic,
            minimizeOnStart = minimizeOnStart,
            mirrorFrontCamera = mirrorFrontCamera,
            canvasBgColor = canvasBgColor,
            frames = frames.mapValues { it.value.copyConfig() }.toMutableMap(),
            banners = banners.mapValues { it.value.copyBanner() }.toMutableMap()
        )
    }

    fun toJsonString(): String {
        val root = JSONObject()
        root.put("orientation", orientation.name)
        root.put("resolutionShortSide", resolutionShortSide)
        root.put("fps", fps)
        root.put("recordScreenAudio", recordScreenAudio)
        root.put("recordMic", recordMic)
        root.put("minimizeOnStart", minimizeOnStart)
        root.put("mirrorFrontCamera", mirrorFrontCamera)
        root.put("canvasBgColor", canvasBgColor)

        val framesObj = JSONObject()
        frames.forEach { (k, v) -> framesObj.put(k.name, v.toJson()) }
        root.put("frames", framesObj)

        val bannersObj = JSONObject()
        banners.forEach { (k, v) -> bannersObj.put(k.name, v.toJson()) }
        root.put("banners", bannersObj)

        return root.toString()
    }

    companion object {
        fun fromJsonString(json: String): StreamLayoutConfig {
            val root = JSONObject(json)
            val orientation = runCatching {
                VideoOrientation.valueOf(root.optString("orientation", VideoOrientation.LANDSCAPE.name))
            }.getOrDefault(VideoOrientation.LANDSCAPE)

            val config = defaultConfig(orientation)
            config.resolutionShortSide = root.optInt("resolutionShortSide", 720)
            config.fps = root.optInt("fps", 30)
            config.recordScreenAudio = root.optBoolean("recordScreenAudio", true)
            config.recordMic = root.optBoolean("recordMic", true)
            config.minimizeOnStart = root.optBoolean("minimizeOnStart", true)
            config.mirrorFrontCamera = root.optBoolean("mirrorFrontCamera", true)
            config.canvasBgColor = root.optInt("canvasBgColor", Color.parseColor("#0B0D12"))

            val framesObj = root.optJSONObject("frames")
            if (framesObj != null) {
                FrameType.values().forEach { type ->
                    framesObj.optJSONObject(type.name)?.let {
                        config.frames[type] = FrameConfig.fromJson(it)
                    }
                }
            }

            val bannersObj = root.optJSONObject("banners")
            if (bannersObj != null) {
                listOf(FrameType.BANNER_1, FrameType.BANNER_2).forEach { type ->
                    bannersObj.optJSONObject(type.name)?.let {
                        config.banners[type] = BannerConfig.fromJson(it)
                    }
                }
            }
            return config
        }

        fun defaultBanners(): MutableMap<FrameType, BannerConfig> {
            return mutableMapOf(
                FrameType.BANNER_1 to BannerConfig(
                    title = "CHANNEL",
                    subtitle = "Follow & Like",
                    backgroundColor = Color.parseColor("#181B24"),
                    textColor = Color.WHITE,
                    accentColor = Color.parseColor("#EF4444"),
                    textSizeSp = 18f,
                    showBorder = true
                ),
                FrameType.BANNER_2 to BannerConfig(
                    title = "LIVE GAMEPLAY / TUTORIAL",
                    subtitle = "Tap Edit Banner to customize text, color, or image",
                    backgroundColor = Color.parseColor("#181B24"),
                    textColor = Color.WHITE,
                    accentColor = Color.parseColor("#EF4444"),
                    textSizeSp = 18f,
                    showBorder = true
                )
            )
        }

        fun presetFrames(
            orientation: VideoOrientation,
            preset: LayoutPreset
        ): MutableMap<FrameType, FrameConfig> {
            return when (orientation) {
                VideoOrientation.LANDSCAPE -> when (preset) {
                    LayoutPreset.STREAMER_DEFAULT -> mutableMapOf(
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.14f, 0.0f, 0.86f, 0.80f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.0f, 0.0f, 0.14f, 0.78f),
                            visible = true,
                            zOrder = 1
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.0f, 0.78f, 0.14f, 0.22f),
                            visible = true,
                            zOrder = 2,
                            scaleMode = ScaleMode.CROP
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.14f, 0.80f, 0.86f, 0.20f),
                            visible = true,
                            zOrder = 3
                        )
                    )

                    LayoutPreset.PIP_OVERLAY -> mutableMapOf(
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.0f, 0.0f, 1.0f, 1.0f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.02f, 0.02f, 0.24f, 0.10f),
                            visible = false,
                            zOrder = 1
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.24f, 0.86f, 0.74f, 0.12f),
                            visible = true,
                            zOrder = 2
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.02f, 0.68f, 0.20f, 0.30f),
                            visible = true,
                            zOrder = 3,
                            scaleMode = ScaleMode.CROP
                        )
                    )

                    LayoutPreset.SIDE_BY_SIDE -> mutableMapOf(
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.28f, 0.0f, 0.72f, 0.84f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.0f, 0.0f, 0.28f, 0.48f),
                            visible = true,
                            zOrder = 1,
                            scaleMode = ScaleMode.CROP
                        ),
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.0f, 0.48f, 0.28f, 0.52f),
                            visible = true,
                            zOrder = 2
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.28f, 0.84f, 0.72f, 0.16f),
                            visible = true,
                            zOrder = 3
                        )
                    )
                }

                VideoOrientation.PORTRAIT -> when (preset) {
                    LayoutPreset.STREAMER_DEFAULT -> mutableMapOf(
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.0f, 0.0f, 1.0f, 0.09f),
                            visible = true,
                            zOrder = 1
                        ),
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.0f, 0.09f, 1.0f, 0.73f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.0f, 0.82f, 0.30f, 0.18f),
                            visible = true,
                            zOrder = 2,
                            scaleMode = ScaleMode.CROP
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.30f, 0.82f, 0.70f, 0.18f),
                            visible = true,
                            zOrder = 3
                        )
                    )

                    LayoutPreset.PIP_OVERLAY -> mutableMapOf(
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.0f, 0.0f, 1.0f, 1.0f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.04f, 0.02f, 0.92f, 0.08f),
                            visible = false,
                            zOrder = 1
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.04f, 0.74f, 0.28f, 0.20f),
                            visible = true,
                            zOrder = 2,
                            scaleMode = ScaleMode.CROP
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.34f, 0.82f, 0.62f, 0.12f),
                            visible = true,
                            zOrder = 3
                        )
                    )

                    LayoutPreset.SIDE_BY_SIDE -> mutableMapOf(
                        FrameType.SCREEN to FrameConfig(
                            FrameType.SCREEN,
                            NormalizedRect(0.0f, 0.0f, 1.0f, 0.68f),
                            visible = true,
                            zOrder = 0,
                            scaleMode = ScaleMode.FIT
                        ),
                        FrameType.CAMERA to FrameConfig(
                            FrameType.CAMERA,
                            NormalizedRect(0.0f, 0.68f, 0.45f, 0.32f),
                            visible = true,
                            zOrder = 1,
                            scaleMode = ScaleMode.CROP
                        ),
                        FrameType.BANNER_1 to FrameConfig(
                            FrameType.BANNER_1,
                            NormalizedRect(0.45f, 0.68f, 0.55f, 0.16f),
                            visible = true,
                            zOrder = 2
                        ),
                        FrameType.BANNER_2 to FrameConfig(
                            FrameType.BANNER_2,
                            NormalizedRect(0.45f, 0.84f, 0.55f, 0.16f),
                            visible = true,
                            zOrder = 3
                        )
                    )
                }
            }
        }

        fun defaultConfig(
            orientation: VideoOrientation = VideoOrientation.LANDSCAPE,
            preset: LayoutPreset = LayoutPreset.STREAMER_DEFAULT
        ): StreamLayoutConfig {
            return StreamLayoutConfig(
                orientation = orientation,
                frames = presetFrames(orientation, preset),
                banners = defaultBanners()
            )
        }
    }
}

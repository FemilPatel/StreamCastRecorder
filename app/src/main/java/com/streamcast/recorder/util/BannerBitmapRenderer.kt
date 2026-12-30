package com.streamcast.recorder.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.streamcast.recorder.model.BannerConfig
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object BannerBitmapRenderer {

    const val MAX_BANNER_FILE_BYTES: Long = 10L * 1024L * 1024L // 10 MB
    private const val MAX_GIF_FRAMES = 48

    data class BannerFrame(
        val bitmap: Bitmap,
        val delayMs: Int
    )

    data class BannerImageMetadata(
        val displayName: String,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
        val mimeType: String,
        val isGif: Boolean
    )

    fun formatAspectRatio(widthPx: Int, heightPx: Int): String {
        val w = widthPx.coerceAtLeast(1)
        val h = heightPx.coerceAtLeast(1)
        val g = gcd(w, h)
        val rw = w / g
        val rh = h / g

        val orientation = when {
            w == h -> "Square"
            w > h -> "Horizontal"
            else -> "Vertical"
        }

        return if (rw <= 20 && rh <= 20) {
            "$rw : $rh ($orientation)"
        } else if (w > h) {
            val ratio = String.format(Locale.US, "%.2f", w.toFloat() / h.toFloat())
            "$ratio : 1 ($orientation)"
        } else {
            val ratio = String.format(Locale.US, "%.2f", h.toFloat() / w.toFloat())
            "1 : $ratio ($orientation)"
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes < 0L) return "Unknown size"
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
            bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024f)
            else -> "$bytes B"
        }
    }

    fun isSupportedMime(mime: String?): Boolean {
        if (mime == null) return false
        val lower = mime.lowercase(Locale.US)
        return lower == "image/png" ||
            lower == "image/jpeg" ||
            lower == "image/jpg" ||
            lower == "image/webp" ||
            lower == "image/gif"
    }

    fun inspectBannerImage(context: Context, uri: Uri): BannerImageMetadata? {
        return runCatching {
            var displayName = "banner_image"
            var sizeBytes = -1L

            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }

            if (sizeBytes < 0L) {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0L) sizeBytes = afd.length
                }
            }

            val mime = context.contentResolver.getType(uri).orEmpty()
            val headerBytes = ByteArray(6)
            var readHeader = 0
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readHeader = stream.read(headerBytes)
            }
            val headerStr = if (readHeader >= 4) String(headerBytes, 0, readHeader, Charsets.US_ASCII) else ""
            val isGif = mime.equals("image/gif", ignoreCase = true) ||
                headerStr.startsWith("GIF8") ||
                displayName.endsWith(".gif", ignoreCase = true)

            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }

            val resolvedMime = when {
                isGif -> "image/gif"
                opts.outMimeType?.isNotBlank() == true -> opts.outMimeType
                else -> mime
            }

            BannerImageMetadata(
                displayName = displayName,
                width = opts.outWidth.coerceAtLeast(0),
                height = opts.outHeight.coerceAtLeast(0),
                sizeBytes = sizeBytes,
                mimeType = resolvedMime,
                isGif = isGif
            )
        }.getOrNull()
    }

    fun renderBanner(
        context: Context,
        banner: BannerConfig,
        widthPx: Int,
        heightPx: Int
    ): Bitmap {
        return renderBannerFrames(context, banner, widthPx, heightPx, maxGifFrames = 1)
            .first().bitmap
    }

    fun renderBannerFrames(
        context: Context,
        banner: BannerConfig,
        widthPx: Int,
        heightPx: Int,
        maxGifFrames: Int = MAX_GIF_FRAMES
    ): List<BannerFrame> {
        val w = widthPx.coerceAtLeast(64)
        val h = heightPx.coerceAtLeast(64)
        val uriStr = banner.imageUri

        if (uriStr != null && maxGifFrames > 1) {
            val uri = Uri.parse(uriStr)
            val meta = inspectBannerImage(context, uri)
            if (meta?.isGif == true && (meta.sizeBytes <= 0L || meta.sizeBytes <= MAX_BANNER_FILE_BYTES)) {
                val movie = loadMovie(context, uri)
                if (movie != null && movie.duration() > 0 && movie.width() > 0 && movie.height() > 0) {
                    val totalDur = movie.duration()
                    val stepMs = max(50, ceil(totalDur.toDouble() / maxGifFrames).toInt())
                    val frames = mutableListOf<BannerFrame>()
                    var t = 0
                    while (t < totalDur && frames.size < maxGifFrames) {
                        val bmp = renderBannerWithDrawer(w, h, banner) { canvas, dst ->
                            movie.setTime(t)
                            drawMovieCenterCrop(canvas, movie, dst)
                        }
                        val delay = min(stepMs, (totalDur - t).coerceAtLeast(50))
                        frames.add(BannerFrame(bmp, delay))
                        t += stepMs
                    }
                    if (frames.isNotEmpty()) return frames
                }
            }
        }

        val userImage = uriStr?.let { loadScaledBitmap(context, Uri.parse(it), w, h) }
        val bmp = renderBannerWithDrawer(
            w = w,
            h = h,
            banner = banner,
            imageDrawer = if (userImage != null) {
                { canvas, dst -> drawCenterCrop(canvas, userImage, dst) }
            } else {
                null
            }
        )
        userImage?.recycle()
        return listOf(BannerFrame(bmp, 0))
    }

    private fun renderBannerWithDrawer(
        w: Int,
        h: Int,
        banner: BannerConfig,
        imageDrawer: ((Canvas, RectF) -> Unit)?
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = banner.backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val isVertical = h > w * 1.15f
        val padding = max(8f, min(w, h) * 0.08f)

        var textLeft = padding
        var textTop = padding
        val textRight = w - padding
        val textBottom = h - padding

        if (imageDrawer != null) {
            val hasText = banner.title.isNotBlank() || banner.subtitle.isNotBlank()
            if (!hasText) {
                imageDrawer(canvas, RectF(0f, 0f, w.toFloat(), h.toFloat()))
            } else if (isVertical) {
                val imgHeight = min(h * 0.36f, w - padding * 2)
                val imgRect = RectF(padding, padding, w - padding, padding + imgHeight)
                imageDrawer(canvas, imgRect)
                textTop = imgRect.bottom + padding
            } else {
                val imgSize = h - padding * 2
                val imgRect = RectF(padding, padding, padding + imgSize, h - padding)
                imageDrawer(canvas, imgRect)
                textLeft = imgRect.right + padding
            }
        }

        val availWidth = (textRight - textLeft).toInt().coerceAtLeast(16)
        val availHeight = (textBottom - textTop).toInt().coerceAtLeast(16)

        val scaleFactor = min(w, h).coerceAtLeast(80) / 140f
        val titleSizePx = (banner.textSizeSp * scaleFactor).coerceIn(14f, 64f)
        val subSizePx = (titleSizePx * 0.68f).coerceIn(11f, 40f)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = banner.textColor
            textSize = titleSizePx
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = banner.textColor
            alpha = 210
            textSize = subSizePx
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }

        val alignment = if (isVertical) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL

        val titleLayout = if (banner.title.isNotBlank()) {
            StaticLayout.Builder.obtain(banner.title, 0, banner.title.length, titlePaint, availWidth)
                .setAlignment(alignment)
                .setMaxLines(if (isVertical) 4 else 2)
                .build()
        } else null

        val subLayout = if (banner.subtitle.isNotBlank()) {
            StaticLayout.Builder.obtain(banner.subtitle, 0, banner.subtitle.length, subPaint, availWidth)
                .setAlignment(alignment)
                .setMaxLines(if (isVertical) 4 else 2)
                .build()
        } else null

        val totalTextHeight = (titleLayout?.height ?: 0) +
            (if (titleLayout != null && subLayout != null) (padding * 0.4f).toInt() else 0) +
            (subLayout?.height ?: 0)

        var currentY = textTop + ((availHeight - totalTextHeight).coerceAtLeast(0) / 2f)

        if (titleLayout != null) {
            canvas.save()
            canvas.translate(textLeft, currentY)
            titleLayout.draw(canvas)
            canvas.restore()
            currentY += titleLayout.height + padding * 0.4f
        }

        if (subLayout != null) {
            canvas.save()
            canvas.translate(textLeft, currentY)
            subLayout.draw(canvas)
            canvas.restore()
        }

        if (banner.showBorder) {
            val strokeWidth = max(3f, min(w, h) * 0.025f)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = banner.accentColor
                style = Paint.Style.STROKE
                this.strokeWidth = strokeWidth
            }
            val half = strokeWidth / 2f
            canvas.drawRect(half, half, w - half, h - half, borderPaint)
        }

        return bitmap
    }

    @Suppress("DEPRECATION")
    private fun loadMovie(context: Context, uri: Uri): Movie? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                Movie.decodeStream(stream)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun drawMovieCenterCrop(canvas: Canvas, movie: Movie, dst: RectF) {
        val mw = movie.width().toFloat().coerceAtLeast(1f)
        val mh = movie.height().toFloat().coerceAtLeast(1f)
        val scale = max(dst.width() / mw, dst.height() / mh)
        val drawnW = mw * scale
        val drawnH = mh * scale
        val left = dst.left + (dst.width() - drawnW) / 2f
        val top = dst.top + (dst.height() - drawnH) / 2f

        canvas.save()
        canvas.clipRect(dst)
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        movie.draw(canvas, 0f, 0f)
        canvas.restore()
    }

    private fun drawCenterCrop(canvas: Canvas, src: Bitmap, dst: RectF) {
        val srcRatio = src.width.toFloat() / src.height.coerceAtLeast(1)
        val dstRatio = dst.width() / dst.height().coerceAtLeast(1f)
        val srcRect = if (srcRatio > dstRatio) {
            val newW = (src.height * dstRatio).toInt()
            val left = (src.width - newW) / 2
            Rect(left, 0, left + newW, src.height)
        } else {
            val newH = (src.width / dstRatio).toInt()
            val top = (src.height - newH) / 2
            Rect(0, top, src.width, top + newH)
        }
        canvas.drawBitmap(src, srcRect, dst, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    private fun loadScaledBitmap(context: Context, uri: Uri, reqW: Int, reqH: Int): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            var sample = 1
            while (opts.outWidth / sample > reqW * 2 || opts.outHeight / sample > reqH * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        }.getOrNull()
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = abs(a)
        var y = abs(b)
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return x.coerceAtLeast(1)
    }
}

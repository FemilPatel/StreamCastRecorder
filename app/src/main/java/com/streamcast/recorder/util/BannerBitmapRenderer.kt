package com.streamcast.recorder.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.provider.OpenableColumns
import com.streamcast.recorder.model.BannerConfig
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object BannerBitmapRenderer {

    const val MAX_BANNER_FILE_BYTES: Long = 10L * 1024L * 1024L // 10 MB

    data class BannerImageMetadata(
        val displayName: String,
        val width: Int,
        val height: Int,
        val sizeBytes: Long,
        val mimeType: String
    )

    data class FitBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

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
            lower == "image/webp"
    }

    /**
     * Computes centered fit-inside bounds that display the entire source image
     * without cropping or distortion while preserving the original aspect ratio.
     */
    internal fun computeFitBounds(
        srcWidth: Int,
        srcHeight: Int,
        dstLeft: Float,
        dstTop: Float,
        dstRight: Float,
        dstBottom: Float
    ): FitBounds {
        val sw = srcWidth.coerceAtLeast(1).toFloat()
        val sh = srcHeight.coerceAtLeast(1).toFloat()
        val dw = (dstRight - dstLeft).coerceAtLeast(1f)
        val dh = (dstBottom - dstTop).coerceAtLeast(1f)

        val scale = min(dw / sw, dh / sh)
        val drawW = sw * scale
        val drawH = sh * scale
        val left = dstLeft + (dw - drawW) / 2f
        val top = dstTop + (dh - drawH) / 2f
        return FitBounds(left, top, left + drawW, top + drawH)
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
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }

            val resolvedMime = if (opts.outMimeType?.isNotBlank() == true) opts.outMimeType else mime

            BannerImageMetadata(
                displayName = displayName,
                width = opts.outWidth.coerceAtLeast(0),
                height = opts.outHeight.coerceAtLeast(0),
                sizeBytes = sizeBytes,
                mimeType = resolvedMime
            )
        }.getOrNull()
    }

    fun renderBanner(
        context: Context,
        banner: BannerConfig,
        widthPx: Int,
        heightPx: Int
    ): Bitmap {
        val w = widthPx.coerceAtLeast(64)
        val h = heightPx.coerceAtLeast(64)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // Background behind letterboxed margins (if image aspect differs from banner box)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = banner.backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val strokeWidth = if (banner.showBorder) max(3f, min(w, h) * 0.025f) else 0f
        val inset = strokeWidth

        // Display only the full uploaded banner image, fitted inside without cropping or distortion
        val userImage = banner.imageUri?.let { loadScaledBitmap(context, Uri.parse(it), w, h) }
        if (userImage != null) {
            val fit = computeFitBounds(
                srcWidth = userImage.width,
                srcHeight = userImage.height,
                dstLeft = inset,
                dstTop = inset,
                dstRight = w - inset,
                dstBottom = h - inset
            )
            val dstRect = RectF(fit.left, fit.top, fit.right, fit.bottom)
            canvas.drawBitmap(userImage, null, dstRect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            userImage.recycle()
        }

        if (banner.showBorder) {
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

    fun loadScaledBitmap(context: Context, uri: Uri, reqW: Int, reqH: Int): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            while (opts.outWidth / sample > reqW * 2 && opts.outHeight / sample > reqH * 2) {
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

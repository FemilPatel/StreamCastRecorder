package com.streamcast.recorder.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.streamcast.recorder.model.BannerConfig
import kotlin.math.max
import kotlin.math.min

object BannerBitmapRenderer {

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

        // Background
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = banner.backgroundColor
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Optional image/logo
        val userImage = banner.imageUri?.let { loadScaledBitmap(context, Uri.parse(it), w, h) }
        val isVertical = h > w * 1.15f
        val padding = max(8f, min(w, h) * 0.08f)

        var textLeft = padding
        var textTop = padding
        var textRight = w - padding
        var textBottom = h - padding

        if (userImage != null) {
            val hasText = banner.title.isNotBlank() || banner.subtitle.isNotBlank()
            if (!hasText) {
                drawCenterCrop(canvas, userImage, RectF(0f, 0f, w.toFloat(), h.toFloat()))
            } else if (isVertical) {
                val imgHeight = min(h * 0.36f, w - padding * 2)
                val imgRect = RectF(padding, padding, w - padding, padding + imgHeight)
                drawCenterCrop(canvas, userImage, imgRect)
                textTop = imgRect.bottom + padding
            } else {
                val imgSize = h - padding * 2
                val imgRect = RectF(padding, padding, padding + imgSize, h - padding)
                drawCenterCrop(canvas, userImage, imgRect)
                textLeft = imgRect.right + padding
            }
            userImage.recycle()
        }

        val availWidth = (textRight - textLeft).toInt().coerceAtLeast(16)
        val availHeight = (textBottom - textTop).toInt().coerceAtLeast(16)

        // Scale text relative to banner size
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

        // Border accent matching the diagram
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
}

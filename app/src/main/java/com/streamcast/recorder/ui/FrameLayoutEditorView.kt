package com.streamcast.recorder.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.streamcast.recorder.model.FrameConfig
import com.streamcast.recorder.model.FrameType
import com.streamcast.recorder.model.StreamLayoutConfig
import com.streamcast.recorder.model.VideoOrientation
import com.streamcast.recorder.util.BannerBitmapRenderer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class FrameLayoutEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var layoutConfig: StreamLayoutConfig = StreamLayoutConfig.defaultConfig()
        set(value) {
            field = value
            invalidate()
        }

    var selectedFrame: FrameType = FrameType.SCREEN
        set(value) {
            field = value
            invalidate()
        }

    var isLocked: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var onFrameSelected: ((FrameType) -> Unit)? = null
    var onLayoutChanged: ((StreamLayoutConfig) -> Unit)? = null

    private val canvasRect = RectF()
    private val density = resources.displayMetrics.density
    private val handleRadius = 11f * density
    private val handleHitRadius = 24f * density
    private val snapThreshold = 0.018f
    private val minFrameSize = 0.08f

    private val bannerBitmapCache = mutableMapOf<FrameType, Pair<String, Bitmap?>>()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var dragMode = DragMode.NONE
    private var activeType: FrameType? = null
    private var downX = 0f
    private var downY = 0f
    private var startRectX = 0f
    private var startRectY = 0f
    private var startRectW = 0f
    private var startRectH = 0f
    private var snapGuideX: Float? = null
    private var snapGuideY: Float? = null

    private val outerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val canvasBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#11131A")
        style = Paint.Style.FILL
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E2433")
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val frameFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val frameBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }

    private val snapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#60A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }

    private val titleTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val subTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 10.5f * density
    }

    private enum class DragMode {
        NONE, MOVE, RESIZE_TL, RESIZE_TR, RESIZE_BL, RESIZE_BR
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeCanvasRect()
    }

    private fun computeCanvasRect() {
        val pad = 14f * density
        val availW = (width - pad * 2).coerceAtLeast(100f)
        val availH = (height - pad * 2).coerceAtLeast(100f)
        val targetAspect = if (layoutConfig.orientation == VideoOrientation.LANDSCAPE) {
            16f / 9f
        } else {
            9f / 16f
        }
        val boxAspect = availW / availH
        val drawW: Float
        val drawH: Float
        if (boxAspect > targetAspect) {
            drawH = availH
            drawW = drawH * targetAspect
        } else {
            drawW = availW
            drawH = drawW / targetAspect
        }
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f
        canvasRect.set(left, top, left + drawW, top + drawH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        computeCanvasRect()

        // Canvas background + subtle 4x4 grid
        canvas.drawRect(canvasRect, canvasBgPaint)
        for (i in 1..3) {
            val gx = canvasRect.left + canvasRect.width() * (i / 4f)
            val gy = canvasRect.top + canvasRect.height() * (i / 4f)
            canvas.drawLine(gx, canvasRect.top, gx, canvasRect.bottom, gridPaint)
            canvas.drawLine(canvasRect.left, gy, canvasRect.right, gy, gridPaint)
        }

        // Draw frames in z-order
        val ordered = layoutConfig.sortedVisibleFrames()
        for (frame in ordered) {
            drawFrame(canvas, frame)
        }

        // Outer blue border ("entire screen record")
        canvas.drawRect(canvasRect, outerBorderPaint)

        // Snap guide lines while dragging
        snapGuideX?.let { nx ->
            val sx = canvasRect.left + nx * canvasRect.width()
            canvas.drawLine(sx, canvasRect.top, sx, canvasRect.bottom, snapPaint)
        }
        snapGuideY?.let { ny ->
            val sy = canvasRect.top + ny * canvasRect.height()
            canvas.drawLine(canvasRect.left, sy, canvasRect.right, sy, snapPaint)
        }

        // Draw corner resize handles on the selected visible frame
        val sel = layoutConfig.frames[selectedFrame]
        if (sel != null && sel.visible && !isLocked) {
            val r = toScreenRect(sel)
            val corners = listOf(
                r.left to r.top,
                r.right to r.top,
                r.left to r.bottom,
                r.right to r.bottom
            )
            for ((cx, cy) in corners) {
                canvas.drawCircle(cx, cy, handleRadius, handlePaint)
                canvas.drawCircle(cx, cy, handleRadius, handleStrokePaint)
            }
        }
    }

    private fun drawFrame(canvas: Canvas, frame: FrameConfig) {
        val r = toScreenRect(frame)
        val isSelected = frame.type == selectedFrame

        when (frame.type) {
            FrameType.BANNER_1, FrameType.BANNER_2 -> {
                val banner = layoutConfig.banners[frame.type]
                frameFillPaint.color = banner?.backgroundColor ?: Color.parseColor("#181B24")
                canvas.drawRect(r, frameFillPaint)

                val imageUri = banner?.imageUri
                val previewBmp = getCachedBannerBitmap(frame.type, imageUri)
                if (previewBmp != null && !previewBmp.isRecycled) {
                    val strokePx = (if (isSelected) 3f else 2f) * density
                    val fit = BannerBitmapRenderer.computeFitBounds(
                        srcWidth = previewBmp.width,
                        srcHeight = previewBmp.height,
                        dstLeft = r.left + strokePx,
                        dstTop = r.top + strokePx,
                        dstRight = r.right - strokePx,
                        dstBottom = r.bottom - strokePx
                    )
                    canvas.save()
                    canvas.clipRect(r)
                    canvas.drawBitmap(
                        previewBmp,
                        null,
                        RectF(fit.left, fit.top, fit.right, fit.bottom),
                        bitmapPaint
                    )
                    canvas.restore()
                } else {
                    titleTextPaint.color = Color.parseColor("#CBD5E1")
                    drawCenteredLabel(
                        canvas,
                        r,
                        "${frame.type.label}\nTap Edit to upload image",
                        titleTextPaint
                    )
                }

                frameBorderPaint.color = if (isSelected) Color.WHITE else (banner?.accentColor ?: frame.type.defaultColor)
                frameBorderPaint.strokeWidth = (if (isSelected) 3f else 2f) * density
                canvas.drawRect(r, frameBorderPaint)
            }

            FrameType.SCREEN -> {
                frameFillPaint.color = Color.parseColor("#243318")
                canvas.drawRect(r, frameFillPaint)
                frameBorderPaint.color = if (isSelected) Color.WHITE else frame.type.defaultColor
                frameBorderPaint.strokeWidth = (if (isSelected) 3f else 2f) * density
                canvas.drawRect(r, frameBorderPaint)
                titleTextPaint.color = Color.parseColor("#ECFCCB")
                val label = "Screen Share\n(Shown on your phone)"
                drawCenteredLabel(canvas, r, label, titleTextPaint)
            }

            FrameType.CAMERA -> {
                frameFillPaint.color = Color.parseColor("#143322")
                canvas.drawRect(r, frameFillPaint)
                frameBorderPaint.color = if (isSelected) Color.WHITE else frame.type.defaultColor
                frameBorderPaint.strokeWidth = (if (isSelected) 3f else 2f) * density
                canvas.drawRect(r, frameBorderPaint)
                titleTextPaint.color = Color.parseColor("#DCFCE7")
                drawCenteredLabel(canvas, r, "Front\nCamera", titleTextPaint)
            }
        }
    }

    private fun drawCenteredLabel(canvas: Canvas, rect: RectF, text: String, paint: TextPaint) {
        val pad = 6f * density
        val availW = (rect.width() - pad * 2).toInt().coerceAtLeast(12)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, availW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(4)
            .build()
        canvas.save()
        canvas.clipRect(rect)
        val dy = rect.top + ((rect.height() - layout.height) / 2f).coerceAtLeast(pad)
        canvas.translate(rect.left + pad, dy)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun toScreenRect(frame: FrameConfig): RectF {
        return RectF(
            canvasRect.left + frame.rect.x * canvasRect.width(),
            canvasRect.top + frame.rect.y * canvasRect.height(),
            canvasRect.left + (frame.rect.x + frame.rect.width) * canvasRect.width(),
            canvasRect.top + (frame.rect.y + frame.rect.height) * canvasRect.height()
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isLocked) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                snapGuideX = null
                snapGuideY = null

                // 1. Check corner handles of currently selected frame first
                val sel = layoutConfig.frames[selectedFrame]
                if (sel != null && sel.visible) {
                    val sr = toScreenRect(sel)
                    val mode = hitTestHandles(event.x, event.y, sr)
                    if (mode != DragMode.NONE) {
                        beginDrag(sel, mode)
                        return true
                    }
                }

                // 2. Check frame bodies in reverse z-order (topmost first)
                val hit = layoutConfig.sortedVisibleFrames().asReversed().firstOrNull {
                    toScreenRect(it).contains(event.x, event.y)
                }
                if (hit != null) {
                    if (selectedFrame != hit.type) {
                        selectedFrame = hit.type
                        onFrameSelected?.invoke(hit.type)
                    }
                    beginDrag(hit, DragMode.MOVE)
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val type = activeType ?: return false
                val frame = layoutConfig.frames[type] ?: return false
                if (canvasRect.width() <= 0f || canvasRect.height() <= 0f) return false

                val dx = (event.x - downX) / canvasRect.width()
                val dy = (event.y - downY) / canvasRect.height()
                snapGuideX = null
                snapGuideY = null

                val candidatesX = collectSnapEdgesX(exclude = type)
                val candidatesY = collectSnapEdgesY(exclude = type)

                when (dragMode) {
                    DragMode.MOVE -> {
                        var nx = (startRectX + dx).coerceIn(0f, 1f - startRectW)
                        var ny = (startRectY + dy).coerceIn(0f, 1f - startRectH)

                        // Snap left or right edge
                        findNearestSnap(nx, candidatesX)?.let {
                            nx = it
                            snapGuideX = it
                        } ?: findNearestSnap(nx + startRectW, candidatesX)?.let {
                            nx = (it - startRectW).coerceIn(0f, 1f - startRectW)
                            snapGuideX = it
                        }

                        // Snap top or bottom edge
                        findNearestSnap(ny, candidatesY)?.let {
                            ny = it
                            snapGuideY = it
                        } ?: findNearestSnap(ny + startRectH, candidatesY)?.let {
                            ny = (it - startRectH).coerceIn(0f, 1f - startRectH)
                            snapGuideY = it
                        }

                        frame.rect.x = nx
                        frame.rect.y = ny
                        frame.rect.width = startRectW
                        frame.rect.height = startRectH
                    }

                    DragMode.RESIZE_TL -> {
                        var newLeft = (startRectX + dx).coerceIn(0f, startRectX + startRectW - minFrameSize)
                        var newTop = (startRectY + dy).coerceIn(0f, startRectY + startRectH - minFrameSize)
                        findNearestSnap(newLeft, candidatesX)?.let {
                            if (startRectX + startRectW - it >= minFrameSize) {
                                newLeft = it
                                snapGuideX = it
                            }
                        }
                        findNearestSnap(newTop, candidatesY)?.let {
                            if (startRectY + startRectH - it >= minFrameSize) {
                                newTop = it
                                snapGuideY = it
                            }
                        }
                        frame.rect.x = newLeft
                        frame.rect.y = newTop
                        frame.rect.width = (startRectX + startRectW) - newLeft
                        frame.rect.height = (startRectY + startRectH) - newTop
                    }

                    DragMode.RESIZE_TR -> {
                        var newRight = (startRectX + startRectW + dx).coerceIn(startRectX + minFrameSize, 1f)
                        var newTop = (startRectY + dy).coerceIn(0f, startRectY + startRectH - minFrameSize)
                        findNearestSnap(newRight, candidatesX)?.let {
                            if (it - startRectX >= minFrameSize) {
                                newRight = it
                                snapGuideX = it
                            }
                        }
                        findNearestSnap(newTop, candidatesY)?.let {
                            if (startRectY + startRectH - it >= minFrameSize) {
                                newTop = it
                                snapGuideY = it
                            }
                        }
                        frame.rect.x = startRectX
                        frame.rect.y = newTop
                        frame.rect.width = newRight - startRectX
                        frame.rect.height = (startRectY + startRectH) - newTop
                    }

                    DragMode.RESIZE_BL -> {
                        var newLeft = (startRectX + dx).coerceIn(0f, startRectX + startRectW - minFrameSize)
                        var newBottom = (startRectY + startRectH + dy).coerceIn(startRectY + minFrameSize, 1f)
                        findNearestSnap(newLeft, candidatesX)?.let {
                            if (startRectX + startRectW - it >= minFrameSize) {
                                newLeft = it
                                snapGuideX = it
                            }
                        }
                        findNearestSnap(newBottom, candidatesY)?.let {
                            if (it - startRectY >= minFrameSize) {
                                newBottom = it
                                snapGuideY = it
                            }
                        }
                        frame.rect.x = newLeft
                        frame.rect.y = startRectY
                        frame.rect.width = (startRectX + startRectW) - newLeft
                        frame.rect.height = newBottom - startRectY
                    }

                    DragMode.RESIZE_BR -> {
                        var newRight = (startRectX + startRectW + dx).coerceIn(startRectX + minFrameSize, 1f)
                        var newBottom = (startRectY + startRectH + dy).coerceIn(startRectY + minFrameSize, 1f)
                        findNearestSnap(newRight, candidatesX)?.let {
                            if (it - startRectX >= minFrameSize) {
                                newRight = it
                                snapGuideX = it
                            }
                        }
                        findNearestSnap(newBottom, candidatesY)?.let {
                            if (it - startRectY >= minFrameSize) {
                                newBottom = it
                                snapGuideY = it
                            }
                        }
                        frame.rect.x = startRectX
                        frame.rect.y = startRectY
                        frame.rect.width = newRight - startRectX
                        frame.rect.height = newBottom - startRectY
                    }

                    DragMode.NONE -> Unit
                }

                frame.rect.clamp(minFrameSize)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode != DragMode.NONE) {
                    dragMode = DragMode.NONE
                    activeType = null
                    snapGuideX = null
                    snapGuideY = null
                    invalidate()
                    onLayoutChanged?.invoke(layoutConfig)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun beginDrag(frame: FrameConfig, mode: DragMode) {
        activeType = frame.type
        dragMode = mode
        startRectX = frame.rect.x
        startRectY = frame.rect.y
        startRectW = frame.rect.width
        startRectH = frame.rect.height
    }

    private fun hitTestHandles(x: Float, y: Float, r: RectF): DragMode {
        if (dist(x, y, r.left, r.top) <= handleHitRadius) return DragMode.RESIZE_TL
        if (dist(x, y, r.right, r.top) <= handleHitRadius) return DragMode.RESIZE_TR
        if (dist(x, y, r.left, r.bottom) <= handleHitRadius) return DragMode.RESIZE_BL
        if (dist(x, y, r.right, r.bottom) <= handleHitRadius) return DragMode.RESIZE_BR
        return DragMode.NONE
    }

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun collectSnapEdgesX(exclude: FrameType): List<Float> {
        val edges = mutableListOf(0f, 0.5f, 1f)
        layoutConfig.frames.values.forEach { f ->
            if (f.visible && f.type != exclude) {
                edges.add(f.rect.x)
                edges.add(f.rect.x + f.rect.width)
            }
        }
        return edges
    }

    private fun collectSnapEdgesY(exclude: FrameType): List<Float> {
        val edges = mutableListOf(0f, 0.5f, 1f)
        layoutConfig.frames.values.forEach { f ->
            if (f.visible && f.type != exclude) {
                edges.add(f.rect.y)
                edges.add(f.rect.y + f.rect.height)
            }
        }
        return edges
    }

    private fun getCachedBannerBitmap(type: FrameType, uriStr: String?): Bitmap? {
        if (uriStr.isNullOrBlank()) {
            bannerBitmapCache.remove(type)?.second?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            return null
        }
        val existing = bannerBitmapCache[type]
        if (existing != null && existing.first == uriStr && existing.second?.isRecycled != true) {
            return existing.second
        }
        existing?.second?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
        val loaded = BannerBitmapRenderer.loadScaledBitmap(context, Uri.parse(uriStr), 720, 720)
        bannerBitmapCache[type] = uriStr to loaded
        return loaded
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        bannerBitmapCache.values.forEach { (_, bmp) ->
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
        }
        bannerBitmapCache.clear()
    }

    private fun findNearestSnap(value: Float, candidates: List<Float>): Float? {
        var best: Float? = null
        var bestDist = snapThreshold
        for (c in candidates) {
            val d = abs(value - c)
            if (d < bestDist) {
                bestDist = d
                best = c
            }
        }
        return best
    }
}

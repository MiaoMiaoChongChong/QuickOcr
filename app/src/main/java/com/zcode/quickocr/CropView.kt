package com.zcode.quickocr

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 与 ImageView.FIT_CENTER 共用同一缩放比例，选区坐标始终相对截图计算。 */
internal class ImagePlacement(imageWidth: Int, imageHeight: Int, viewWidth: Int, viewHeight: Int) {
    private val scale = min(viewWidth.toFloat() / imageWidth, viewHeight.toFloat() / imageHeight)
    private val width = imageWidth * scale
    private val height = imageHeight * scale
    private val left = (viewWidth - width) / 2f
    private val top = (viewHeight - height) / 2f

    fun x(fraction: Float) = left + width * fraction
    fun y(fraction: Float) = top + height * fraction
    fun fractionX(x: Float) = ((x - left) / width).coerceIn(0f, 1f)
    fun fractionY(y: Float) = ((y - top) / height).coerceIn(0f, 1f)
}

/** 冻结画面上的精密选区视图：L 型角标 + 四边微调杠 + 拖拽三分网格与像素尺寸气泡。 */
internal class CropView(
    context: Context,
    bitmap: Bitmap,
    private val initialNormRect: RectF? = null
) : View(context) {

    private val imageWidth = bitmap.width
    private val imageHeight = bitmap.height
    private val sel = RectF()
    private val bounds = RectF()
    private var placement: ImagePlacement? = null
    private var mode = 0
    private var isDragging = false
    private var downX = 0f
    private var downY = 0f
    private var offX = 0f
    private var offY = 0f
    private var locked = false

    private val dp = resources.displayMetrics.density
    private val dim = Paint().apply { color = 0x73000000 }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFFFFFF.toInt()
        strokeWidth = 1.2f * dp
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x44FFFFFF
        strokeWidth = 1f * dp
    }
    private val handleShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66000000
        strokeWidth = 5.5f * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF4F8CFF.toInt()
        strokeWidth = 3.5f * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val edgeBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 3f * dp
        strokeCap = Paint.Cap.ROUND
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC141720.toInt()
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * dp
        typeface = Typeface.DEFAULT_BOLD
    }
    private val touchSlop = 32f * dp

    fun setLocked(value: Boolean) {
        locked = value
    }

    fun selectFullImage() {
        sel.set(bounds)
        isDragging = false
        invalidate()
    }

    fun normalizedSelection(): RectF? {
        val image = placement ?: return null
        return RectF(
            image.fractionX(sel.left), image.fractionY(sel.top),
            image.fractionX(sel.right), image.fractionY(sel.bottom)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (w <= 0 || h <= 0) return
        val norm = normalizedSelection() ?: initialNormRect ?: RectF(0.1f, 0.18f, 0.9f, 0.55f)
        val image = ImagePlacement(imageWidth, imageHeight, w, h)
        placement = image
        bounds.set(image.x(0f), image.y(0f), image.x(1f), image.y(1f))
        sel.set(image.x(norm.left), image.y(norm.top), image.x(norm.right), image.y(norm.bottom))
        isDragging = false
    }

    fun hitsSelection(x: Float, y: Float): Boolean = hitTest(x, y) != 0

    private fun hitTest(x: Float, y: Float): Int {
        val horizontalSlop = min(touchSlop, sel.width() / 3f)
        val verticalSlop = min(touchSlop, sel.height() / 3f)
        val nearL = abs(x - sel.left) <= horizontalSlop
        val nearR = abs(x - sel.right) <= horizontalSlop
        val nearT = abs(y - sel.top) <= verticalSlop
        val nearB = abs(y - sel.bottom) <= verticalSlop
        if (nearL && nearT) return 6
        if (nearR && nearT) return 7
        if (nearL && nearB) return 8
        if (nearR && nearB) return 9
        val inV = x >= sel.left - touchSlop && x <= sel.right + touchSlop
        val inH = y >= sel.top - touchSlop && y <= sel.bottom + touchSlop
        if (nearL && inH) return 2
        if (nearR && inH) return 3
        if (nearT && inV) return 4
        if (nearB && inV) return 5
        if (sel.contains(x, y)) return 1
        return 0
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (locked) return true
        val b = bounds
        val x = e.x.coerceIn(b.left, b.right)
        val y = e.y.coerceIn(b.top, b.bottom)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!bounds.contains(e.x, e.y) && !hitsSelection(e.x, e.y)) return false
                downX = x
                downY = y
                mode = hitTest(x, y)
                isDragging = true
                if (mode == 0) sel.set(x, y, x, y)
                if (mode == 1) {
                    offX = x - sel.left
                    offY = y - sel.top
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 1) {
                    val curW = sel.width()
                    val curH = sel.height()
                    val nl = (x - offX).coerceIn(b.left, (b.right - curW).coerceAtLeast(b.left))
                    val nt = (y - offY).coerceIn(b.top, (b.bottom - curH).coerceAtLeast(b.top))
                    sel.set(nl, nt, nl + curW, nt + curH)
                    invalidate()
                    return true
                }
                when (mode) {
                    0 -> sel.set(min(x, downX), min(y, downY), max(x, downX), max(y, downY))
                    2 -> sel.left = x
                    3 -> sel.right = x
                    4 -> sel.top = y
                    5 -> sel.bottom = y
                    6 -> { sel.left = x; sel.top = y }
                    7 -> { sel.right = x; sel.top = y }
                    8 -> { sel.left = x; sel.bottom = y }
                    9 -> { sel.right = x; sel.bottom = y }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }

        if (mode != 1) {
            if (sel.left < b.left) sel.left = b.left
            if (sel.top < b.top) sel.top = b.top
            if (sel.right > b.right) sel.right = b.right
            if (sel.bottom > b.bottom) sel.bottom = b.bottom
            if (sel.left > sel.right) { val t = sel.left; sel.left = sel.right; sel.right = t }
            if (sel.top > sel.bottom) { val t = sel.top; sel.top = sel.bottom; sel.bottom = t }

            val minSize = min(48f * dp, min(b.width(), b.height()))
            if (sel.width() < minSize) {
                when (mode) {
                    2, 6, 8 -> sel.left = (sel.right - minSize).coerceAtLeast(b.left)
                    3, 7, 9 -> sel.right = (sel.left + minSize).coerceAtMost(b.right)
                    0 -> if (x < downX) {
                        sel.left = (sel.right - minSize).coerceAtLeast(b.left)
                    } else {
                        sel.right = (sel.left + minSize).coerceAtMost(b.right)
                    }
                    else -> sel.left = (sel.right - minSize).coerceAtLeast(b.left)
                }
            }
            if (sel.height() < minSize) {
                when (mode) {
                    4, 6, 7 -> sel.top = (sel.bottom - minSize).coerceAtLeast(b.top)
                    5, 8, 9 -> sel.bottom = (sel.top + minSize).coerceAtMost(b.bottom)
                    0 -> if (y < downY) {
                        sel.top = (sel.bottom - minSize).coerceAtLeast(b.top)
                    } else {
                        sel.bottom = (sel.top + minSize).coerceAtMost(b.bottom)
                    }
                    else -> sel.top = (sel.bottom - minSize).coerceAtLeast(b.top)
                }
            }
        }
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), sel.top, dim)
        canvas.drawRect(0f, sel.bottom, width.toFloat(), height.toFloat(), dim)
        canvas.drawRect(0f, sel.top, sel.left, sel.bottom, dim)
        canvas.drawRect(sel.right, sel.top, width.toFloat(), sel.bottom, dim)

        canvas.drawRect(sel, border)

        if (isDragging && sel.width() > 60f * dp && sel.height() > 60f * dp) {
            val thirdW = sel.width() / 3f
            val thirdH = sel.height() / 3f
            canvas.drawLine(sel.left + thirdW, sel.top, sel.left + thirdW, sel.bottom, gridPaint)
            canvas.drawLine(sel.left + 2f * thirdW, sel.top, sel.left + 2f * thirdW, sel.bottom, gridPaint)
            canvas.drawLine(sel.left, sel.top + thirdH, sel.right, sel.top + thirdH, gridPaint)
            canvas.drawLine(sel.left, sel.top + 2f * thirdH, sel.right, sel.top + 2f * thirdH, gridPaint)
        }

        // 四边中点拖动条
        val barHalf = min(11f * dp, min(sel.width(), sel.height()) * 0.25f)
        if (barHalf > 3f * dp) {
            val midX = sel.centerX()
            val midY = sel.centerY()
            canvas.drawLine(midX - barHalf, sel.top, midX + barHalf, sel.top, edgeBarPaint)
            canvas.drawLine(midX - barHalf, sel.bottom, midX + barHalf, sel.bottom, edgeBarPaint)
            canvas.drawLine(sel.left, midY - barHalf, sel.left, midY + barHalf, edgeBarPaint)
            canvas.drawLine(sel.right, midY - barHalf, sel.right, midY + barHalf, edgeBarPaint)
        }

        // 四角 L 型精准直角标尺（底影 + 主色亮线）
        val arm = min(20f * dp, min(sel.width(), sel.height()) * 0.35f)
        drawCornerBracket(canvas, sel.left, sel.top, arm, arm)
        drawCornerBracket(canvas, sel.right, sel.top, -arm, arm)
        drawCornerBracket(canvas, sel.left, sel.bottom, arm, -arm)
        drawCornerBracket(canvas, sel.right, sel.bottom, -arm, -arm)

        // 拖拽时显示像素尺寸胶囊
        if (isDragging) {
            val b = bounds
            if (b.width() > 0f) {
                val scale = b.width() / imageWidth
                val pxW = (sel.width() / scale).roundToInt().coerceAtLeast(1)
                val pxH = (sel.height() / scale).roundToInt().coerceAtLeast(1)
                val label = "$pxW × $pxH"
                val tw = badgeTextPaint.measureText(label)
                val padH = 8f * dp
                val padV = 4f * dp
                val bw = tw + padH * 2f
                val bh = 22f * dp
                val bx = sel.left.coerceIn(8f * dp, (width - bw - 8f * dp).coerceAtLeast(8f * dp))
                val by = if (sel.top > bh + 18f * dp) sel.top - bh - 8f * dp else sel.top + 8f * dp
                canvas.drawRoundRect(bx, by, bx + bw, by + bh, 8f * dp, 8f * dp, badgeBgPaint)
                canvas.drawText(label, bx + padH, by + bh - padV - 2f * dp, badgeTextPaint)
            }
        }
    }

    private fun drawCornerBracket(canvas: Canvas, cx: Float, cy: Float, dx: Float, dy: Float) {
        canvas.drawLine(cx, cy + dy, cx, cy, handleShadowPaint)
        canvas.drawLine(cx, cy, cx + dx, cy, handleShadowPaint)
        canvas.drawLine(cx, cy + dy, cx, cy, handlePaint)
        canvas.drawLine(cx, cy, cx + dx, cy, handlePaint)
    }
}

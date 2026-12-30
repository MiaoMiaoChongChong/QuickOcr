package com.zcode.quickocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.engine.OCREngine
import com.paddle.ocr.util.OpenCVUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 从 assets 按需加载 PP-OCRv6 Tiny，串行复用检测和识别会话。
 *
 * - 仅缩放检测输入，文字行始终从原分辨率选区裁出；
 * - 送检前在四周填充自适应背景留白，防止贴边首尾字漏检；
 * - 提供基于行高容差的二维文本行聚类排序，缓解轻度倾斜/混排乱序。
 */
object OcrEngine {

    private const val EDGE_PAD_PX = 20

    private var ocr: OCREngine? = null
    private val lock = Mutex()

    private fun model(context: Context): OCREngine {
        ocr?.let { return it }
        val app = context.applicationContext
        check(OpenCVUtils.init(app)) { "OpenCV 初始化失败" }
        // 使用 PP-OCRv6_tiny_det 随附 inference.yml 的 DBPostProcess 参数。
        val config = PaddleOCRConfig(
            detLimitType = "max",
            detThresh = 0.2f,
            detBoxThresh = 0.4f,
            detUnclipRatio = 1.4f
        )
        return OCREngine(app, config, EngineConfig()).also { ocr = it }
    }

    suspend fun release() {
        lock.withLock {
            val engine = ocr
            ocr = null
            engine?.release()
        }
    }

    suspend fun recognize(
        context: Context,
        bitmap: Bitmap,
        region: Rect,
        highRes: Boolean = Prefs.highResOcr(context)
    ): List<String> {
        val coroutine = currentCoroutineContext()
        val result = try {
            lock.withLock {
                coroutine.ensureActive()
                val engine = model(context)
                coroutine.ensureActive()
                val padded = createPaddedCopy(bitmap, region, EDGE_PAD_PX)
                try {
                    val limit = detectionLimit(padded.width, padded.height, highRes)
                    engine.run(padded, limit) { coroutine.ensureActive() }
                } finally {
                    padded.recycle()
                }
            }
        } catch (e: LinkageError) {
            throw IllegalStateException("无法加载本机 OCR 组件", e)
        }
        coroutine.ensureActive()
        val boxes = result.results.mapNotNull { line ->
            if (line.text.isBlank()) return@mapNotNull null
            val points = line.box.points
            LineBox(line.text, points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.y })
        }
        return sortBoxes(boxes)
    }

    /** 按选区长宽比限制检测图在 1280×720 或 1920×1080 内，横竖屏共用。 */
    internal fun detectionLimit(width: Int, height: Int, highRes: Boolean): Int {
        val shortLimit = if (highRes) 1080 else 720
        val longLimit = if (highRes) 1920 else 1280
        val longSide = max(width, height)
        val shortSide = min(width, height)
        return minOf(longSide, longLimit, longSide * shortLimit / shortSide)
    }

    /** 按视觉行聚类再从左到右排序，避免单像素高度偏差导致同行字符被拆行乱序。 */
    internal fun sortBoxes(boxes: List<LineBox>): List<String> {
        val byY = boxes.sortedWith(compareBy({ it.centerY }, { it.minX }))
        val clusters = mutableListOf<RowCluster>()

        for (box in byY) {
            var bestCluster: RowCluster? = null
            var bestDist = Float.MAX_VALUE
            for (c in clusters) {
                val minH = min(box.height, c.avgHeight)
                val centerDiff = abs(box.centerY - c.avgCenterY)
                val overlap = min(box.maxY, c.maxY) - max(box.minY, c.minY)
                val sameRow = centerDiff <= minH * 0.5f || overlap >= minH * 0.4f
                if (sameRow && centerDiff < bestDist) {
                    bestDist = centerDiff
                    bestCluster = c
                }
            }
            if (bestCluster != null) {
                bestCluster.add(box)
            } else {
                clusters.add(RowCluster(box))
            }
        }

        return clusters
            .sortedBy { it.avgCenterY }
            .flatMap { cluster -> cluster.items.sortedBy { it.minX } }
            .map { it.text }
    }

    /** 直接把原截图中的选区绘制到带边距的输入图，省去中间裁剪位图。 */
    private fun createPaddedCopy(src: Bitmap, region: Rect, pad: Int): Bitmap {
        val bg = sampleBorderColor(src, region)
        val out = Bitmap.createBitmap(region.width() + pad * 2, region.height() + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(bg)
        canvas.drawBitmap(src, region, Rect(pad, pad, out.width - pad, out.height - pad), null)
        return out
    }

    /** 采样原图四角及四边中点共 8 像素求中位 RGB，让留白贴合当前页面亮暗主题。 */
    private fun sampleBorderColor(bmp: Bitmap, region: Rect): Int {
        val xMin = region.left
        val yMin = region.top
        val xMax = region.right - 1
        val yMax = region.bottom - 1
        val xm = (xMin + xMax) / 2
        val ym = (yMin + yMax) / 2
        val coords = arrayOf(
            xMin to yMin, xMax to yMin, xMin to yMax, xMax to yMax,
            xm to yMin, xm to yMax, xMin to ym, xMax to ym
        )
        val rs = IntArray(coords.size)
        val gs = IntArray(coords.size)
        val bs = IntArray(coords.size)
        for (i in coords.indices) {
            val (px, py) = coords[i]
            val c = bmp.getPixel(px, py)
            rs[i] = Color.red(c)
            gs[i] = Color.green(c)
            bs[i] = Color.blue(c)
        }
        rs.sort()
        gs.sort()
        bs.sort()
        val mid = coords.size / 2
        return Color.rgb(rs[mid], gs[mid], bs[mid])
    }

    internal data class LineBox(val text: String, val minX: Float, val minY: Float, val maxY: Float) {
        val centerY = (minY + maxY) * 0.5f
        val height = max(1f, maxY - minY)
    }

    private class RowCluster(first: LineBox) {
        val items = mutableListOf(first)
        var avgCenterY = first.centerY
        var avgHeight = first.height
        var minY = first.minY
        var maxY = first.maxY

        fun add(box: LineBox) {
            val n = items.size.toFloat()
            items.add(box)
            avgCenterY = (avgCenterY * n + box.centerY) / (n + 1f)
            avgHeight = (avgHeight * n + box.height) / (n + 1f)
            if (box.minY < minY) minY = box.minY
            if (box.maxY > maxY) maxY = box.maxY
        }
    }
}

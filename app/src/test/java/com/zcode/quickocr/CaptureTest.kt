package com.zcode.quickocr

import com.zcode.quickocr.OcrEngine.LineBox
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class CaptureTest {
    @Test
    fun stripsPaddingEvenWhenLastRowHasNoPadding() {
        val pixels = ByteArray(24) { it.toByte() }
        val plane = ByteBuffer.allocateDirect(32)
        plane.put(pixels, 0, 8).putInt(-1)
        plane.put(pixels, 8, 8).putInt(-1)
        plane.put(pixels, 16, 8).flip()

        val packed = packedRgba(plane, width = 2, height = 3, rowStride = 12)
        val bytes = ByteArray(packed.remaining())
        packed.get(bytes)
        assertArrayEquals(pixels, bytes)
        assertEquals(0, plane.position())
        assertEquals(32, plane.limit())
    }

    @Test
    fun rejectsTruncatedFramesEvenWhenUnderlyingBufferIsLarger() {
        val plane = ByteBuffer.allocate(24)
        plane.limit(19)
        assertThrows(IllegalArgumentException::class.java) {
            packedRgba(plane, width = 2, height = 2, rowStride = 12)
        }
    }

    @Test
    fun readsContiguousPixelsFromCurrentBufferPosition() {
        val plane = ByteBuffer.wrap(byteArrayOf(0, 1, 2, 3, 4))
        plane.position(1)
        val bytes = ByteArray(4)
        packedRgba(plane, width = 1, height = 1, rowStride = 4).get(bytes)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), bytes)
        assertEquals(1, plane.position())
    }

    @Test
    fun preservesSelectionAcrossRotationAndLetterboxing() {
        val portrait = ImagePlacement(1080, 2400, 1080, 2400)
        val landscape = ImagePlacement(1080, 2400, 2400, 1080)
        val x = landscape.x(portrait.fractionX(108f))
        val y = landscape.y(portrait.fractionY(1920f))
        assertEquals(1005.6f, x, 0.001f)
        assertEquals(864f, y, 0.001f)
        assertEquals(108f, portrait.x(landscape.fractionX(x)), 0.001f)
        assertEquals(1920f, portrait.y(landscape.fractionY(y)), 0.001f)
        assertEquals(0f, landscape.fractionX(0f), 0f)
        assertEquals(1f, landscape.fractionX(2399f), 0f)
    }

    @Test
    fun preservesFullImageAndNarrowSelectionAtEdge() {
        val placement = ImagePlacement(2400, 1080, 1080, 2400)
        assertEquals(0f, placement.fractionY(0f), 0f)
        assertEquals(1f, placement.fractionY(2400f), 0f)
        assertEquals(0.99f, placement.fractionX(placement.x(0.99f)), 0.00001f)
    }

    @Test
    fun boundsDetectionOnPhoneTabletAndSmallSelections() {
        assertEquals(1280, OcrEngine.detectionLimit(1440, 3200, false))
        assertEquals(1920, OcrEngine.detectionLimit(3200, 1440, true))
        assertEquals(1078, OcrEngine.detectionLimit(2136, 3200, false))
        assertEquals(1617, OcrEngine.detectionLimit(3200, 2136, true))
        assertEquals(720, OcrEngine.detectionLimit(2048, 2048, false))
        assertEquals(480, OcrEngine.detectionLimit(480, 80, true))
    }

    @Test
    fun sortsByVisualRowThenByHorizontalPosition() {
        val boxes = listOf(
            LineBox("下左", 0f, 30f, 50f),
            LineBox("上右", 60f, 0f, 20f),
            LineBox("下右", 60f, 29f, 49f),
            LineBox("上左", 0f, 2f, 22f)
        )
        assertEquals(listOf("上左", "上右", "下左", "下右"), OcrEngine.sortBoxes(boxes))
    }
}

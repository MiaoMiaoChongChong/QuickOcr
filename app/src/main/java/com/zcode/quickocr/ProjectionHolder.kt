package com.zcode.quickocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer

/** 主线程持有投影会话。每次授权只创建一个 VirtualDisplay，每次截图只接收本次的新帧。 */
object ProjectionHolder {
    enum class State { IDLE, STARTING, READY }

    private const val TAG = "QOCR-Projection"
    private const val FRAME_TIMEOUT_MS = 2500L
    private val main = Handler(Looper.getMainLooper())
    private val mutableState = MutableLiveData(State.IDLE)
    val state: LiveData<State> get() = mutableState

    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private var display: VirtualDisplay? = null
    private var waitingForFrame: CompletableDeferred<Unit>? = null

    fun hasProjection(): Boolean = projection != null

    fun markStarting() {
        mutableState.value = State.STARTING
    }

    fun attach(context: Context, mp: MediaProjection) {
        val app = context.applicationContext
        val listener = object : MediaProjection.Callback() {
            override fun onStop() {
                // 已排队的旧会话回调可能在下一次授权后才到达。
                if (projection !== mp) return
                clearAll()
                EntryCoordinator.sync(app)
            }
        }
        projection = mp
        callback = listener
        mp.registerCallback(listener, main)
        mutableState.value = State.READY
    }

    fun clearAll() {
        val mp = projection
        projection = null
        callback?.let { listener -> runCatching { mp?.unregisterCallback(listener) } }
        callback = null
        runCatching { display?.release() }
        display = null
        waitingForFrame?.cancel()
        waitingForFrame = null
        runCatching { mp?.stop() }
        mutableState.value = State.IDLE
    }

    suspend fun capture(context: Context): Bitmap? {
        val mp = projection ?: return null
        val bounds = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val width = bounds.width().coerceAtLeast(1)
        val height = bounds.height().coerceAtLeast(1)
        val dpi = context.resources.configuration.densityDpi
        try {
            ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).use { reader ->
                val ready = CompletableDeferred<Unit>()
                waitingForFrame = ready
                reader.setOnImageAvailableListener({ ready.complete(Unit) }, main)
                val image = try {
                    val current = display
                    if (current == null) {
                        display = checkNotNull(mp.createVirtualDisplay(
                            "quickocr", width, height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface, null, main
                        ))
                    } else {
                        current.resize(width, height, dpi)
                        current.setSurface(reader.surface)
                    }
                    withTimeoutOrNull(FRAME_TIMEOUT_MS) { ready.await() }
                        ?: return null
                    reader.acquireLatestImage()
                } finally {
                    waitingForFrame = null
                    reader.setOnImageAvailableListener(null, null)
                    if (projection === mp) display?.setSurface(null)
                } ?: return null

                // 撤销投影只释放显示。Image 和 reader 均由此次调用持有，等后台复制结束再关闭。
                var bitmap: Bitmap? = null
                try {
                    image.use { frame ->
                        withContext(Dispatchers.Default) { bitmap = copyFrame(frame) }
                    }
                    if (projection !== mp) return null
                    return bitmap.also { bitmap = null }
                } finally {
                    // 协程可能在复制结束、结果送回主线程之前被取消。
                    bitmap?.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "投影截屏失败", e)
            if (projection === mp) {
                clearAll()
                EntryCoordinator.sync(context)
            }
            return null
        }
    }

    private fun copyFrame(image: Image): Bitmap {
        val plane = image.planes[0]
        check(plane.pixelStride == 4)
        val pixels = packedRgba(plane.buffer, image.width, image.height, plane.rowStride)
        return Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(pixels)
        }
    }
}

/** 最后一行可能没有尾部填充。先扩展 limit，再将 position 移过上一行的填充。 */
internal fun packedRgba(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int): ByteBuffer {
    val rowBytes = width * 4
    val source = buffer.duplicate()
    require(rowStride >= rowBytes && (height - 1L) * rowStride + rowBytes <= source.remaining())
    if (rowStride == rowBytes) return source
    val result = ByteBuffer.allocate(rowBytes * height)
    val start = source.position()
    for (row in 0 until height) {
        val offset = start + row * rowStride
        source.limit(offset + rowBytes)
        source.position(offset)
        result.put(source)
    }
    result.flip()
    return result
}

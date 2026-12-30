package com.zcode.quickocr

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.annotation.MainThread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 同一个面板短时间重选时复用模型。关闭面板或闲置后解除最后一个绑定。 */
internal object OcrClient {
    private const val IDLE_MS = 15_000L
    private const val REQUEST_TIMEOUT_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    private val idleRelease = Runnable { close() }
    private var current: Connection? = null

    suspend fun recognize(context: Context, shot: Bitmap, region: Rect): List<String> =
        withContext(Dispatchers.Main.immediate) {
            main.removeCallbacks(idleRelease)
            val connection = current ?: Connection(context.applicationContext as Application).also {
                current = it
            }
            try {
                val lines = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                    connection.recognize(shot, region)
                } ?: error("识别超时")
                if (current === connection) main.postDelayed(idleRelease, IDLE_MS)
                lines
            } catch (e: Exception) {
                if (current === connection) close()
                throw e
            }
        }

    @MainThread
    fun close() {
        val connection = current ?: return
        current = null
        main.removeCallbacks(idleRelease)
        connection.unbind()
    }

    private class Connection(private val app: Application) : ServiceConnection {
        private val service = CompletableDeferred<Messenger>()
        private var pending: CompletableDeferred<List<String>>? = null

        init {
            val intent = Intent(app, OcrWorkerService::class.java)
            if (!app.bindService(intent, this, Context.BIND_AUTO_CREATE)) {
                app.unbindService(this)
                error("无法启动识别进程")
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.complete(Messenger(binder))
        }

        override fun onServiceDisconnected(name: ComponentName) {
            if (current === this) close()
        }

        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

        fun unbind() {
            val failure = IllegalStateException("识别进程已断开")
            service.completeExceptionally(failure)
            pending?.completeExceptionally(failure)
            app.unbindService(this)
        }

        suspend fun recognize(shot: Bitmap, region: Rect): List<String> {
            check(pending == null)
            val result = CompletableDeferred<List<String>>()
            pending = result
            try {
                val worker = service.await()
                val receiver = Messenger(Handler(Looper.getMainLooper()) { reply ->
                    val lines = reply.data.getStringArrayList(OcrWorkerService.LINES)
                    if (lines != null) result.complete(lines)
                    else result.completeExceptionally(IllegalStateException("识别失败"))
                    true
                })
                withContext(Dispatchers.Default) {
                    sendCrop(worker, receiver, shot, region)
                }
                return result.await()
            } finally {
                pending = null
            }
        }

        private fun sendCrop(worker: Messenger, receiver: Messenger, shot: Bitmap, region: Rect) {
            val full = region.width() == shot.width && region.height() == shot.height
            val input = if (full) shot else Bitmap.createBitmap(
                shot, region.left, region.top, region.width(), region.height()
            )
            try {
                // 让 Android 以 Bitmap 的跨进程格式传输大图，避免把像素数组塞进 Binder。
                worker.send(Message.obtain().apply {
                    obj = input
                    arg1 = if (Prefs.highResOcr(app)) 1 else 0
                    replyTo = receiver
                })
            } finally {
                if (input !== shot) input.recycle()
            }
        }
    }
}

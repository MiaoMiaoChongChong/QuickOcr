package com.zcode.quickocr

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 仅在选区识别期间绑定。模型、OpenCV 和 ONNX Runtime 均在隔离进程中加载。 */
class OcrWorkerService : Service() {
    companion object {
        const val LINES = "lines"
        private const val TAG = "QOCR-Worker"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val incoming = Messenger(Handler(Looper.getMainLooper()) { request ->
        // Handler 返回后系统会回收 Message，先取出本次任务的参数。
        val input = request.obj as Bitmap
        val highRes = request.arg1 != 0
        val client = request.replyTo
        scope.launch {
            val reply = Message.obtain()
            try {
                val area = Rect(0, 0, input.width, input.height)
                val lines = OcrEngine.recognize(applicationContext, input, area, highRes)
                reply.data.putStringArrayList(LINES, ArrayList(lines))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "识别失败", e)
            }
            try {
                client.send(reply)
            } catch (e: RemoteException) {
                Log.w(TAG, "无法返回识别结果", e)
            }
        }.invokeOnCompletion { input.recycle() }
        true
    })

    override fun onBind(intent: Intent): IBinder = incoming.binder

    override fun onDestroy() {
        scope.cancel()
        CoroutineScope(Dispatchers.Default).launch { OcrEngine.release() }
        super.onDestroy()
    }
}

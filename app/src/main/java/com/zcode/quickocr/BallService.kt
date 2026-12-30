package com.zcode.quickocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/** 通知入口和录屏备用通道共用前台服务。已授权的投影由 ProjectionHolder 在主线程管理。 */
class BallService : Service() {
    companion object {
        private const val TAG = "QOCR-Svc"
        private const val CHANNEL = "ocr_entry"
        private const val NOTIF_ID = 1002
        private const val EXTRA_STOP = "stop"
        private const val EXTRA_STOP_PROJECTION = "stop_projection"
        private const val EXTRA_TOGGLE_BALL = "toggle_ball"
        private const val EXTRA_FROM_FGS = "from_fgs"

        var isRunning = false
            private set

        fun start(context: Context) {
            startForegroundEntry(context, Intent(context, BallService::class.java))
        }

        fun refresh(context: Context) {
            if (!isRunning) return
            try {
                context.startService(Intent(context, BallService::class.java))
            } catch (_: IllegalStateException) {
                start(context)
            }
        }

        fun startWithToken(context: Context, rc: Int, data: Intent) {
            if (ProjectionHolder.state.value != ProjectionHolder.State.IDLE) return
            ProjectionHolder.markStarting()
            val intent = Intent(context, BallService::class.java)
                .putExtra("resultCode", rc)
                .putExtra("resultData", data)
            if (!startForegroundEntry(context, intent)) ProjectionHolder.clearAll()
        }

        private fun startForegroundEntry(context: Context, intent: Intent): Boolean {
            return try {
                ContextCompat.startForegroundService(context, intent.putExtra(EXTRA_FROM_FGS, true))
                true
            } catch (e: RuntimeException) {
                Log.e(TAG, "前台服务启动受限", e)
                Toast.makeText(context, "请打开 OCR快照 后重试", Toast.LENGTH_SHORT).show()
                false
            }
        }

        fun stopServiceOnly(context: Context) {
            val service = Intent(context, BallService::class.java)
            context.stopService(service)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "OCR快照入口", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onDestroy() {
        isRunning = false
        ProjectionHolder.clearAll()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_STOP, false) == true) {
            EntryCoordinator.cancelCapture()
            ProjectionHolder.clearAll()
            OverlayController.closeSession()
            OcrHistory.clear()
            EntryCoordinator.hideBall()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.getBooleanExtra(EXTRA_STOP_PROJECTION, false) == true) {
            ProjectionHolder.clearAll()
        }
        if (intent?.getBooleanExtra(EXTRA_TOGGLE_BALL, false) == true) {
            Prefs.setBallEnabled(this, !Prefs.ballEnabled(this))
            EntryCoordinator.sync(applicationContext)
        }

        val data = intent?.let { IntentCompat.getParcelableExtra(it, "resultData", Intent::class.java) }
        val notifOn = Prefs.notifEnabled(this)
        val includeMedia = ProjectionHolder.hasProjection() || data != null
        try {
            if (!notifOn && !includeMedia) {
                if (intent?.getBooleanExtra(EXTRA_FROM_FGS, false) == true) promoteForeground(false)
                stopSelf(startId)
                return START_NOT_STICKY
            }
            // Android 14+ 必须先声明 mediaProjection 类型，再消费一次性授权。
            promoteForeground(includeMedia)
            if (data != null && !ProjectionHolder.hasProjection()) {
                val manager = getSystemService(MediaProjectionManager::class.java)
                val mp = checkNotNull(manager.getMediaProjection(intent.getIntExtra("resultCode", 0), data))
                ProjectionHolder.attach(this, mp)
                Toast.makeText(this, "录屏备用通道已就绪", Toast.LENGTH_SHORT).show()
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "启动入口服务或建立投影失败", e)
            ProjectionHolder.clearAll()
            Toast.makeText(this, "入口启动失败，请打开 OCR快照 后重试", Toast.LENGTH_SHORT).show()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return if (notifOn) START_STICKY else START_NOT_STICKY
    }

    private fun promoteForeground(includeMedia: Boolean) {
        var types = if (includeMedia) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        if (Build.VERSION.SDK_INT >= 34 && (Prefs.notifEnabled(this) || !includeMedia)) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types)
    }

    /** 走透明中转页：点击通知会让系统收起通知栏，避免截到通知面板。 */
    private fun capturePi(): PendingIntent =
        PendingIntent.getActivity(
            this, 10,
            Intent(this, ConsentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun servicePi(extra: String): PendingIntent {
        val reqCode = when (extra) {
            EXTRA_STOP -> 12
            EXTRA_STOP_PROJECTION -> 13
            else -> 11
        }
        return PendingIntent.getService(
            this, reqCode,
            Intent(this, BallService::class.java).putExtra(extra, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildNotification(): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setOngoing(true)
            .setContentIntent(capturePi())
        if (Prefs.notifEnabled(this)) {
            builder.setContentTitle("OCR快照 就绪")
                .setContentText("点「截屏框选」→ 拖框 → 识别 → 复制")
                .addAction(0, "截屏框选", capturePi())
                .addAction(
                    0,
                    if (EntryCoordinator.isBallVisible()) "隐藏悬浮球" else "显示悬浮球",
                    servicePi(EXTRA_TOGGLE_BALL)
                )
                .addAction(0, "退出", servicePi(EXTRA_STOP))
        } else {
            builder.setContentTitle("OCR快照 · 录屏备用通道")
                .setContentText("点击可截屏框选，停止通道后需要重新授权")
                .addAction(0, "停止录屏通道", servicePi(EXTRA_STOP_PROJECTION))
        }
        return builder.build()
    }
}

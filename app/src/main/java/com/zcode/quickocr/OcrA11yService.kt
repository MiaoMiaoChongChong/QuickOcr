package com.zcode.quickocr

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** 仅在用户触发时截屏，不订阅无障碍事件。 */
class OcrA11yService : AccessibilityService() {
    companion object {
        private const val TAG = "QOCR-A11y"
        private const val TIMEOUT_MS = 3000L
        private var instance: OcrA11yService? = null
        private val mutableConnection = MutableLiveData(false)
        val connection: LiveData<Boolean> get() = mutableConnection

        fun isEnabled(c: Context): Boolean {
            val component = ComponentName(c, OcrA11yService::class.java)
            try {
                val manager = c.getSystemService(AccessibilityManager::class.java)
                val enabled = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabled.any { it.id?.let(ComponentName::unflattenFromString) == component }) return true
            } catch (e: RuntimeException) {
                Log.w(TAG, "无障碍服务列表读取失败", e)
            }
            val raw = Settings.Secure.getString(
                c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return raw.split(':').any { ComponentName.unflattenFromString(it) == component }
        }

        fun canCapture(c: Context): Boolean = Prefs.a11yDisclosureAccepted(c) && isEnabled(c)

        val connected: Boolean get() = instance != null

        suspend fun captureIfAvailable(): Bitmap? {
            val service = instance ?: return null
            if (!canCapture(service)) return null
            return withTimeoutOrNull(TIMEOUT_MS) { service.takeShot() }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        mutableConnection.value = true
        if (canCapture(this)) EntryCoordinator.sync(applicationContext)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            mutableConnection.value = false
        }
        super.onDestroy()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun takeShot(): Bitmap? = suspendCancellableCoroutine { result ->
        val callback = object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val bitmap = try {
                    screenshot.hardwareBuffer.use { buffer ->
                        if (!result.isActive) return
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        try {
                            hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                        }
                    }
                } catch (e: RuntimeException) {
                    Log.e(TAG, "截屏位图复制失败", e)
                    null
                }
                result.resume(bitmap) { bitmap?.recycle() }
            }

            override fun onFailure(errorCode: Int) {
                Log.w(TAG, "无障碍截屏失败 code=$errorCode")
                result.resume(null)
            }
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Dispatchers.Default.asExecutor(), callback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "系统拒绝无障碍截屏", e)
            result.resume(null)
        }
    }
}

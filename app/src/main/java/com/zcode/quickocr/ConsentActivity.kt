package com.zcode.quickocr

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 磁贴 / 通知栏入口的透明中转页：启动它会让系统收起下拉面板。
 * 已有截屏能力（无障碍或 MediaProjection）就直接进截屏流程；
 * 否则引导去开无障碍，不再静默弹录屏授权框。
 */
class ConsentActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val overlay = Settings.canDrawOverlays(this)
        if (overlay && (ProjectionHolder.hasProjection() || OcrA11yService.canCapture(this))) {
            EntryCoordinator.triggerCapture(applicationContext)
        } else {
            val message = if (overlay) "请在应用内确认无障碍截屏用途，或授权录屏" else "请先开启悬浮窗权限"
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ))
        }
        finish()
    }
}

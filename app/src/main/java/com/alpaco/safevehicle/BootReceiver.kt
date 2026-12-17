package com.alpaco.safevehicle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent


/**
 * 기기 부팅 완료 브로드캐스트를 받아 앱 시작 화면을 요청
 */
class BootReceiver : BroadcastReceiver() {
    /** 부팅 완료 이벤트일 때만 새 Task에서 SplashActivity를 실행합니다. */
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }

        val launch = Intent(context, SplashActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        runCatching { context.startActivity(launch) }
    }
}

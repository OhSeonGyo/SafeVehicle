package com.alpaco.safevehicle

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat


/**
 * 앱을 새로 시작할 때 짧은 브랜딩 화면을 보여 주고 로그인 화면으로 연결
 */
@SuppressLint("CustomSplashScreen")
class SplashActivity : Activity() {
    /** 메인 스레드에서 스플래시 표시 시간을 관리 */
    private val handler = Handler(Looper.getMainLooper())

    /** 앱이 새로 시작될 때 이전 로그인 상태를 종료하고 로그인 화면을 표시. */
    private val route = Runnable {
        val prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
        prefs.edit()
            .putBoolean(MainActivity.KEY_LOGGED_IN, false)
            .commit()

        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    /** XML 스플래시 화면을 설치하고, 0.8초 뒤 다음 화면으로 이동하도록 예약 */
    @SuppressLint("InflateParams")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = layoutInflater.inflate(R.layout.screen_splash, null)
        setContentView(root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars     = false
            isAppearanceLightNavigationBars = false
        }

        val basePadding = intArrayOf(
            root.paddingLeft,
            root.paddingTop,
            root.paddingRight,
            root.paddingBottom
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            view.setPadding(
                basePadding[0] + systemBars.left,
                basePadding[1] + systemBars.top,
                basePadding[2] + systemBars.right,
                basePadding[3] + systemBars.bottom
            )
            insets
        }

        ViewCompat.requestApplyInsets(root)
        handler.postDelayed(route, 800)
    }

    /** 화면이 사라지면 예약된 이동을 취소해 Activity가 종료된 뒤 실행되지 않게 함 */
    override fun onDestroy() {
        handler.removeCallbacks(route)
        super.onDestroy()
    }
}

package com.alpaco.safevehicle

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log

/**
 * Logcat에서 SafeVehicle 흐름을 한 태그와 단계별 접두사로 찾기 위한 로그 헬퍼.
 **/
internal object SafeVehicleLog {
    private const val TAG = "SafeVehicle"
    @Volatile private var enabled = false

    val isEnabled: Boolean
        get() = enabled

    /** 앱의 debuggable 플래그에 따라 전체 앱 및 SDK 로그를 켜거나 끔. */
    fun configure(context: Context) {
        val wasEnabled = enabled

        enabled = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

        if (enabled && !wasEnabled) {
            Log.d(TAG, "[LOGCAT][ENABLED] app is debuggable; Kii and app diagnostics are enabled")
        }
    }

    fun info(message: String) {
        if (enabled) Log.i(TAG, message)
    }

    fun warn(message: String) {
        if (enabled) Log.w(TAG, message)
    }

    fun error(message: String) {
        if (enabled) Log.e(TAG, message)
    }

    fun kiiInfo(message: String) = kiiLog(Log.INFO, message)

    fun kiiWarn(message: String) = kiiLog(Log.WARN, message)

    fun kiiError(message: String) = kiiLog(Log.ERROR, message)

    fun kiiPayload(context: Context, message: String) {
        if (enabled && context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            kiiLog(Log.INFO, message)
        }
    }

    private fun kiiLog(priority: Int, message: String) {
        if (!enabled) return

        val top     = "══════════════ KII SECURE AUTH ══════════════"
        val bottom  = "══════════════ END KII SECURE AUTH ══════════"

        Log.println(priority, TAG, top)
        Log.println(priority, TAG, message)
        Log.println(priority, TAG, bottom)
    }

    /** 승하차 토스트 기록을 구분선으로 감싸 다른 Logcat 항목과 빠르게 구별. */
    fun passengerToast(event: String, message: String) {
        if (!enabled) return

        val separator = "════════════════ PASSENGER TOAST ════════════════"

        Log.d(TAG, separator)
        Log.d(TAG, "$event | $message")
        Log.d(TAG, "════════════════ END PASSENGER TOAST ═══════════")
    }

    /** Kii 얼굴 요청의 요청·응답·로컬 연결 로그를 ID별 구분선으로 감쌈. */
    fun passengerAuthTrace(requestId: String, stage: String, details: String) {
        if (!enabled) return

        Log.i(TAG, "════════════ PASSENGER AUTH [$stage] BEGIN ════════════")
        Log.i(TAG, "requestId=$requestId $details")
        Log.i(TAG, "════════════ PASSENGER AUTH [$stage] END ══════════════")
    }

    /** 요청 본문에 포함될 수 있는 개인정보 필드는 debuggable 빌드에서만 표시. */
    fun debugPayload(context: Context, message: String) {
        if (enabled && context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Android Studio often filters out Verbose/Debug; keep diagnostic payloads visible at Info.
            Log.d(TAG, message)
        }
    }

    /** SDK 오류 설명에서 계정 정보와 전화번호 형태의 문자열을 가려서 반환. */
    fun sanitize(message: String, vararg secrets: String): String {
        var safe = message

        secrets.filter(String::isNotBlank).forEach { secret ->
            safe = safe.replace(secret, "[REDACTED]", ignoreCase = true)
        }

        return safe.replace(Regex("(?<!\\d)\\d{10,11}(?!\\d)"), "[REDACTED_PHONE]")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .take(800)
    }

    /** SDK 오류 문자열에 HTTP 상태가 포함된 경우에만 세 자리 상태 코드를 추출. */
    fun httpStatus(message: String): String? = Regex(
        "(?i)(?:HTTP(?:/[0-9.]+)?\\s+|status(?:Code)?\\s*[=: ]\\s*)([1-5][0-9]{2})"
    ).find(message)?.groupValues?.get(1)

    /** 원인 예외 체인을 안전한 한 줄 설명으로 변환. */
    fun summarize(error: Throwable, vararg secrets: String): String =
        sanitize(
            generateSequence(error) { it.cause }
                .take(5)
                .joinToString(" <- ") { cause ->
                    val detail = cause.message
                    if (detail.isNullOrBlank()) cause.javaClass.simpleName
                    else "${cause.javaClass.simpleName}: $detail"
                },
            *secrets
        )
}

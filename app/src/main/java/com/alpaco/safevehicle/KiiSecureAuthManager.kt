package com.alpaco.safevehicle

import android.content.Context
import android.os.SystemClock
import com.kii.core.KiiSecureAuth
import com.kii.core.api.KiiAuthApi
import com.kii.core.model.KiiAuthErrorCode
import com.kii.core.model.KiiAuthLoginResult
import com.kii.core.model.KiiAuthUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/**
 * Kii(한국인식산업) SDK 초기화와 단일 사진 등록 및 얼굴 계정 전환 호출을 한 곳에서 관리.
 * */
class KiiSecureAuthManager(context: Context) {
    private val appContext = context.applicationContext

    @Volatile private var api: KiiAuthApi?          = null
    @Volatile private var cleanupApi: KiiAuthApi?   = null
    @Volatile private var shutdownRequested         = false
    private val initializationMutex = Mutex()
    private val sdkUseMutex = Mutex()

    init {
        SafeVehicleLog.configure(appContext)
    }

    /** SDK와 라이선스 초기화가 성공한 API 인스턴스를 돌려줌. */
    suspend fun initialize(): KiiAuthApi = withSdkUse {
        initializeInternal()
    }

    private suspend fun initializeInternal(): KiiAuthApi = withContext(Dispatchers.IO) {
        api?.let { return@withContext it }

        initializationMutex.withLock {
            api?.let { return@withLock it }

            SafeVehicleLog.kiiInfo("[KII][INIT][START]")

            KiiSecureAuth.builder()
                .setLoggingEnabled(SafeVehicleLog.isEnabled)
                .build(appContext)

            val initializedApi  = KiiSecureAuth.getInstance()
            cleanupApi = initializedApi

            val result = initializedApi.initializeWithResult(appContext)

            if (!result.isSuccess) {
                SafeVehicleLog.kiiError(
                    "[KII][INIT][FAILURE] ${formatErrorCode(result.code)} " +
                        "message=${SafeVehicleLog.sanitize(result.message)}"
                )

                error(
                    appContext.getString(
                        R.string.kii_error_initialization_failed,
                        formatErrorCode(result.code),
                        result.message
                    )
                )
            }

            SafeVehicleLog.kiiInfo("[KII][INIT][SUCCESS]")

            SafeVehicleLog.kiiPayload(
                appContext,
                "[HTTP][KII_INIT][RESPONSE_DATA] sdkSuccess=true ${formatErrorCode(result.code)} " +
                    "message=${SafeVehicleLog.sanitize(result.message)}"
            )

            initializedApi.also { api = it }
        }
    }

    /** 한 장의 JPEG에서 특징점을 뽑아 사용자와 원본 프로필 사진을 서버에 등록. */
    suspend fun registerCustomer(
        name: String,
        accountId: String,
        department: String,
        imageBytes: ByteArray
    ): RegisteredKiiUser = withSdkUse {
        val sdk = api ?: initializeInternal()

        SafeVehicleLog.kiiInfo("[KII][REGISTER][START] imageProvided=true")

        val feature = try {
            extractFaceFeatureWhenReady(sdk, imageBytes, accountId)
        } catch (error: Exception) {
            SafeVehicleLog.kiiError(
                "[KII][REGISTER][FEATURE_FAILURE] cause=${SafeVehicleLog.summarize(error, accountId)}"
            )
            throw error
        }

        val password            = randomPassword()
        val requestStartedAt    = SystemClock.elapsedRealtime()

        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_REGISTER][REQUEST] transport=KII_SDK operation=registerUserWithFeature payload=redacted"
        )

        SafeVehicleLog.kiiPayload(
            appContext,
            "[HTTP][KII_REGISTER][REQUEST_DATA] name=$name accountId=$accountId department=$department " +
                "faceFeatureBytes=${feature.size} profileImageBytes=${imageBytes.size} accountPassword=[REDACTED]"
        )

        val result = try {
            sdk.registerUserWithFeature(
                name,
                accountId,
                password,
                department,
                feature,
                imageBytes
            )
        } catch (error: Exception) {
            val durationMs  = SystemClock.elapsedRealtime() - requestStartedAt
            val cause       = SafeVehicleLog.summarize(error, accountId, password, name, department)

            SafeVehicleLog.kiiError(
                "[HTTP][KII_REGISTER][EXCEPTION] httpStatus=${SafeVehicleLog.httpStatus(cause) ?: "not-exposed-by-sdk"} " +
                    "durationMs=$durationMs cause=$cause"
            )
            throw error
        }

        val durationMs = SystemClock.elapsedRealtime() - requestStartedAt

        if (!result.isSuccess) {
            SafeVehicleLog.kiiPayload(
                appContext,
                "[HTTP][KII_REGISTER][RESPONSE_DATA] sdkSuccess=false ${formatErrorCode(result.code)} " +
                    "message=${SafeVehicleLog.sanitize(result.message, accountId, password, name, department)}"
            )

            SafeVehicleLog.kiiError(
                "[HTTP][KII_REGISTER][RESPONSE] httpStatus=${SafeVehicleLog.httpStatus(result.message) ?: "not-exposed-by-sdk"} " +
                    "sdkSuccess=false ${formatErrorCode(result.code)} durationMs=$durationMs " +
                    "message=${SafeVehicleLog.sanitize(result.message, accountId, password, name, department)}"
            )

            val failureMessage = appContext.getString(
                R.string.kii_error_customer_registration_failed,
                formatErrorCode(result.code),
                result.message
            )
            if (result.code == KiiAuthErrorCode.DUPLICATE_ACCOUNT_ID) {
                throw KiiDuplicateAccountIdException(failureMessage)
            }
            error(failureMessage)
        }

        val user = checkNotNull(result.data) {
            appContext.getString(R.string.kii_error_registration_response_missing_user)
        }

        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_REGISTER][RESPONSE] httpStatus=not-exposed-by-sdk sdkSuccess=true " +
                "${formatErrorCode(result.code)} durationMs=$durationMs"
        )

        SafeVehicleLog.kiiPayload(
            appContext,
            "[HTTP][KII_REGISTER][RESPONSE_DATA] sdkSuccess=true ${formatErrorCode(result.code)} " +
                "userId=${user.id} name=${user.name} accountId=${user.accountId} " +
                "department=${user.department} registeredAt=${user.registeredAt} updatedAt=${user.updatedAt} " +
                "active=${user.isActive} profileImagePathPresent=${!user.profileImagePath.isNullOrBlank()} " +
                "message=${SafeVehicleLog.sanitize(result.message, accountId, password, name, department)}"
        )

        SafeVehicleLog.kiiInfo("[KII][REGISTER][SUCCESS] userIdPresent=${user.id.isNotBlank()}")
        RegisteredKiiUser(user)
    }

    /** SDK cold-start 응답이면 같은 촬영 이미지를 짧게 재시도해 프로세스가 준비될 시간을 줌. */
    private suspend fun extractFaceFeatureWhenReady(
        sdk: KiiAuthApi,
        imageBytes: ByteArray,
        accountId: String
    ): ByteArray {
        val maxAttempts = 5
        var attempt     = 1

        while (true) {
            try {
                return sdk.extractFaceFeature(imageBytes).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message         = error.message.orEmpty()
                val processStarting = message.contains(
                    appContext.getString(R.string.kii_process_starting_retry_token)
                ) || message.contains(
                    appContext.getString(R.string.kii_process_starting_retry_token_short)
                )

                if (!processStarting || attempt >= maxAttempts) {
                    throw error
                }

                val waitMs = 500L * attempt

                SafeVehicleLog.kiiWarn(
                    "[KII][REGISTER][FEATURE_RETRY] attempt=$attempt/$maxAttempts " +
                        "delayMs=$waitMs reason=${SafeVehicleLog.sanitize(message, accountId)}"
                )

                delay(waitMs.milliseconds)
                attempt++
            }
        }
    }

    /** 현재 사용자 우선 1:1 확인 후 미일치 시 전체 사용자 중 찾아 계정을 전환. */
    suspend fun loginWithFallback(
        imageBytes: ByteArray,
        action: String,
        requestId: String = UUID.randomUUID().toString()
    ): KiiAuthLoginResult = withSdkUse {
        SafeVehicleLog.kiiInfo("[KII][FACE_AUTH][START] requestId=$requestId action=$action")
        val requestStartedAt = SystemClock.elapsedRealtime()
        val sdk = api ?: initializeInternal()
        val currentUserId = try {
            sdk.getCurrentUser().getOrNull()?.id?.takeIf(String::isNotBlank)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            SafeVehicleLog.kiiWarn(
                "[KII][FACE_AUTH][CURRENT_USER_UNAVAILABLE] requestId=$requestId " +
                    "type=${error.javaClass.simpleName}"
            )
            null
        }

        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_FACE_AUTH][REQUEST] transport=KII_SDK operation=loginWithFallback " +
                "requestId=$requestId action=$action"
        )

        SafeVehicleLog.kiiPayload(
            appContext,
            "[HTTP][KII_FACE_AUTH][REQUEST_DATA] requestId=$requestId action=$action " +
                "sdkCurrentUserId=${currentUserId ?: "none"} imageBytes=${imageBytes.size} " +
                "imagePayload=[OMITTED_BINARY_BIOMETRIC_DATA]"
        )
        SafeVehicleLog.passengerAuthTrace(
            requestId,
            "KII_REQUEST",
            "action=$action sdkCurrentUserId=${currentUserId ?: "none"} imageBytes=${imageBytes.size}"
        )

        val result = try {
            sdk.loginWithFallback(imageBytes, action)
        } catch (error: Exception) {
            val durationMs  = SystemClock.elapsedRealtime() - requestStartedAt
            val cause       = SafeVehicleLog.summarize(error)

            SafeVehicleLog.kiiError(
                "[HTTP][KII_FACE_AUTH][EXCEPTION] requestId=$requestId action=$action " +
                    "httpStatus=${SafeVehicleLog.httpStatus(cause) ?: "not-exposed-by-sdk"} durationMs=$durationMs " +
                    "cause=$cause"
            )
            throw error
        }

        val durationMs = SystemClock.elapsedRealtime() - requestStartedAt

        if (!result.isSuccess) {
            SafeVehicleLog.passengerAuthTrace(
                requestId,
                "KII_RESPONSE",
                "sdkSuccess=false code=${result.code} durationMs=$durationMs"
            )
            SafeVehicleLog.kiiWarn(
                "[HTTP][KII_FACE_AUTH][RESPONSE] requestId=$requestId " +
                    "httpStatus=${SafeVehicleLog.httpStatus(result.message) ?: "not-exposed-by-sdk"} " +
                    "sdkSuccess=false ${formatErrorCode(result.code)} durationMs=$durationMs " +
                    "message=${SafeVehicleLog.sanitize(result.message)}"
            )

            val codeDetails     = formatErrorCode(result.code)
            val failureMessage  = appContext.getString(
                R.string.kii_error_face_authentication_failed,
                codeDetails,
                result.message
            )

            if (result.code == KiiAuthErrorCode.USER_NOT_FOUND) {
                SafeVehicleLog.kiiWarn(
                    "[KII][FACE_AUTH][USER_NOT_FOUND] requestId=$requestId action=$action $codeDetails " +
                        "message=${SafeVehicleLog.sanitize(result.message)}"
                )
                throw KiiUserNotFoundException(failureMessage)
            }

            error(failureMessage)
        }

        val login = checkNotNull(result.data) {
            appContext.getString(R.string.kii_error_face_auth_response_empty)
        }

        if (!login.isSuccess) {
            SafeVehicleLog.passengerAuthTrace(
                requestId,
                "KII_RESPONSE",
                "sdkSuccess=false authType=${login.authType} durationMs=$durationMs"
            )
            SafeVehicleLog.kiiWarn(
                "[HTTP][KII_FACE_AUTH][RESPONSE] requestId=$requestId sdkSuccess=false " +
                    "authType=${login.authType} durationMs=$durationMs " +
                    "message=${SafeVehicleLog.sanitize(login.message)}"
            )

            if (login.message.contains("USER_NOT_FOUND", ignoreCase = true)) {
                throw KiiUserNotFoundException(login.message)
            }

            error(
                login.message.ifBlank {
                    appContext.getString(R.string.kii_error_registered_user_not_found)
                }
            )
        }

        val user = checkNotNull(login.user) {
            appContext.getString(R.string.kii_error_face_auth_response_missing_user)
        }

        SafeVehicleLog.passengerAuthTrace(
            requestId,
            "KII_RESPONSE",
            "sdkSuccess=true responseKiiUserId=${user.id} authType=${login.authType} " +
                "durationMs=$durationMs"
        )

        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_FACE_AUTH][RESPONSE] requestId=$requestId " +
                "httpStatus=not-exposed-by-sdk sdkSuccess=true " +
                    "${formatErrorCode(result.code)} authType=${login.authType} durationMs=$durationMs"
        )

        SafeVehicleLog.kiiPayload(
            appContext,
            "[HTTP][KII_FACE_AUTH][RESPONSE_DATA] requestId=$requestId sdkSuccess=true " +
                "${formatErrorCode(result.code)} " +
                "authType=${login.authType} message=${SafeVehicleLog.sanitize(login.message)} " +
                "responseUserId=${user.id} name=${user.name} accountId=${user.accountId} " +
                "department=${user.department} registeredAt=${user.registeredAt} " +
                "updatedAt=${user.updatedAt} active=${user.isActive} " +
                "profileImagePathPresent=${!user.profileImagePath.isNullOrBlank()}"
        )

        SafeVehicleLog.kiiInfo(
            "[KII][FACE_AUTH][SUCCESS] requestId=$requestId action=$action " +
                "responseUserId=${user.id}"
        )
        login
    }

    /** 등록 전에 Kii 서버에서 계정 ID가 이미 사용 중인지 확인. */
    suspend fun checkAccountIdDuplicate(accountId: String): Boolean = withSdkUse {
        val sdk = api ?: initializeInternal()

        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_ACCOUNT_ID_CHECK][REQUEST] transport=KII_SDK " +
                "operation=checkAccountIdDuplicate accountIdPresent=${accountId.isNotBlank()}"
        )

        val isDuplicate = try {
            sdk.checkAccountIdDuplicate(accountId).getOrThrow()
        } catch (error: Exception) {
            SafeVehicleLog.kiiError(
                "[HTTP][KII_ACCOUNT_ID_CHECK][FAILURE] " +
                    "cause=${SafeVehicleLog.summarize(error, accountId)}"
            )
            throw error
        }

        SafeVehicleLog.kiiPayload(
            appContext,
            "[HTTP][KII_ACCOUNT_ID_CHECK][RESPONSE_DATA] sdkSuccess=true " +
                "accountIdPresent=${accountId.isNotBlank()} duplicate=$isDuplicate"
        )

        SafeVehicleLog.kiiInfo(
            "[KII][ACCOUNT_ID_CHECK][RESULT] duplicate=$isDuplicate"
        )

        isDuplicate
    }

    /** 로컬 저장 실패 등 등록 직후 SDK 사용자 레코드를 제거. */
    suspend fun deleteUser(userId: String) = withSdkUse {
        SafeVehicleLog.kiiInfo(
            "[HTTP][KII_DELETE_USER][REQUEST] transport=KII_SDK operation=deleteUser userId=$userId"
        )

        val result = try {
            (api ?: initializeInternal()).deleteUser(userId)
        } catch (error: Exception) {
            SafeVehicleLog.kiiError(
                "[HTTP][KII_DELETE_USER][EXCEPTION] userId=$userId " +
                    "httpStatus=${SafeVehicleLog.httpStatus(SafeVehicleLog.summarize(error)) ?: "not-exposed-by-sdk"} " +
                    "cause=${SafeVehicleLog.summarize(error, userId)}"
            )
            throw error
        }

        if (result.isSuccess) {
            SafeVehicleLog.kiiInfo(
                "[HTTP][KII_DELETE_USER][RESPONSE] httpStatus=not-exposed-by-sdk " +
                    "sdkSuccess=true userId=$userId"
            )

            SafeVehicleLog.kiiInfo("[KII][DELETE_USER][SUCCESS] userId=$userId")
        } else {
            val cause   = result.exceptionOrNull()
            val detail  = cause?.let { SafeVehicleLog.summarize(it, userId) }.orEmpty()

            SafeVehicleLog.kiiError(
                "[HTTP][KII_DELETE_USER][RESPONSE] httpStatus=${cause?.message?.let(SafeVehicleLog::httpStatus) ?: "not-exposed-by-sdk"} " +
                    "sdkSuccess=false userId=$userId cause=$detail"
            )

            error(
                appContext.getString(
                    R.string.kii_error_user_deletion_failed,
                    cause?.message.orEmpty()
                )
            )
        }
    }

    private fun randomPassword(): String {
        val alphabet    = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#"
        val random      = SecureRandom()
        return buildString(24) { repeat(24) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    /** 요청 중에는 종료를 기다리고, 새 요청은 차단한 뒤 SDK 스트림과 인스턴스를 정리. */
    suspend fun shutdown() = withContext(Dispatchers.IO) {
        shutdownRequested = true
        sdkUseMutex.withLock {
            val sdk = api ?: cleanupApi

            if (sdk == null) {
                SafeVehicleLog.kiiInfo("[KII][DISPOSE][SKIPPED] sdkInstanceAvailable=false")
                return@withLock
            }

            SafeVehicleLog.kiiInfo("[KII][DISPOSE][START]")

            runCatching { sdk.cancelActiveStream() }
                .onFailure { error ->
                    SafeVehicleLog.kiiWarn(
                        "[KII][DISPOSE][CANCEL_STREAM_FAILURE] " +
                            "cause=${SafeVehicleLog.summarize(error)}"
                    )
                }

            try {
                sdk.dispose()
                SafeVehicleLog.kiiInfo("[KII][DISPOSE][SUCCESS]")
            } catch (error: Exception) {
                SafeVehicleLog.kiiError(
                    "[KII][DISPOSE][FAILURE] cause=${SafeVehicleLog.summarize(error)}"
                )
            } finally {
                api         = null
                cleanupApi  = null
            }
        }
    }

    /** SDK 메서드를 직렬화해 종료가 진행 중인 요청보다 먼저 실행되지 않게 함. */
    private suspend fun <T> withSdkUse(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        check(!shutdownRequested) { "Kii SDK shutdown has already started" }

        sdkUseMutex.withLock {
            check(!shutdownRequested) { "Kii SDK shutdown has already started" }
            block()
        }
    }

    /** PDF 오류 코드 표의 숫자·심볼·설명을 Logcat 진단에 함께 기록. */
    private fun formatErrorCode(code: KiiAuthErrorCode): String =
        formatErrorCode(code.value, code.name)

    /** Java API의 미분류 콜백 코드(-1)를 포함해 원시 숫자 코드도 의미와 함께 표현. */
    private fun formatErrorCode(value: Int, enumName: String? = null): String {
        val codeName = enumName ?: when (value) {
            -1      -> "JAVA_UNCLASSIFIED_FAILURE"
            0       -> "DUPLICATE_FACE"
            1       -> "DUPLICATE_ACCOUNT_ID"
            2       -> "INVALID_IMAGE"
            3       -> "LIVENESS_FAILED"
            4       -> "TIMEOUT"
            5       -> "USER_NOT_FOUND"
            6       -> "INVALID_CREDENTIALS"
            7       -> "CANCELED"
            8       -> "UNKNOWN"
            9       -> "NULL"
            1000    -> "INITIALIZATION_FAILED"
            1001    -> "LICENSE_EXPIRED"
            1002    -> "LICENSE_CHECK_REQUIRED"
            else    -> "UNMAPPED"
        }

        val descriptionRes = when (value) {
            -1      -> R.string.kii_error_code_java_unclassified
            0       -> R.string.kii_error_code_duplicate_face
            1       -> R.string.kii_error_code_duplicate_account_id
            2       -> R.string.kii_error_code_invalid_image
            3       -> R.string.kii_error_code_liveness_failed
            4       -> R.string.kii_error_code_timeout
            5       -> R.string.kii_error_code_user_not_found
            6       -> R.string.kii_error_code_invalid_credentials
            7       -> R.string.kii_error_code_canceled
            8       -> R.string.kii_error_code_unknown
            9       -> R.string.kii_error_code_null
            1000    -> R.string.kii_error_code_initialization_failed
            1001    -> R.string.kii_error_code_license_expired
            1002    -> R.string.kii_error_code_license_check_required
            else    -> R.string.kii_error_code_unmapped
        }

        val description = appContext.getString(descriptionRes)
        return "sdkCode=$value sdkCodeName=$codeName sdkCodeDescription=$description"
    }
}

data class RegisteredKiiUser(
    val user: KiiAuthUser
)

class KiiUserNotFoundException(message: String) : IllegalStateException(message)

class KiiDuplicateAccountIdException(message: String) : IllegalStateException(message)

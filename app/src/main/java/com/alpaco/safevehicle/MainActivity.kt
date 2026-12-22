package com.alpaco.safevehicle

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.HashSet
import java.util.UUID
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * 로그인 후 메인 운행 화면과 설정 및 고객 관리 화면을 담당
 */
class MainActivity : ComponentActivity() {
    /** 얼굴이 감지되었을 때 기록할 승하차 유형 */
    private enum class PassengerAction {
        BOARDING,
        ALIGHTING
    }

    /** 각 알림 상황에 맞춰 재생하는 차임 유형 */
    private enum class AlertChime {
        BOARDING_PROMPT,
        BOARDING_RECORDED,
        ALIGHTING_RECORDED,
        ALIGHTING_COMPLETED
    }

    companion object {
        /** 앱 설정과 로컬 로그인 정보를 공유하는 SharedPreferences 파일명 */
        const val PREFS = "safe_vehicle_preferences"

        /** 로그인 상태를 기록하는 SharedPreferences 키 */
        const val KEY_LOGGED_IN = "logged_in"

        /** 메인 운행 화면을 식별하는 화면 상태값 */
        const val SCREEN_MAIN = "main"

        /** LoginActivity에서 새 인증으로 진입했음을 표시하는 Intent 키 */
        const val EXTRA_NEW_LOGIN = "extra_new_login"

        /** 로컬에 저장하는 탑승 인원 키 */
        private const val KEY_BOARDING_COUNT = "boarding_count"

        /** 현재 운행에서 지금까지 탑승 처리한 전체 인원 키 */
        private const val KEY_TOTAL_BOARDING_COUNT = "total_boarding_count"

        /** 로컬에 저장하는 하차 인원 키 */
        private const val KEY_ALIGHTING_COUNT = "alighting_count"

        /** 현재 운행에서 얼굴 인증으로 탑승 처리한 로컬 고객 ID 집합 */
        private const val KEY_AUTO_BOARDED_CUSTOMERS = "auto_boarded_customer_ids"

        /** 현재 운행에서 얼굴 인증으로 하차 처리한 로컬 고객 ID 집합 */
        private const val KEY_AUTO_ALIGHTED_CUSTOMERS = "auto_alighted_customer_ids"

        /** 인원 수의 최초 초기화가 끝났는지 기록하는 키 */
        private const val KEY_COUNTERS_INITIALIZED = "passenger_counts_initialized"

        /** 최초 탑승 안내음 설정을 저장하는 키 */
        private const val KEY_SOUND_BOARDING_PROMPT = "sound_boarding_prompt_enabled"

        /** 승하차 기록음 설정을 저장하는 키 */
        private const val KEY_SOUND_PASSENGER_RECORDED = "sound_passenger_recorded_enabled"

        /** 전체 하차 완료음 설정을 저장하는 키 */
        private const val KEY_SOUND_ALIGHTING_COMPLETED = "sound_alighting_completed_enabled"

        /** 기존 설치에서 사용하던 상호명 기본값을 한 번만 정리했는지 기록 */
        private const val KEY_ORGANIZATION_DEFAULT_MIGRATION = "organization_default_migration_v1"

        /** 새 운행을 선택하거나 시작 시 탑승 인원이 없을 때 승하차 기록을 초기화 */
        fun resetPassengerCounters(context: android.content.Context) {
            context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
                .edit(commit = true) {
                    putInt(KEY_BOARDING_COUNT, 0)
                        .putInt(KEY_TOTAL_BOARDING_COUNT, 0)
                        .putInt(KEY_ALIGHTING_COUNT, 0)
                        .putStringSet(KEY_AUTO_BOARDED_CUSTOMERS, emptySet())
                        .putStringSet(KEY_AUTO_ALIGHTED_CUSTOMERS, emptySet())
                        .putBoolean(KEY_COUNTERS_INITIALIZED, true)
                }
        }

        /** 승하차 기록 직후 프레임 감지가 흔들리는 동안 중복 기록을 막는 대기 시간 */
        private const val POST_RECORD_FACE_COOLDOWN_MS = 3_000L
    }

    private val navy = Color.rgb(20, 42, 67)
    private val teal = Color.rgb(22, 166, 161)
    private val blue = Color.rgb(52, 120, 246)
    private val orange = Color.rgb(239, 138, 66)
    private val muted = Color.rgb(111, 129, 146)
    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val customerDb by lazy { CustomerDatabase(this) }
    private val kiiAuth by lazy { KiiSecureAuthManager(applicationContext) }
    private var currentScreen = SCREEN_MAIN
    private var cameraPreview: PhoneCameraPreview? = null
    private var capturedBitmap: Bitmap? = null
    private var customerPhotoImageView: ImageView? = null
    private var customerPhotoLabelView: TextView? = null
    private var customerPhotoPlaceholderView: TextView? = null
    private var selectedCustomerIds = mutableSetOf<Long>()
    private var listQuery = ""
    private var editingCustomerId: Long?        = null
    /** 홈의 미등록 얼굴 안내에서 시작한 등록 흐름은 고객 목록에서 뒤로 가면 홈으로 복귀한다. */
    private var returnHomeAfterUnregisteredRegistration = false
    /** 미등록자 등록 화면에 들어가기 전에 선택했던 승하차 동작 */
    private var pendingUnregisteredPassengerAction: PassengerAction? = null
    private var boardingCountLabel: TextView?   = null
    private var alightingCountLabel: TextView?  = null
    private var boardingActionButton: Button?   = null
    private var alightingActionButton: Button?  = null
    private var manualAdjustmentAction = PassengerAction.BOARDING
    private var manualAdjustmentBoardingCount: TextView?    = null
    private var manualAdjustmentAlightingCount: TextView?   = null
    private var manualAdjustmentActionTitle: TextView?      = null
    private var manualAdjustmentDecreaseButton: Button?     = null
    private var manualAdjustmentIncreaseButton: Button?     = null
    private var detectedFaceBitmap: Bitmap?     = null
   private var faceActionDialog: AlertDialog?   = null
    private var isAuthenticatingPassenger       = false
    private var isExitingApp                    = false
    private var pendingUnregisteredRegistrationPhoto: Bitmap? = null

    private var activeNotificationView: View?   = null
    private var notificationRemoval: Runnable?  = null
    private var alertMediaPlayer: MediaPlayer?  = null
    private val pendingAlertChimes = ArrayDeque<AlertChime>()
    private var activePassengerAction: PassengerAction? = null
    private var shouldOfferTripRecovery = false
    private var isTripRecoveryPromptShowing = false
    private var isActivityResumed = false
    private var pendingAlightingCompletedDialog = false
    private var alightingCompletedDialog: AlertDialog? = null
    private val notificationHandler = Handler(Looper.getMainLooper())

    private lateinit var cameraPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var customerPhotoCaptureLauncher: ActivityResultLauncher<Intent>


    /** 로컬 로그인 여부를 확인해 인증되지 않은 사용자는 LoginActivity로 보낸다. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SafeVehicleLog.configure(this)

        // 운행 중 볼륨 버튼이 일반 미디어 음량을 조절하도록 연결
        volumeControlStream = AudioManager.STREAM_MUSIC

        migrateDefaultOrganizationName()
        migratePassengerCountersToCurrentOnboardCount()
        initializePassengerCounters()

        cameraPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (!granted) {
                return@registerForActivityResult
            }

            when (currentScreen) {
                SCREEN_MAIN -> renderMain()
                "customerForm" -> {
                    cameraPreview?.closeCamera()
                    cameraPreview = null

                    renderCustomerForm(
                        editingCustomerId?.let(customerDb::getById),
                        capturedBitmap
                    )
                }
            }
        }

        customerPhotoCaptureLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode != RESULT_OK) {
                return@registerForActivityResult
            }

            val photoPath = result.data?.getStringExtra(
                CustomerPhotoCaptureActivity.EXTRA_PHOTO_PATH
            ) ?: return@registerForActivityResult

            val photoFile   = File(photoPath)
            val bitmap      = BitmapFactory.decodeFile(photoPath)

            photoFile.delete()

            if (bitmap == null) {
                showCardNotification(R.string.customer_capture_error_photo)
                return@registerForActivityResult
            }

            capturedBitmap?.takeIf { it !== bitmap }?.recycle()

            capturedBitmap = bitmap
            customerPhotoImageView?.setImageBitmap(bitmap)

            customerPhotoImageView?.visibility          = View.VISIBLE
            customerPhotoPlaceholderView?.visibility    = View.GONE

            customerPhotoLabelView?.setText(R.string.customer_photo_captured)
            customerPhotoLabelView?.visibility = View.VISIBLE

            showCardNotification(R.string.customer_toast_photo_captured)
        }

        onBackPressedDispatcher.addCallback(
            this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBackNavigation()
        })

        if (!prefs.getBoolean(KEY_LOGGED_IN, false)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }

        if (savedInstanceState == null) {
            val onboardCount = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
            if (onboardCount > 0) {
                shouldOfferTripRecovery = true
                SafeVehicleLog.info(
                    "[PASSENGER][TRIP_RECOVERY][AVAILABLE] onboard=$onboardCount " +
                        "alighted=${prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceAtLeast(0)}"
                )
            } else {
                resetPassengerCounters(this)
                SafeVehicleLog.info(
                    "[PASSENGER][COUNTERS][RESET] reason=no_onboard_passengers_at_start"
                )
            }
        }

        lifecycleScope.launch {
            runCatching { kiiAuth.initialize() }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    SafeVehicleLog.error(
                        "[KII][INIT][ACTIVITY_FAILURE] type=${error.javaClass.simpleName} " +
                            "cause=${SafeVehicleLog.summarize(error)}"
                    )

                    if (!isExitingApp && !isFinishing && !isDestroyed) {
                        showToast(
                            getString(R.string.kii_activity_init_failure_toast),
                            Toast.LENGTH_LONG,
                            "KII_INIT_FAILURE"
                        )
                    }
                }
        }

        renderMain()
        if (shouldOfferTripRecovery) {
            shouldOfferTripRecovery = false
            showTripRecoveryPrompt()
        }
    }

    /** 앱 재실행 시 남은 탑승 기록을 이어갈지 새 운행으로 초기화할지 묻는다. */
    private fun showTripRecoveryPrompt() {
        val onboardCount = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        val alightedCount = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceAtLeast(0)
        isTripRecoveryPromptShowing = true

        showCardAlertDialog(
            title = getString(R.string.passenger_trip_recovery_title),
            message = getString(
                R.string.passenger_trip_recovery_message,
                onboardCount,
                alightedCount
            ),
            positiveText = getString(R.string.passenger_trip_continue),
            negativeText = getString(R.string.passenger_trip_new),
            cancelable = false,
            onPositive = {
                isTripRecoveryPromptShowing = false
                cameraPreview?.resumeFaceDetection(
                    waitForFaceToLeave = false,
                    cooldownAfterResumeMs = 350L
                )
                SafeVehicleLog.info(
                    "[PASSENGER][TRIP_RECOVERY][CONTINUE] onboard=$onboardCount " +
                        "alighted=$alightedCount"
                )
            },
            onNegative = {
                isTripRecoveryPromptShowing = false
                resetPassengerCounters(this)
                updateCounterViews(0, 0)
                cameraPreview?.resumeFaceDetection(
                    waitForFaceToLeave = false,
                    cooldownAfterResumeMs = 350L
                )
                SafeVehicleLog.info(
                    "[PASSENGER][TRIP_RECOVERY][NEW_TRIP] previousOnboard=$onboardCount " +
                        "previousAlighted=$alightedCount"
                )
            }
        )
    }

    /** 새 설치 후 첫 메인 실행에서만 탑승·하차 수를 0으로 초기화 */
    private fun initializePassengerCounters() {
        if (prefs.getBoolean(KEY_COUNTERS_INITIALIZED, false)) {
            return
        }

        prefs.edit {
            putInt(KEY_BOARDING_COUNT, 0)
                .putInt(KEY_TOTAL_BOARDING_COUNT, 0)
                .putInt(KEY_ALIGHTING_COUNT, 0)
                .putBoolean(KEY_COUNTERS_INITIALIZED, true)
        }
    }

    /** 기존 누적 탑승 수를 현재 탑승 인원과 전체 탑승 수로 나눠 이전 값을 보존 */
    private fun migratePassengerCountersToCurrentOnboardCount() {
        if (prefs.contains(KEY_TOTAL_BOARDING_COUNT)) {
            prefs.edit { putBoolean(KEY_COUNTERS_INITIALIZED, true) }
            return
        }

        val previousBoarding    = prefs.getInt(KEY_BOARDING_COUNT, 0)
            .coerceAtLeast(0)

        val previousAlighting   = prefs.getInt(KEY_ALIGHTING_COUNT, 0)
            .coerceIn(0, previousBoarding)

        val currentOnboard = (previousBoarding - previousAlighting).coerceAtLeast(0)

        prefs.edit {
            putInt(KEY_BOARDING_COUNT, currentOnboard)
                .putInt(KEY_TOTAL_BOARDING_COUNT, previousBoarding)
                .putInt(KEY_ALIGHTING_COUNT, previousAlighting)
                .putBoolean(KEY_COUNTERS_INITIALIZED, true)
        }
    }

    /** 공통 XML 페이지 틀을 만들고 제목, 뒤로가기 동작, 화면 본문 컨테이너를 연결 */
    private fun setPage(
        screen: String,
        title: String? = null,
        back: (() -> Unit)? = null
    ): LinearLayout {
        clearManualAdjustmentViews()

        if (currentScreen != screen) {
            cameraPreview?.closeCamera()
            cameraPreview = null
        }

        currentScreen = screen

        val root        = layoutInflater.inflate(R.layout.screen_page, null)
        val titleView   = root.findViewById<TextView>(R.id.pageTitle)

        titleView.text = title.orEmpty()

        root.findViewById<TextView>(R.id.pageBack).apply {
            visibility = if (back == null) {
                View.GONE
            } else {
                View.VISIBLE
            }

            setOnClickListener { back?.invoke() }
        }

        val content = root.findViewById<LinearLayout>(R.id.pageContent)

        setContentView(root)
        applyWindowInsets(root)

        return content
    }

    /** Android 시스템 상태 표시줄과 내비게이션 바의 영역만큼 화면 여백을 보정 */
    private fun applyWindowInsets(root: View) {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val lightSystemBars = currentScreen == SCREEN_MAIN

        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = lightSystemBars
            isAppearanceLightNavigationBars = lightSystemBars
        }

        val baseLeft    = root.paddingLeft
        val baseTop     = root.paddingTop
        val baseRight   = root.paddingRight
        val baseBottom  = root.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                baseLeft    + systemBars.left,
                baseTop     + systemBars.top,
                baseRight   + systemBars.right,
                baseBottom  + maxOf(systemBars.bottom, ime.bottom)
            )
            insets
        }

        ViewCompat.requestApplyInsets(root)
    }

    /** 화면별 XML 본문을 공통 페이지의 스크롤 컨테이너에 추가 */
    private fun inflatePageContent(layoutId: Int, content: LinearLayout): View =
        layoutInflater.inflate(layoutId, content, false).also(content::addView)

    /** 저장된 상호명이 없으면 빈 문자열을 반환 */
    private fun organizationName(): String =
        prefs.getString("organization", "").orEmpty().trim()

    /** 이전 앱에서 자동 저장한 기본 상호명을 최초 한 번 제거하고 사용자 입력값은 유지 */
    private fun migrateDefaultOrganizationName() {
        if (prefs.getBoolean(KEY_ORGANIZATION_DEFAULT_MIGRATION, false)) {
            return
        }

        val savedName = prefs.getString("organization", null)
        val oldDefaultNames = setOf(
            getString(R.string.main_org_default),
            getString(R.string.main_org_legacy_default)
        )

        prefs.edit {
            if (savedName in oldDefaultNames) {
                remove("organization")
            }

            putBoolean(KEY_ORGANIZATION_DEFAULT_MIGRATION, true)
        }
    }

    /** 메인 XML을 표시하고 사업장명, 전면 카메라 권한, 인원 수 및 수동 기록 버튼을 연결 */
    @SuppressLint("InflateParams")
    private fun renderMain() {
        if (currentScreen != SCREEN_MAIN) {
            cameraPreview?.closeCamera()
            cameraPreview = null
        }

        currentScreen = SCREEN_MAIN

        activePassengerAction   = null
        detectedFaceBitmap      = null

        val root = layoutInflater.inflate(R.layout.screen_main, null)

        setContentView(root)
        applyWindowInsets(root)

        root.findViewById<TextView>(R.id.organizationTitle).apply {
            text = organizationName().ifBlank { getString(R.string.main_org_prompt) }
            setOnClickListener { renderOrgEditor() }
        }

        root.findViewById<View>(R.id.settingsButton).setOnClickListener { renderSettings() }

        val cameraContainer     = root.findViewById<FrameLayout>(R.id.cameraContainer)
        val cameraPermission    = checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        if (cameraPermission) {
            val cameraStage = FrameLayout(this).apply {
                setBackgroundResource(R.drawable.bg_customer_capture_circle)
                clipToOutline = true
            }

            val stageSize = dp(320)
            cameraContainer.addView(
                cameraStage,
                FrameLayout.LayoutParams(
                    stageSize,
                    stageSize,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply {
                    bottomMargin = dp(24)
                }
            )

            val progressRing = FaceCaptureProgressView(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            val cameraStatusLabel = TextView(this).apply {
                text            = getString(R.string.camera_status_preparing)
                textSize        = 13f
                maxLines        = 2
                isSingleLine    = false
                ellipsize       = TextUtils.TruncateAt.END
                maxWidth        = dp(320)
                gravity         = Gravity.CENTER

                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                setBackgroundResource(R.drawable.bg_camera_status_badge)
            }

            cameraContainer.addView(
                cameraStatusLabel,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = dp(8)
                }
            )

            val preview = PhoneCameraPreview(this).apply {
                setBackgroundColor(Color.rgb(24, 36, 48))
                hideStatusBadge()

                onStatusChanged = { statusResource ->
                    cameraStatusLabel.setText(statusResource)
                }

                onFaceDetected = { bitmap ->
                    if (isTripRecoveryPromptShowing) {
                        bitmap.recycle()
                    } else {
                        detectedFaceBitmap = bitmap
                        val action = activePassengerAction

                        if (action == null) {
                            showFaceActionPrompt()
                        } else if (!isAuthenticatingPassenger) {
                            authenticateDetectedPassenger(action, bitmap)
                        } else {
                            bitmap.recycle()
                        }
                    }
                }

                onFaceLeft = {
                    detectedFaceBitmap = null
                }

                onFaceAlignmentProgress = { progress ->
                    progressRing.setProgress(progress)
                }
            }

            cameraPreview = preview

            cameraStage.addView(
                preview,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            cameraStage.addView(
                View(this).apply {
                    setBackgroundResource(R.drawable.bg_customer_capture_face_guide)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                FrameLayout.LayoutParams(dp(190), dp(228), Gravity.CENTER)
            )

            cameraStage.addView(
                progressRing,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            preview.start()
        } else {
            val permissionPanel = LinearLayout(this).apply {
                orientation     = LinearLayout.VERTICAL
                gravity         = Gravity.CENTER

                background = roundRect(Color.rgb(24, 36, 48), 18)
                setPadding(dp(18), dp(24), dp(18), dp(24))
            }

            permissionPanel.addView(
                label(getString(R.string.camera_permission_required),
                    14f, Color.WHITE, true).apply {
                    gravity = Gravity.CENTER
                }
            )

            permissionPanel.addView(
                whiteButton(getString(R.string.camera_permission_button)) {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }.withMargins(top = 14)
            )

            cameraContainer.addView(
                permissionPanel,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        val boarding =
            prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)

        val totalBoarding =
            prefs.getInt(KEY_TOTAL_BOARDING_COUNT, boarding).coerceAtLeast(boarding)

        val alighting = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceIn(0, totalBoarding)

        if (prefs.getInt(KEY_ALIGHTING_COUNT, 0) != alighting) {
            prefs.edit { putInt(KEY_ALIGHTING_COUNT, alighting) }
        }

        root.findViewById<LinearLayout>(R.id.boardingCard).background =
            roundRect(Color.WHITE, 16, Color.rgb(230, 237, 243))

        root.findViewById<LinearLayout>(R.id.alightingCard).background =
            roundRect(Color.WHITE, 16, Color.rgb(230, 237, 243))

        boardingCountLabel = root.findViewById<TextView>(R.id.boardingCount).apply {
            text = getString(R.string.count_format, boarding)
        }

        alightingCountLabel = root.findViewById<TextView>(R.id.alightingCount).apply {
            text = getString(R.string.count_format, alighting)
        }

        boardingActionButton = root.findViewById<Button>(R.id.boardingAction).apply {
            isAllCaps   = false
            background  = roundRect(blue, 15)

            setOnClickListener {
                selectPassengerAction(PassengerAction.BOARDING, resetPreview = true)
            }
        }

        alightingActionButton = root.findViewById<Button>(R.id.alightingAction).apply {
            isAllCaps   = false
            background  = roundRect(orange, 15)

            setOnClickListener {
                selectPassengerAction(PassengerAction.ALIGHTING, resetPreview = true)
            }
        }

        updateCounterViews(boarding, alighting)
    }

    /** 설정 메뉴 XML에 저장된 사업장명과 고객·계정 메뉴의 이동 동작을 연결 */
    private fun renderSettings() {
        val content = setPage("settings", getString(R.string.settings)) { renderMain() }
        val screen  = inflatePageContent(R.layout.screen_settings_content, content)

        screen.findViewById<TextView>(R.id.orgValue).text =
            organizationName().ifBlank { getString(R.string.main_org_prompt) }

        screen.findViewById<LinearLayout>(R.id.orgMenu).apply {
            background = roundRect(Color.WHITE, 14, Color.rgb(230, 237, 243))
            setOnClickListener { renderOrgEditor() }
        }

        screen.findViewById<LinearLayout>(R.id.customerMenu).apply {
            background = roundRect(Color.WHITE, 14, Color.rgb(230, 237, 243))

            setOnClickListener {
                selectedCustomerIds.clear()
                listQuery = ""

                renderCustomerList()
            }
        }

        screen.findViewById<LinearLayout>(R.id.manualAdjustmentMenu).apply {
            background = roundRect(Color.WHITE, 14, Color.rgb(230, 237, 243))

            visibility = if (activePassengerAction == null) View.GONE else View.VISIBLE
            setOnClickListener { renderManualAdjustment() }
        }

        screen.findViewById<LinearLayout>(R.id.passwordMenu).apply {
            background = roundRect(Color.WHITE, 14, Color.rgb(230, 237, 243))
            setOnClickListener { renderPasswordChange() }
        }

        screen.findViewById<LinearLayout>(R.id.legalMenu).apply {
            background = roundRect(Color.WHITE, 14, Color.rgb(230, 237, 243))
            setOnClickListener { renderLegalInfo() }
        }

        bindSoundSetting(
            screen.findViewById(R.id.boardingPromptSoundSwitch),
            KEY_SOUND_BOARDING_PROMPT
        )

        bindSoundSetting(
            screen.findViewById(R.id.passengerRecordedSoundSwitch),
            KEY_SOUND_PASSENGER_RECORDED
        )

        bindSoundSetting(
            screen.findViewById(R.id.alightingCompletedSoundSwitch),
            KEY_SOUND_ALIGHTING_COMPLETED
        )
    }

    /** 설정 안에서만 접근할 수 있는 별도 수동 인원 조정 화면을 표시 */
    private fun renderManualAdjustment() {
        val selectedAction = activePassengerAction ?: run {
            renderSettings()
            return
        }

        manualAdjustmentAction = selectedAction

        val content = setPage("manualAdjustment", getString(R.string.manual_adjustment_title)) {
            renderMain()
        }

        val screen = inflatePageContent(R.layout.screen_manual_adjustment_content, content)

        manualAdjustmentBoardingCount   = screen.findViewById(R.id.manualAdjustmentBoardingCount)
        manualAdjustmentAlightingCount  = screen.findViewById(R.id.manualAdjustmentAlightingCount)
        manualAdjustmentActionTitle     = screen.findViewById(R.id.manualAdjustmentActionTitle)
        manualAdjustmentDecreaseButton  = screen.findViewById<Button>(
            R.id.manualAdjustmentDecreaseButton
        ).apply {
            isAllCaps = false
            disableSystemButtonShadow()
            setOnClickListener { adjustManualPassengerCount(-1) }
        }

        manualAdjustmentIncreaseButton = screen.findViewById<Button>(
            R.id.manualAdjustmentIncreaseButton
        ).apply {
            isAllCaps = false
            disableSystemButtonShadow()
            setTextColor(Color.WHITE)
            setOnClickListener { adjustManualPassengerCount(1) }
        }

        updateManualAdjustmentViews()
    }

    /** 수동 조정 화면과 현재 탑승·하차 수, 조정 방향별 버튼 상태를 갱신 */
    private fun updateManualAdjustmentViews() {
        val boarding        = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        val totalBoarding   = prefs.getInt(KEY_TOTAL_BOARDING_COUNT, boarding)
            .coerceAtLeast(boarding)
        val alighting       = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceIn(0, totalBoarding)

        manualAdjustmentBoardingCount?.text     = getString(R.string.count_format, boarding)
        manualAdjustmentAlightingCount?.text    = getString(R.string.count_format, alighting)

        manualAdjustmentActionTitle?.setText(
            if (manualAdjustmentAction == PassengerAction.BOARDING) {
                R.string.manual_adjustment_boarding_selected
            } else {
                R.string.manual_adjustment_alighting_selected
            }
        )

        val isBoarding      = manualAdjustmentAction == PassengerAction.BOARDING
        val modeIsActive    = activePassengerAction == manualAdjustmentAction

        manualAdjustmentIncreaseButton?.background = roundRect(
            if (isBoarding) blue else orange, 10
        )

        val canUndo = if (isBoarding) boarding > 0 && totalBoarding > alighting else alighting > 0
        val canAdd = isBoarding || boarding > 0

        manualAdjustmentDecreaseButton?.isEnabled = modeIsActive && canUndo
        manualAdjustmentDecreaseButton?.alpha = if (modeIsActive && canUndo) 1f else 0.45f
        manualAdjustmentIncreaseButton?.isEnabled = modeIsActive && canAdd
        manualAdjustmentIncreaseButton?.alpha = if (modeIsActive && canAdd) 1f else 0.45f
    }

    /** 수동 조정 선택 방향으로 한 명을 직접 추가하거나 마지막 기록을 되돌림 */
    private fun adjustManualPassengerCount(change: Int) {
        if (activePassengerAction != manualAdjustmentAction) return

        val boarding = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        val totalBoarding = prefs.getInt(KEY_TOTAL_BOARDING_COUNT, boarding)
            .coerceAtLeast(boarding)
        val alighting = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceIn(0, totalBoarding)

        val nextBoarding: Int
        val nextTotalBoarding: Int
        val nextAlighting: Int

        when (manualAdjustmentAction) {
            PassengerAction.BOARDING -> {
                if (change > 0) {
                    nextBoarding = if (boarding == 0) 1 else boarding + 1
                    nextTotalBoarding = if (boarding == 0) 1 else totalBoarding + 1
                    nextAlighting = if (boarding == 0) 0 else alighting
                } else {
                    if (boarding <= 0 || totalBoarding <= alighting) return
                    nextBoarding = boarding - 1
                    nextTotalBoarding = totalBoarding - 1
                    nextAlighting = alighting
                }
            }

            PassengerAction.ALIGHTING -> {
                if (change > 0) {
                    if (boarding <= 0 || alighting >= totalBoarding) return
                    nextBoarding = boarding - 1
                    nextTotalBoarding = totalBoarding
                    nextAlighting = alighting + 1
                } else {
                    if (alighting <= 0) return
                    nextBoarding = boarding + 1
                    nextTotalBoarding = totalBoarding
                    nextAlighting = alighting - 1
                }
            }
        }

        prefs.edit {
            putInt(KEY_BOARDING_COUNT, nextBoarding)
                .putInt(KEY_TOTAL_BOARDING_COUNT, nextTotalBoarding)
                .putInt(KEY_ALIGHTING_COUNT, nextAlighting)
            if (nextBoarding == 0) {
                putStringSet(KEY_AUTO_BOARDED_CUSTOMERS, emptySet())
                    .putStringSet(KEY_AUTO_ALIGHTED_CUSTOMERS, emptySet())
            }
        }

        updateCounterViews(nextBoarding, nextAlighting)
        updateManualAdjustmentViews()

        if (change > 0) {
            val recordedMessage = if (manualAdjustmentAction == PassengerAction.BOARDING) {
                R.string.camera_status_boarding_recorded
            } else {
                R.string.camera_status_alighting_recorded
            }

            showCardNotification(recordedMessage)
            playPassengerRecordedChime(manualAdjustmentAction)

            if (manualAdjustmentAction == PassengerAction.ALIGHTING && nextBoarding == 0) {
                playAlertChime(AlertChime.ALIGHTING_COMPLETED)
                showAlightingCompletedDialog()
            }
        } else {
            val undoMessage = if (manualAdjustmentAction == PassengerAction.BOARDING) {
                R.string.manual_count_boarding_undone
            } else {
                R.string.manual_count_alighting_undone
            }

            showCardNotification(undoMessage)
        }
    }

    /** 화면 이동 전 이전 수동 조정 화면의 뷰 참조를 해제 */
    private fun clearManualAdjustmentViews() {
        manualAdjustmentBoardingCount   = null
        manualAdjustmentAlightingCount  = null
        manualAdjustmentActionTitle     = null
        manualAdjustmentDecreaseButton  = null
        manualAdjustmentIncreaseButton  = null
    }

    /** 얼굴정보·아동 동의·문자 알림·보관과 삭제 기준을 설명하는 안내 화면을 표시 */
    private fun renderLegalInfo() {
        val content = setPage("legal", getString(R.string.legal_screen_title)) {
            renderSettings()
        }

        val screen = inflatePageContent(R.layout.screen_legal_content, content)

        bindLegalLink(
            screen,
            R.id.legalLinkOrdinance,
            "https://www.law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1029720757"
        )

        bindLegalLink(
            screen,
            R.id.legalLinkChildren,
            "https://law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1034516085"
        )

        bindLegalLink(
            screen,
            R.id.legalLinkSensitive,
            "https://www.law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1029335227"
        )

        bindLegalLink(
            screen,
            R.id.legalLinkDisposal,
            "https://www.law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1034516739"
        )

        bindLegalLink(
            screen,
            R.id.legalLinkConsent,
            "https://www.law.go.kr/LSW/lsInfoP.do?lsiSeq=283839"
        )

        bindLegalLink(
            screen,
            R.id.legalLinkSecurity,
            "https://www.law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1034516269"
        )
    }

    /** 조문 안내 항목을 눌렀을 때 국가법령정보센터의 해당 조문을 외부 브라우저로 엶 */
    private fun bindLegalLink(screen: View, viewId: Int, url: String) {
        screen.findViewById<TextView>(viewId).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }
    }

    /** 저장된 사운드 사용 여부를 스위치와 연결하고 변경 값을 로컬에 유지 */
    private fun bindSoundSetting(
        @SuppressLint("UseSwitchCompatOrMaterialCode")
        soundSwitch: android.widget.Switch, preferenceKey: String) {
        soundSwitch.isChecked = prefs.getBoolean(preferenceKey, true)
        soundSwitch.setOnCheckedChangeListener { _, enabled ->
            prefs.edit { putBoolean(preferenceKey, enabled) }

            if (!enabled) {
                stopAlertSounds()
            }
        }
    }

    /** 현재 상호명을 입력란에 채우고 변경 값을 검증해 로컬 설정에 저장 */
    private fun renderOrgEditor() {
        val content = setPage("org", getString(R.string.org_screen_title)) { renderSettings() }
        val screen = inflatePageContent(R.layout.screen_org_content, content)

        val current = screen.findViewById<EditText>(R.id.organizationInput).apply {
            setText(organizationName())
            setSelection(text.length)
        }

        screen.findViewById<Button>(R.id.saveOrganization).setOnClickListener {
            val value = current.text.toString().trim()

            if (value.isEmpty()) {
                current.error = getString(R.string.org_error_empty)
            } else {
                prefs.edit { putString("organization", value) }

                showCardNotification(R.string.org_saved_toast)
                renderSettings()
            }
        }

        screen.findViewById<Button>(R.id.cancelOrganization).setOnClickListener { renderSettings() }
    }

    /** 새 비밀번호와 확인 값의 규칙 및 일치 여부를 검사하고 변경 버튼을 제어 */
    private fun renderPasswordChange() {
        val content = setPage("password",
            getString(R.string.password_change_title)) { renderSettings() }

        val screen = inflatePageContent(R.layout.screen_password_content, content)

        val newPassword     = screen.findViewById<EditText>(R.id.newPassword)
        val confirmPassword = screen.findViewById<EditText>(R.id.confirmPassword)

        bindPasswordEye(newPassword, screen.findViewById(R.id.newPasswordEye))
        bindPasswordEye(confirmPassword, screen.findViewById(R.id.confirmPasswordEye))

        val matchStatus = screen.findViewById<TextView>(R.id.passwordMatchStatus)
        val change = screen.findViewById<Button>(R.id.changePasswordButton).apply {
            background = roundRect(teal, 14)
            setOnClickListener {
                val accountId = prefs.getString("account_id", "").orEmpty()

                savePasswordAccount(accountId, newPassword.text.toString())
                showCardAlertDialog(
                    title        = getString(R.string.password_changed_title),
                    message      = getString(R.string.password_changed_message),
                    positiveText = getString(R.string.confirm),
                    onPositive   = { renderSettings() }
                )
            }
        }

        change.isEnabled    = false
        change.alpha        = .55f

        val validate = {
            val pw      = newPassword.text.toString()
            val confirm = confirmPassword.text.toString()
            val valid   = isValidPassword(pw)
            val matches = confirm.isNotEmpty() && pw == confirm

            change.isEnabled = valid && matches
            change.alpha = if (change.isEnabled) {
                1f
            } else {
                .55f
            }

            when {
                pw.isEmpty() && confirm.isEmpty() -> {
                    matchStatus.setText(R.string.password_initial_status)
                    matchStatus.setTextColor(muted)
                }

                !valid -> {
                    matchStatus.setText(R.string.password_status_invalid)
                    matchStatus.setTextColor(Color.rgb(196, 82, 82))
                }

                confirm.isEmpty() -> {
                    matchStatus.setText(R.string.password_status_confirm_needed)
                    matchStatus.setTextColor(muted)
                }

                matches -> {
                    matchStatus.setText(R.string.password_status_match)
                    matchStatus.setTextColor(Color.rgb(22, 139, 117))
                }

                else -> {
                    matchStatus.setText(R.string.password_status_mismatch)
                    matchStatus.setTextColor(Color.rgb(196, 82, 82))
                }
            }
        }
        // 두 입력란 어느 쪽이 바뀌어도 유효성 상태와 버튼 활성화를 다시 계산
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = validate()
            override fun afterTextChanged(s: Editable?) = Unit
        }

        newPassword.addTextChangedListener(watcher)
        confirmPassword.addTextChangedListener(watcher)
    }

    /** 고객 DB 검색 결과를 표시하고 검색, 선택 삭제, 전체 삭제, 신규 등록 동작을 연결 */
    private fun renderCustomerList() {
        val content = setPage(
            "customers", getString(R.string.customer_list_title)) {
            navigateBackFromCustomerList()
        }

        customerPhotoImageView          = null
        customerPhotoLabelView          = null
        customerPhotoPlaceholderView    = null

        val screen  = inflatePageContent(R.layout.screen_customers_content, content)
        val totalCustomers = customerDb.all().size

        if (totalCustomers == 0) {
            listQuery = ""
            selectedCustomerIds.clear()
        }

        screen.findViewById<TextView>(R.id.customerCount).text = getString(
            R.string.customer_count_format,
            totalCustomers
        )

        val search = screen.findViewById<EditText>(R.id.customerSearch).apply {
            setText(listQuery)

            imeOptions = EditorInfo.IME_ACTION_SEARCH
            visibility = if (totalCustomers == 0) View.GONE else View.VISIBLE
        }

        screen.findViewById<LinearLayout>(R.id.customerManagementControls).visibility =
            if (totalCustomers == 0) View.GONE else View.VISIBLE

        val selectAll = screen.findViewById<CheckBox>(R.id.selectAllCustomers)
        val updateSelectAllState = {
            val visibleIds = customerDb.search(listQuery).map(Customer::id)

            selectAll.setOnCheckedChangeListener(null)
            selectAll.isChecked = visibleIds.isNotEmpty() &&
                visibleIds.all(selectedCustomerIds::contains)

            selectAll.setOnCheckedChangeListener { _, checked ->
                if (checked) {
                    selectedCustomerIds.addAll(visibleIds)
                } else {
                    selectedCustomerIds.removeAll(visibleIds.toSet())
                }

                renderCustomerList()
            }
        }

        screen.findViewById<Button>(R.id.deleteSelectedCustomers).setOnClickListener { confirmSelectedDelete() }
        screen.findViewById<Button>(R.id.deleteAllCustomers).setOnClickListener { confirmDeleteAll() }

        val listContainer = screen.findViewById<LinearLayout>(R.id.customerRows)

        // 검색어가 달라질 때 현재 결과 행만 다시 만들고 선택 상태를 그대로 반영
        val drawRows = {
            listQuery = search.text.toString()

            updateSelectAllState()
            listContainer.removeAllViews()

            val customers = customerDb.search(listQuery)
            if (customers.isEmpty()) {
                val emptyText = if (customerDb.all().isEmpty()) {
                    getString(R.string.customer_list_empty)
                } else {
                    getString(R.string.customer_search_empty)
                }

                val emptyState = label(emptyText, 13f, muted).apply {
                    gravity = Gravity.CENTER
                }.withMargins(top = 30, bottom = 22)

                listContainer.addView(emptyState)
            } else {
                customers.forEach { customer ->
                    listContainer.addView(
                        customerRow(customer, selectedCustomerIds.contains(customer.id)) {
                            editingCustomerId = customer.id
                            renderCustomerDetail(customer)
                        }
                    )
                }
            }
        }

        // 검색창 입력 즉시 목록을 갱신
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                listQuery = s?.toString().orEmpty()
                drawRows()
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        drawRows()

        screen.findViewById<Button>(R.id.addCustomerButton).setOnClickListener {
            returnHomeAfterUnregisteredRegistration = false
            pendingUnregisteredPassengerAction = null
            editingCustomerId   = null
            capturedBitmap      = null

            renderCustomerForm(null)
        }
    }

    /** 고객 행 XML에 사진·연락처와 선택 상태를 넣고 상세 화면 및 선택 동작을 연결 */
    @SuppressLint("InflateParams")
    private fun customerRow(customer: Customer, selected: Boolean, onOpen: () -> Unit): View {
        val row = layoutInflater.inflate(R.layout.item_customer, null, false)

        val borderColor = if (selected) {
            teal
        } else {
            Color.rgb(230, 237, 243)
        }

        row.background = roundRect(Color.WHITE, 15, borderColor)

        row.findViewById<ImageView>(R.id.customerFace).apply {
            if (File(customer.facePath).exists()) {
                setImageURI(android.net.Uri.fromFile(File(customer.facePath)))
            }
        }

        row.findViewById<TextView>(R.id.customerStudentName).text = customer.studentName
        row.findViewById<TextView>(R.id.customerGuardianPhone).text = getString(
            R.string.customer_guardian_phone_format,
            customer.guardianName,
            formatPhone(customer.phone)
        )

        row.setOnClickListener { onOpen() }
        row.findViewById<CheckBox>(R.id.customerSelected).apply {
            isChecked = selected

            setOnClickListener {
                if (isChecked) {
                    selectedCustomerIds.add(customer.id)
                } else {
                    selectedCustomerIds.remove(customer.id)
                }
                renderCustomerList()
            }
        }
        return row
    }

    /** 전면 카메라 프리뷰와 고객 입력 필드를 준비하고 신규 등록 또는 수정 내용을 저장 */
    @SuppressLint("ThreadConstraint")
    private fun renderCustomerForm(customer: Customer?, initialPhoto: Bitmap? = null) {
        capturedBitmap = if (customer == null) initialPhoto else null

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        val pageTitleResource = if (customer == null) {
            R.string.customer_new_title
        } else {
            R.string.customer_edit_title
        }

        val pageTitle = getString(pageTitleResource)

        val content = setPage("customerForm", pageTitle) {
            if (customer == null) {
                if (returnHomeAfterUnregisteredRegistration) {
                    navigateBackFromCustomerList()
                } else {
                    renderCustomerList()
                }
            } else {
                renderCustomerDetail(customer)
            }
        }

        val screen      = inflatePageContent(R.layout.screen_customer_form_content, content)
        val photoLabel  = screen.findViewById<TextView>(R.id.customerPhotoLabel)
        val captured    = screen.findViewById<ImageView>(R.id.customerPhoto).apply {
            background  = roundRect(Color.rgb(24, 36, 48), 12)
        }

        val photoPlaceholder = screen.findViewById<TextView>(R.id.customerPhotoPlaceholder)

        customerPhotoImageView          = captured
        customerPhotoLabelView          = photoLabel
        customerPhotoPlaceholderView    = photoPlaceholder

        if (customer != null && File(customer.facePath).exists()) {
            captured.setImageURI(android.net.Uri.fromFile(File(customer.facePath)))

            photoLabel.setText(
                if (customer.kiiUserId.isNullOrBlank()) R.string.customer_photo_current
                else R.string.customer_photo_server_linked_description
            )

            photoLabel.visibility   = View.VISIBLE
            captured.visibility     = View.VISIBLE

            photoPlaceholder.visibility = View.GONE
        } else if (customer == null && initialPhoto != null) {
            captured.setImageBitmap(initialPhoto)

            photoLabel.setText(R.string.customer_photo_captured)

            photoLabel.visibility   = View.VISIBLE
            captured.visibility     = View.VISIBLE

            photoPlaceholder.visibility = View.GONE
        }

        screen.findViewById<Button>(R.id.captureCustomerPhoto).apply {
            val canReplaceFacePhoto = customer == null || customer.kiiUserId.isNullOrBlank()
            val captureButtonText = if (customer != null || initialPhoto != null) {
                R.string.customer_capture_new_button
            } else {
                R.string.customer_capture_button
            }

            text = getString(
                if (canReplaceFacePhoto) captureButtonText
                else R.string.customer_capture_server_linked_unavailable
            )
            isEnabled = canReplaceFacePhoto
            alpha = if (canReplaceFacePhoto) 1f else 0.55f

            setOnClickListener {
                if (!canReplaceFacePhoto) return@setOnClickListener

                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    return@setOnClickListener
                }

                customerPhotoCaptureLauncher.launch(
                    Intent(this@MainActivity, CustomerPhotoCaptureActivity::class.java)
                )
            }
        }

        val student = screen.findViewById<EditText>(R.id.studentNameInput).apply {
            if (customer != null) {
                setText(customer.studentName)
            }
        }

        val guardian = screen.findViewById<EditText>(R.id.guardianNameInput).apply {
            if (customer != null) {
                setText(customer.guardianName)
            }
        }

        val phone = screen.findViewById<EditText>(R.id.phoneInput).apply {
            filters = arrayOf(InputFilter.LengthFilter(11))

            hint = getString(
                if (customer == null) R.string.customer_phone_new_hint else R.string.customer_phone_hint
            )

            if (customer != null) {
                setText(customer.phone.filter(Char::isDigit))
            }
        }

        screen.findViewById<TextView>(R.id.customerPhoneHelp).setText(
            if (customer == null) R.string.customer_phone_new_help else R.string.customer_phone_help
        )

        // 붙여넣기나 키보드 입력으로 숫자 이외의 문자가 들어오면 즉시 제거
        phone.addTextChangedListener(object : TextWatcher {
            private var adjusting = false

            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (adjusting || s == null) {
                    return
                }

                val digits = s.toString().filter(Char::isDigit).take(11)
                if (digits != s.toString()) {
                    adjusting = true

                    phone.setText(digits)
                    phone.setSelection(digits.length)

                    adjusting = false
                }
            }
        })

        val saveButton = screen.findViewById<Button>(R.id.saveCustomerButton).apply {
            val saveButtonText = if (customer == null) {
                R.string.customer_save_button
            } else {
                R.string.customer_update_button
            }

            text = getString(saveButtonText)

            setOnClickListener {
                val studentName     = student.text.toString().trim()
                val guardianName    = guardian.text.toString().trim()

                val digits = phone.text.toString().filter(Char::isDigit)

                when {
                    studentName.isEmpty()   -> student.error    = getString(R.string.customer_error_student)
                    guardianName.isEmpty()  -> guardian.error   = getString(R.string.customer_error_guardian)

                    !isValidMobile(digits, require010 = customer == null) -> {
                        phone.error = getString(
                            if (customer == null) R.string.customer_error_phone_new
                            else R.string.customer_error_phone
                        )
                    }

                    customer == null && capturedBitmap == null ->
                        showCardNotification(R.string.customer_error_photo_required)

                    else -> {
                        val facePath = capturedBitmap?.let(::saveFacePhoto)
                            ?: customer?.facePath.orEmpty()

                        if (facePath.isEmpty()) {
                            showCardNotification(R.string.customer_error_photo_save)
                            return@setOnClickListener
                        }

                        if (customer == null) {
                            isEnabled = false

                            val progressMessage = TextView(this@MainActivity).apply {
                                text = getString(R.string.customer_register_server_progress)

                                textSize = 15f
                                setTextColor(navy)
                            }

                            val progressContent = LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity     = Gravity.CENTER_VERTICAL

                                setPadding(dp(24), dp(22), dp(24), dp(22))

                                addView(
                                    ProgressBar(this@MainActivity).apply {
                                        isIndeterminate = true
                                    },
                                    LinearLayout.LayoutParams(dp(32), dp(32))
                                )

                                addView(
                                    progressMessage,
                                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                        .apply { marginStart = dp(18) }
                                )
                            }

                            val progressDialog = AlertDialog.Builder(this@MainActivity)
                                .setView(progressContent)
                                .setCancelable(false)
                                .create()
                                .apply {
                                    setCanceledOnTouchOutside(false)
                                    show()
                                }

                            lifecycleScope.launch {
                                var remoteUser: RegisteredKiiUser? = null
                                var localCustomerId: Long? = null

                                try {
                                    val photoBytes = File(facePath).readBytes()

                                    progressMessage.setText(R.string.customer_register_checking_account_id)
                                    var registered: RegisteredKiiUser? = null

                                    // 보호자 전화번호는 가족 간 공유될 수 있으므로, Kii 계정 ID는 탑승자별로 생성한다.
                                    for (attempt in 1..3) {
                                        val accountId = UUID.randomUUID().toString().replace("-", "")

                                        if (kiiAuth.checkAccountIdDuplicate(accountId)) {
                                            SafeVehicleLog.warn(
                                                "[CUSTOMER][REGISTER][ACCOUNT_ID_COLLISION] " +
                                                    "attempt=$attempt source=generated_id"
                                            )
                                            continue
                                        }

                                        progressMessage.setText(R.string.customer_register_server_progress)
                                        try {
                                            registered = kiiAuth.registerCustomer(
                                                name = studentName,
                                                accountId = accountId,
                                                department = guardianName,
                                                imageBytes = photoBytes
                                            )
                                            break
                                        } catch (error: KiiDuplicateAccountIdException) {
                                            if (attempt == 3) throw error
                                            SafeVehicleLog.warn(
                                                "[CUSTOMER][REGISTER][ACCOUNT_ID_COLLISION] " +
                                                    "attempt=$attempt source=registration_response"
                                            )
                                        }
                                    }

                                    val registeredUser = registered
                                        ?: throw KiiDuplicateAccountIdException(
                                            getString(R.string.customer_error_account_id_duplicate)
                                        )
                                    remoteUser = registeredUser

                                    progressMessage.setText(R.string.customer_register_local_progress)

                                    localCustomerId = customerDb.insert(
                                        studentName,
                                        guardianName,
                                        digits,
                                        facePath,
                                        registeredUser.user.id,
                                        registeredUser.user.accountId
                                    )

                                    SafeVehicleLog.info(
                                        "[CUSTOMER][REGISTER][LOCAL_SAVE_SUCCESS] " +
                                            "kiiUserIdPresent=${registeredUser.user.id.isNotBlank()} " +
                                            "kiiAccountIdPresent=${registeredUser.user.accountId.isNotBlank()}"
                                    )

                                    capturedBitmap = null

                                    val successToast = getString(R.string.customer_toast_saved)

                                    SafeVehicleLog.info("[CUSTOMER][REGISTER][RESULT][SUCCESS]")
                                    showToast(successToast, Toast.LENGTH_SHORT, "CUSTOMER_REGISTER_SUCCESS")

                                    renderCustomerList()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    SafeVehicleLog.error(
                                        "[CUSTOMER][REGISTER][FAILURE] remoteRegistered=${remoteUser != null} " +
                                            "cause=${SafeVehicleLog.summarize(error, digits, studentName, guardianName)}"
                                    )

                                    remoteUser?.let { registered ->
                                        runCatching { kiiAuth.deleteUser(registered.user.id) }
                                            .onFailure {
                                                SafeVehicleLog.error(
                                                    "[CUSTOMER][REGISTER][ROLLBACK_FAILURE] type=${it.javaClass.simpleName}"
                                                )
                                            }
                                    }

                                    localCustomerId?.let { customerId ->
                                        runCatching { customerDb.delete(listOf(customerId)) }
                                            .onSuccess { paths -> paths.forEach { File(it).delete() } }
                                            .onFailure {
                                                SafeVehicleLog.error(
                                                    "[CUSTOMER][REGISTER][LOCAL_ROLLBACK_FAILURE] " +
                                                        "type=${it.javaClass.simpleName}"
                                                )
                                            }
                                    }

                                    runCatching { File(facePath).delete() }

                                    val duplicateAccountId = error is KiiDuplicateAccountIdException
                                    val failureToast = getString(
                                        if (duplicateAccountId) R.string.customer_error_account_id_duplicate
                                        else R.string.customer_register_failure_toast
                                    )

                                    SafeVehicleLog.error(
                                        "[CUSTOMER][REGISTER][RESULT][FAILURE] displayedToast=$failureToast " +
                                            "cause=${SafeVehicleLog.summarize(error, digits, studentName, guardianName)}"
                                    )

                                    showToast(failureToast, Toast.LENGTH_LONG, "CUSTOMER_REGISTER_FAILURE")
                                } finally {
                                    progressDialog.dismiss()
                                    isEnabled = true
                                }
                            }
                        } else {
                            val updatedRows = try {
                                customerDb.update(
                                    customer.copy(
                                        studentName = studentName,
                                        guardianName = guardianName,
                                        phone = digits,
                                        facePath = facePath
                                    )
                                )
                            } catch (error: Exception) {
                                SafeVehicleLog.error(
                                    "[CUSTOMER][UPDATE][LOCAL_FAILURE] customerId=${customer.id} " +
                                        "type=${error.javaClass.simpleName}"
                                )
                                0
                            }

                            if (updatedRows != 1) {
                                if (facePath != customer.facePath) {
                                    runCatching { File(facePath).delete() }
                                }
                                showCardNotification(R.string.customer_update_failure)
                                return@setOnClickListener
                            }

                            if (customer.facePath != facePath) {
                                runCatching { File(customer.facePath).delete() }
                            }
                            showCardNotification(R.string.customer_toast_updated)
                        }

                        capturedBitmap = null

                        renderCustomerList()
                    }
                }
            }
        }

        if (customer == null) {
            saveButton.isEnabled = false

            saveButton.text = getString(R.string.customer_auth_preparing)

            SafeVehicleLog.info("[KII][PREPARE][CUSTOMER_FORM][START]")

            lifecycleScope.launch {
                try {
                    kiiAuth.initialize()
                    SafeVehicleLog.info("[KII][PREPARE][CUSTOMER_FORM][SUCCESS]")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = getString(R.string.customer_auth_prepare_failure_toast)
                    SafeVehicleLog.error(
                        "[KII][PREPARE][CUSTOMER_FORM][FAILURE] " +
                            "cause=${SafeVehicleLog.summarize(error)} displayedToast=$message"
                    )
                    showToast(message, Toast.LENGTH_LONG, "CUSTOMER_AUTH_PREPARE_FAILURE")
                } finally {
                    if (!isFinishing && !isDestroyed && currentScreen == "customerForm") {
                        saveButton.isEnabled = true
                        saveButton.text = getString(R.string.customer_save_button)
                    }
                }
            }
        }
    }

    /** 저장된 사진과 고객 필드를 상세 XML에 채우고 수정 화면 이동을 제공 */
    private fun renderCustomerDetail(customer: Customer?) {
        if (customer == null) {
            renderCustomerList()
            return
        }

        editingCustomerId = customer.id

        val content = setPage(
            "customerDetail", getString(R.string.customer_detail_title)) { renderCustomerList() }

        val screen  = inflatePageContent(R.layout.screen_customer_detail_content, content)

        screen.findViewById<ImageView>(R.id.detailCustomerPhoto).apply {
            if (File(customer.facePath).exists()) {
                setImageURI(android.net.Uri.fromFile(File(customer.facePath)))
            }
        }

        screen.findViewById<TextView>(R.id.detailStudentName).text  = customer.studentName
        screen.findViewById<TextView>(R.id.detailGuardianName).text = customer.guardianName
        screen.findViewById<TextView>(R.id.detailPhone).text        = formatPhone(customer.phone)
        screen.findViewById<Button>(R.id.editCustomerButton).setOnClickListener {
            capturedBitmap = null
            renderCustomerForm(customer)
        }
    }

    /** 선택된 고객과 사진을 삭제하기 전에 수량을 알리고 사용자 확인 */
    private fun confirmSelectedDelete() {
        val ids = selectedCustomerIds.toList()

        if (ids.isEmpty()) {
            showCardNotification(R.string.customer_delete_none_selected)
            return
        }

        showCardAlertDialog(
            title           = getString(R.string.customer_delete_selected_title),
            message         = getString(R.string.customer_delete_selected_message, ids.size),
            positiveText    = getString(R.string.delete),
            negativeText    = getString(R.string.cancel),
            onPositive      = {
                deleteCustomersFromServerThenLocal(ids)
            }
        )
    }

    /** 고객 DB 전체 삭제 전 복구 불가 안내와 확인 절차를 표시 */
    private fun confirmDeleteAll() {
        val count = customerDb.all().size

        if (count == 0) {
            showCardNotification(R.string.customer_delete_none)
            return
        }

        showCardAlertDialog(
            title           = getString(R.string.customer_delete_all_title),
            message         = getString(R.string.customer_delete_all_message, count),
            positiveText    = getString(R.string.customer_delete_all),
            negativeText    = getString(R.string.cancel),
            onPositive      = {
                deleteCustomersFromServerThenLocal(customerDb.all().map(Customer::id))
            }
        )
    }

    /** 서버 삭제가 성공한 고객만 로컬 행과 사진을 제거하고 실패 항목은 보존. */
    private fun deleteCustomersFromServerThenLocal(customerIds: Collection<Long>) {
        val customers = customerIds.distinct().mapNotNull(customerDb::getById)
        if (customers.isEmpty()) {
            renderCustomerList()
            return
        }

        val progressMessage = TextView(this).apply {
            text = getString(R.string.customer_delete_progress_format, 0, customers.size)

            textSize = 15f
            setTextColor(navy)
        }
        val progressContent = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity     = Gravity.CENTER_VERTICAL

            setPadding(dp(24), dp(22), dp(24), dp(22))

            addView(
                ProgressBar(this@MainActivity).apply { isIndeterminate = true },
                LinearLayout.LayoutParams(dp(32), dp(32))
            )

            addView(
                progressMessage,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(18) }
            )
        }

        val progressDialog = AlertDialog.Builder(this)
            .setView(progressContent)
            .setCancelable(false)
            .create()
            .apply {
                setCanceledOnTouchOutside(false)
                show()
            }

        lifecycleScope.launch {
            val locallyDeletableIds = mutableListOf<Long>()

            var remoteFailureCount = 0

            try {
                customers.forEachIndexed { index, customer ->
                    val remoteUserId = customer.kiiUserId
                    if (remoteUserId.isNullOrBlank()) {
                        SafeVehicleLog.warn(
                            "[CUSTOMER][DELETE][REMOTE_ID_MISSING] customerId=${customer.id} localOnly=true"
                        )

                        locallyDeletableIds += customer.id
                    } else {
                        try {
                            kiiAuth.deleteUser(remoteUserId)

                            locallyDeletableIds += customer.id

                            SafeVehicleLog.info(
                                "[CUSTOMER][DELETE][REMOTE_SUCCESS] customerId=${customer.id}"
                            )
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            remoteFailureCount++

                            SafeVehicleLog.error(
                                "[CUSTOMER][DELETE][REMOTE_FAILURE] customerId=${customer.id} " +
                                    "cause=${SafeVehicleLog.summarize(error, remoteUserId, customer.phone, customer.studentName)}"
                            )
                        }
                    }

                    progressMessage.text = getString(
                        R.string.customer_delete_progress_format,
                        index + 1,
                        customers.size
                    )
                }

                val deletedPhotoPaths = customerDb.delete(locallyDeletableIds)
                deletedPhotoPaths.forEach { path ->
                    runCatching { File(path).delete() }
                        .onFailure { error ->
                            SafeVehicleLog.warn(
                                "[CUSTOMER][DELETE][PHOTO_CLEANUP_FAILURE] cause=${error.javaClass.simpleName}"
                            )
                        }
                }
                selectedCustomerIds.removeAll(locallyDeletableIds.toSet())

                if (remoteFailureCount == 0) {
                    SafeVehicleLog.info(
                        "[CUSTOMER][DELETE][COMPLETE] deletedCount=${locallyDeletableIds.size}"
                    )

                    showCardNotification(
                        R.string.customer_delete_success_format,
                        locallyDeletableIds.size
                    )
                } else {
                    SafeVehicleLog.error(
                        "[CUSTOMER][DELETE][PARTIAL] localDeleted=${locallyDeletableIds.size} remoteFailed=$remoteFailureCount"
                    )

                    val message = getString(R.string.customer_delete_partial_failure_format, remoteFailureCount)
                    showToast(message, Toast.LENGTH_LONG, "CUSTOMER_DELETE_PARTIAL")
                }

                renderCustomerList()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                SafeVehicleLog.error(
                    "[CUSTOMER][DELETE][LOCAL_FAILURE] remoteDeleted=${locallyDeletableIds.size} " +
                        "cause=${SafeVehicleLog.summarize(error)}"
                )

                val message = getString(R.string.customer_delete_local_failure)
                showToast(message, Toast.LENGTH_LONG, "CUSTOMER_DELETE_FAILURE")
                renderCustomerList()
            } finally {
                progressDialog.dismiss()
            }
        }
    }

    /** 눈 아이콘으로 비밀번호 입력의 마스킹을 전환하고 커서 위치를 유지 */
    private fun bindPasswordEye(input: EditText, eye: ImageButton) {
        var visible = false

        eye.setOnClickListener {
            visible = !visible

            input.transformationMethod = if (visible) {
                android.text.method.HideReturnsTransformationMethod.getInstance()
            } else {
                android.text.method.PasswordTransformationMethod.getInstance()
            }

            input.setSelection(input.text.length)

            eye.setImageResource(if (visible) {
                R.drawable.ic_visibility
            } else {
                R.drawable.ic_visibility_off
            })

            eye.contentDescription = getString(
                if (visible) {
                    R.string.password_hide
                } else {
                    R.string.password_show
                }
            )
        }
    }

    /** 카메라 권한 안내 등 코드에서 추가하는 텍스트 뷰의 공통 스타일을 만듬 */
    private fun label(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text        = value
        textSize    = size

        setTextColor(color)

        if (bold) {
            setTypeface(typeface, Typeface.BOLD)
        }
    }

    /** 카메라 권한 안내 패널에서 사용할 밝은 배경 버튼을 만듬 */
    private fun whiteButton(value: String, action: () -> Unit): Button = Button(this).apply {
        text        = value
        textSize    = 14f

        setTextColor(navy)

        isAllCaps   = false
        background  = roundRect(Color.WHITE, 12)

        setOnClickListener { action() }
    }

    /** 배경색, 모서리 반경, 선택 테두리를 지정한 둥근 사각형 배경을 생성 */
    private fun roundRect(color: Int, radius: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()

        if (stroke != null) {
            setStroke(dp(1), stroke)
        }
    }

    /** 수동 조정 버튼에 시스템 elevation 그림자가 겹쳐 모서리를 잘라 보이게 하는 현상을 방지 */
    private fun Button.disableSystemButtonShadow() {
        stateListAnimator   = null
        elevation           = 0f
        translationZ        = 0f
    }

    /** 동적으로 삽입한 뷰에 dp 단위 여백을 적용해 반환 */
    private fun View.withMargins(start: Int = 0, top: Int = 0, end: Int = 0, bottom: Int = 0): View {
        val width = layoutParams?.width?.takeIf { it > 0 }
            ?: ViewGroup.LayoutParams.MATCH_PARENT

        val height = layoutParams?.height?.takeIf { it > 0 }
            ?: ViewGroup.LayoutParams.WRAP_CONTENT

        val lp = LinearLayout.LayoutParams(width, height)

        lp.setMargins(dp(start), dp(top), dp(end), dp(bottom))

        layoutParams = lp
        return this
    }

    /** 승하차 동작을 선택하고 이미 감지된 얼굴이 있으면 해당 얼굴을 바로 기록 */
    private fun selectPassengerAction(action: PassengerAction, resetPreview: Boolean = false) {
        if (action == PassengerAction.ALIGHTING && !hasPassengersToAlight()) {
            return
        }

        activePassengerAction = action

        if (resetPreview) {
            detectedFaceBitmap = null
            cameraPreview?.resetPreviewForActionSelection()
        }

        val boarding    = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        val alighting   = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceAtLeast(0)

        updateCounterViews(boarding, alighting)

        if (!resetPreview && detectedFaceBitmap != null) {
            val detectedBitmap = detectedFaceBitmap
            if (detectedBitmap != null && !isAuthenticatingPassenger) {
                authenticateDetectedPassenger(action, detectedBitmap)
            }
        } else {
            cameraPreview?.resumeFaceDetection()

            val waitingMessage = if (action == PassengerAction.BOARDING) {
                R.string.camera_status_waiting_boarding
            } else {
                R.string.camera_status_waiting_alighting
            }
            cameraPreview?.showStatus(waitingMessage)
        }
    }

    /** 감지 프레임을 JPEG로 인코딩해 Kii의 현재 사용자 우선 얼굴 인증 후 탑승자를 기록. */
    @SuppressLint("ThreadConstraint")
    private fun authenticateDetectedPassenger(action: PassengerAction, bitmap: Bitmap) {
        if (isExitingApp) {
            bitmap.recycle()
            return
        }

        isAuthenticatingPassenger = true
        cameraPreview?.pauseFaceDetection()

        val imageBytes = ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
            output.toByteArray()
        }

        bitmap.recycle()

        val requestId = UUID.randomUUID().toString()
        lifecycleScope.launch {
            try {
                kiiAuth.initialize()

                val login = kiiAuth.loginWithFallback(
                    imageBytes,
                    if (action == PassengerAction.BOARDING) "BOARDING" else "ALIGHTING",
                    requestId
                )

                if (isExitingApp) {
                    return@launch
                }

                val user            = checkNotNull(login.user)
                val localCustomer   = customerDb.getByKiiUserId(user.id)

                if (localCustomer == null) {
                    SafeVehicleLog.passengerAuthTrace(
                        requestId,
                        "LOCAL_MATCH",
                        "action=$action responseKiiUserId=${user.id} localCustomerId=none"
                    )
                    SafeVehicleLog.warn(
                        "[PASSENGER][LOCAL_MATCH][SERVER_USER_UNLINKED] requestId=$requestId " +
                            "action=$action responseKiiUserId=${user.id} localCustomerId=none " +
                            "countUpdated=false registrationPrompt=false"
                    )

                    detectedFaceBitmap = null
                    showToast(
                        getString(R.string.passenger_local_mapping_missing_toast),
                        Toast.LENGTH_LONG,
                        "PASSENGER_LOCAL_MAPPING_MISSING",
                        passengerEvent = "[LOCAL_MAPPING_MISSING] action=$action"
                    )
                    cameraPreview?.resumeFaceDetection(
                        cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
                    )
                    cameraPreview?.showStatus(activePassengerStatus())
                    return@launch
                }

                SafeVehicleLog.passengerAuthTrace(
                    requestId,
                    "LOCAL_MATCH",
                    "action=$action responseKiiUserId=${user.id} localCustomerId=${localCustomer.id}"
                )
                SafeVehicleLog.info(
                    "[PASSENGER][LOCAL_MATCH][FOUND] requestId=$requestId action=$action " +
                        "responseKiiUserId=${user.id} localCustomerId=${localCustomer.id}"
                )

                detectedFaceBitmap = null

                recordDetectedPassenger(
                    action,
                    localCustomer.id,
                    localCustomer.studentName,
                    requestId
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isExitingApp) {
                    SafeVehicleLog.kiiInfo("[PASSENGER][FACE_AUTH][EXITING] resultIgnored=true")
                    return@launch
                }

                val userNotFound = error is KiiUserNotFoundException ||
                    error.message.orEmpty().contains("USER_NOT_FOUND", ignoreCase = true)

                if (action == PassengerAction.BOARDING && userNotFound) {
                    SafeVehicleLog.warn(
                        "[PASSENGER][LOCAL_MATCH][SERVER_USER_NOT_FOUND] requestId=$requestId " +
                            "countUpdated=false " +
                            "cause=${SafeVehicleLog.sanitize(error.message.orEmpty())}"
                    )

                    detectedFaceBitmap = null

                    showUnregisteredPassengerResult(action, imageBytes)
                    return@launch
                }

                SafeVehicleLog.warn(
                    "[PASSENGER][FACE_AUTH][FAILURE] requestId=$requestId action=$action " +
                        "type=${error.javaClass.simpleName} " +
                        "detail=${SafeVehicleLog.sanitize(error.message.orEmpty())}"
                )

                detectedFaceBitmap = null

                val failureToast = getString(R.string.passenger_auth_failure_toast)

                showToast(
                    failureToast,
                    Toast.LENGTH_LONG,
                    "PASSENGER_AUTH_FAILURE",
                    passengerEvent = "[AUTH_FAILURE] action=$action"
                )

                cameraPreview?.resumeFaceDetection(
                    cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
                )

                cameraPreview?.showStatus(activePassengerStatus())
            } finally {
                isAuthenticatingPassenger = false
            }
        }
    }

    /** 서버 미등록 결과를 등록 팝업으로 안내하거나 하차에서는 짧은 토스트로 안내. */
    private fun showUnregisteredPassengerResult(action: PassengerAction, imageBytes: ByteArray) {
        if (action == PassengerAction.BOARDING) {
            // 등록 화면으로 이동해도 탑승 모드를 보존해 등록 후 즉시 다시 인식할 수 있게 한다.
            pendingUnregisteredPassengerAction = action
            pendingUnregisteredRegistrationPhoto?.recycle()

            pendingUnregisteredRegistrationPhoto =
                BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)

            SafeVehicleLog.info(
                "[PASSENGER][UNREGISTERED_PHOTO] decoded=${pendingUnregisteredRegistrationPhoto != null} " +
                    "bytes=${imageBytes.size}"
            )

            SafeVehicleLog.info("[PASSENGER][UNREGISTERED_PROMPT] action=$action")

            showCardAlertDialog(
                title           = getString(R.string.passenger_unregistered_title),
                message         = getString(R.string.passenger_unregistered_register_prompt),
                positiveText    = getString(R.string.passenger_register_button),
                negativeText    = getString(R.string.cancel),
                onPositive = {
                    editingCustomerId = null
                    returnHomeAfterUnregisteredRegistration = true

                    val registrationPhoto = pendingUnregisteredRegistrationPhoto

                    pendingUnregisteredRegistrationPhoto = null
                    renderCustomerForm(null, registrationPhoto)
                },
                onNegative = {
                    pendingUnregisteredPassengerAction = null
                    pendingUnregisteredRegistrationPhoto?.recycle()
                    pendingUnregisteredRegistrationPhoto = null
                    cameraPreview?.resumeFaceDetection(
                        cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
                    )
                    cameraPreview?.showStatus(activePassengerStatus())
                }
            )
        } else {
            val unregisteredToast = getString(R.string.passenger_unregistered_toast)

            showToast(
                unregisteredToast,
                Toast.LENGTH_SHORT,
                "PASSENGER_UNREGISTERED",
                passengerEvent = "[UNREGISTERED] action=$action"
            )

            cameraPreview?.resumeFaceDetection(
                cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
            )

            cameraPreview?.showStatus(activePassengerStatus())
        }
    }

    /** 얼굴 감지 시 선택된 동작에 맞춰 탑승 또는 하차 수를 한 명 반영 */
    private fun recordDetectedPassenger(
        action: PassengerAction,
        customerId: Long,
        identifiedName: String,
        requestId: String
    ) {
        val boardedIds = prefs.getStringSet(KEY_AUTO_BOARDED_CUSTOMERS, emptySet())
            ?.toMutableSet()
            ?: mutableSetOf()
        val alightedIds = prefs.getStringSet(KEY_AUTO_ALIGHTED_CUSTOMERS, emptySet())
            ?.toMutableSet()
            ?: mutableSetOf()

        val customerKey = customerId.toString()
        val isDuplicate = when (action) {
            PassengerAction.BOARDING -> customerKey in boardedIds
            PassengerAction.ALIGHTING -> customerKey in alightedIds
        }

        if (isDuplicate) {
            SafeVehicleLog.passengerAuthTrace(
                requestId,
                "DUPLICATE_IGNORED",
                "action=$action localCustomerId=$customerId countUpdated=false"
            )
            val duplicateToast = if (action == PassengerAction.BOARDING) {
                getString(R.string.passenger_already_boarded_toast, identifiedName)
            } else {
                getString(R.string.passenger_already_alighted_toast, identifiedName)
            }

            SafeVehicleLog.warn(
                "[PASSENGER][DUPLICATE_IGNORED] requestId=$requestId action=$action " +
                    "localCustomerId=$customerId countUpdated=false"
            )

            showToast(
                duplicateToast,
                Toast.LENGTH_SHORT,
                "PASSENGER_DUPLICATE",
                passengerEvent = "[DUPLICATE] action=$action"
            )

            detectedFaceBitmap = null
            cameraPreview?.resumeFaceDetection(
                cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
            )

            cameraPreview?.showStatus(activePassengerStatus())
            return
        }

        val boarding        = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        val totalBoarding   = prefs.getInt(KEY_TOTAL_BOARDING_COUNT, boarding).coerceAtLeast(boarding)
        val alighting       = prefs.getInt(KEY_ALIGHTING_COUNT, 0).coerceIn(0, totalBoarding)

        val nextBoarding: Int
        val nextTotalBoarding: Int
        val nextAlighting: Int

        when (action) {
            PassengerAction.BOARDING -> {
                if (boarding == 0) {
                    nextBoarding        = 1
                    nextTotalBoarding   = 1
                    nextAlighting       = 0
                } else {
                    nextBoarding        = boarding + 1
                    nextTotalBoarding   = totalBoarding + 1
                    nextAlighting       = alighting
                }
            }

            PassengerAction.ALIGHTING -> {
                if (boarding <= 0 || alighting >= totalBoarding) {
                    SafeVehicleLog.passengerAuthTrace(
                        requestId,
                        "ALIGHTING_REJECTED",
                        "localCustomerId=$customerId onboard=$boarding totalBoarded=$totalBoarding " +
                            "totalAlighted=$alighting reason=no_onboard_count"
                    )
                    activePassengerAction = null

                    updateCounterViews(boarding, alighting)
                    showFaceActionPrompt()
                    return
                }

                nextBoarding        = boarding - 1
                nextTotalBoarding   = totalBoarding
                nextAlighting       = alighting + 1
            }
        }

        prefs.edit {
            putInt(KEY_BOARDING_COUNT, nextBoarding)
                .putInt(KEY_TOTAL_BOARDING_COUNT, nextTotalBoarding)
                .putInt(KEY_ALIGHTING_COUNT, nextAlighting)
            if (action == PassengerAction.BOARDING) {
                boardedIds.add(customerKey)
                alightedIds.remove(customerKey)
            } else {
                boardedIds.remove(customerKey)
                alightedIds.add(customerKey)
            }
            putStringSet(KEY_AUTO_BOARDED_CUSTOMERS, HashSet(boardedIds))
                .putStringSet(KEY_AUTO_ALIGHTED_CUSTOMERS, HashSet(alightedIds))
        }

        SafeVehicleLog.info(
            "[PASSENGER][COUNT_UPDATED] requestId=$requestId action=$action " +
                "localCustomerId=$customerId onboard=$nextBoarding totalBoarded=$nextTotalBoarding " +
                "totalAlighted=$nextAlighting"
        )
        SafeVehicleLog.passengerAuthTrace(
            requestId,
            "COUNT_UPDATED",
            "action=$action localCustomerId=$customerId onboard=$nextBoarding " +
                "totalBoarded=$nextTotalBoarding totalAlighted=$nextAlighting " +
                "onboardIds=${boardedIds.size} alightedIds=${alightedIds.size}"
        )

        detectedFaceBitmap = null

        if (action == PassengerAction.ALIGHTING && nextBoarding == 0) {
            activePassengerAction = null
        }

        updateCounterViews(nextBoarding, nextAlighting)

        val alightingCompleted = action == PassengerAction.ALIGHTING && nextBoarding == 0
        if (action == PassengerAction.ALIGHTING) {
            SafeVehicleLog.passengerAuthTrace(
                requestId,
                "ALIGHTING_COMPLETION_CHECK",
                "previousOnboard=$boarding currentOnboard=$nextBoarding " +
                    "totalBoarded=$nextTotalBoarding totalAlighted=$nextAlighting " +
                    "completed=$alightingCompleted"
            )
        }

        val recordedToast = getString(
            if (action == PassengerAction.BOARDING) {
                R.string.passenger_recorded_boarding_toast
            } else {
                R.string.passenger_recorded_alighting_toast
            },
            identifiedName
        )

        showToast(
            recordedToast,
            Toast.LENGTH_SHORT,
            "PASSENGER_RECORDED",
            passengerEvent = "[RECORDED] action=$action"
        )
        if (alightingCompleted) {
            // 마지막 하차는 완료 안내를 먼저 고정해 팝업이 뒤따르는 효과음이나 프리뷰 갱신에 밀리지 않게 한다.
            showAlightingCompletedDialog()

            // 마지막 하차 기록음 다음에 완료음을 재생한다.
            playPassengerRecordedChime(action)
            playAlertChime(AlertChime.ALIGHTING_COMPLETED)

            cameraPreview?.pauseFaceDetection()
            cameraPreview?.showStatus(R.string.camera_status_alighting_completed)
        } else {
            playPassengerRecordedChime(action)
            cameraPreview?.resumeFaceDetection(
                cooldownAfterResumeMs = POST_RECORD_FACE_COOLDOWN_MS
            )

            cameraPreview?.showStatus(activePassengerStatus())
        }
    }

    /** 마지막 탑승 인원이 하차하면 완료 안내와 확인 버튼을 표시 */
    private fun showAlightingCompletedDialog() {
        if (isFinishing || isDestroyed) {
            SafeVehicleLog.warn(
                "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][SKIPPED] " +
                    "isFinishing=$isFinishing isDestroyed=$isDestroyed"
            )
            cameraPreview?.resumeFaceDetection()
            return
        }

        if (!isActivityResumed || !window.decorView.isAttachedToWindow) {
            pendingAlightingCompletedDialog = true
            SafeVehicleLog.info(
                "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][DEFERRED] " +
                    "isActivityResumed=$isActivityResumed " +
                    "decorAttached=${window.decorView.isAttachedToWindow}"
            )
            return
        }

        if (alightingCompletedDialog?.isShowing == true) {
            SafeVehicleLog.info(
                "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][ALREADY_SHOWING]"
            )
            return
        }

        val dialogView = layoutInflater.inflate(
            R.layout.dialog_alighting_completed, null, false)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(false)
            .create()
        alightingCompletedDialog = dialog

        dialog.setOnDismissListener {
            if (alightingCompletedDialog === dialog) {
                alightingCompletedDialog = null
            }
            SafeVehicleLog.info("[PASSENGER][ALIGHTING_COMPLETED_DIALOG][DISMISSED]")
            cameraPreview?.resumeFaceDetection()
            cameraPreview?.showStatus(activePassengerStatus())
        }
        try {
            dialog.show()
        } catch (error: RuntimeException) {
            alightingCompletedDialog = null
            SafeVehicleLog.error(
                "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][SHOW_FAILURE] " +
                    "type=${error.javaClass.simpleName} " +
                    "detail=${SafeVehicleLog.sanitize(error.message.orEmpty())}"
            )
            showCardNotification(R.string.alighting_completed_title)
            cameraPreview?.resumeFaceDetection()
            return
        }
        SafeVehicleLog.info(
            "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][SHOWN] " +
                "isShowing=${dialog.isShowing} onboard=" +
                "${prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)}"
        )

        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val horizontalMargin = (32 * resources.displayMetrics.density).toInt()

            setLayout(
                (resources.displayMetrics.widthPixels - horizontalMargin).coerceAtLeast(0),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        dialogView.findViewById<Button>(R.id.alightingCompletedConfirm).setOnClickListener {
            val currentBoarding = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)

            prefs.edit {
                putInt(KEY_ALIGHTING_COUNT, 0)
                    .putStringSet(KEY_AUTO_BOARDED_CUSTOMERS, emptySet())
                    .putStringSet(KEY_AUTO_ALIGHTED_CUSTOMERS, emptySet())
            }

            updateCounterViews(currentBoarding, 0)
            SafeVehicleLog.info(
                "[PASSENGER][ALIGHTING_COMPLETED_DIALOG][CONFIRMED] onboard=$currentBoarding"
            )
            dialog.dismiss()
        }
    }

    /** 제목, 설명, 확인·취소 동작을 공통 카드형 알림으로 표시 */
    private fun showCardAlertDialog(
        title: CharSequence,
        message: CharSequence,
        positiveText: CharSequence,
        negativeText: CharSequence? = null,
        compact: Boolean = false,
        cancelable: Boolean = true,
        onPositive: () -> Unit,
        onNegative: () -> Unit = {}
    ) {
        if (isFinishing || isDestroyed) {
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_card_alert, null, false)
        dialogView.findViewById<TextView>(R.id.cardAlertTitle).text = title
        dialogView.findViewById<TextView>(R.id.cardAlertMessage).apply {
            text = message
            visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        }

        if (compact) {
            dialogView.setPadding(dp(22), dp(22), dp(22), dp(20))
            dialogView.findViewById<View>(R.id.cardAlertIcon).apply {
                layoutParams = layoutParams.apply {
                    width = dp(56)
                    height = dp(56)
                }
            }

            dialogView.findViewById<TextView>(R.id.cardAlertTitle).apply {
                textSize = 20f

                (layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                    params.topMargin = dp(14)
                    layoutParams = params
                }
            }

            dialogView.findViewById<View>(R.id.cardAlertButtons).apply {
                (layoutParams as? LinearLayout.LayoutParams)?.let { params ->
                    params.height       = dp(50)
                    params.topMargin    = dp(20)
                    layoutParams        = params
                }
            }
        }

        val positiveButton = dialogView.findViewById<Button>(R.id.cardAlertPositive)
        val negativeButton = dialogView.findViewById<Button>(R.id.cardAlertNegative)

        positiveButton.text = positiveText

        if (negativeText == null) {
            negativeButton.visibility = View.GONE
            positiveButton.layoutParams = positiveButton.layoutParams.apply {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                (this as? LinearLayout.LayoutParams)?.apply {
                    weight      = 0f
                    marginStart = 0
                    marginEnd   = 0
                }
            }
            positiveButton.setBackgroundResource(R.drawable.bg_face_action_confirm)
        } else {
            negativeButton.visibility = View.VISIBLE
            negativeButton.text = negativeText
        }

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()

        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)

        dialog.setOnCancelListener { onNegative() }

        positiveButton.setOnClickListener {
            dialog.dismiss()
            onPositive()
        }

        negativeButton.setOnClickListener {
            dialog.dismiss()
            onNegative()
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)

            val screenWidth = resources.displayMetrics.widthPixels
            val horizontalMargin = dp(32)
            val maxWidth = if (compact) dp(340) else screenWidth

            setLayout(
                (screenWidth - horizontalMargin).coerceAtLeast(0).coerceAtMost(maxWidth),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /** 토스트 문구를 36자 이내로 정리해 기기별 두 줄 제한에 잘리지 않게 표시. */
    private fun showToast(
        message: CharSequence,
        duration: Int,
        event: String,
        passengerEvent: String? = null
    ) {
        val fullMessage     = message.toString().replace(Regex("[\\r\\n\\t]+"), " ").trim()
        val codePointCount  = fullMessage.codePointCount(0, fullMessage.length)
        val displayMessage  = if (codePointCount <= 36) {
            fullMessage
        } else {
            val end = fullMessage.offsetByCodePoints(0, 35)
            "${fullMessage.substring(0, end).trimEnd()}…"
        }

        if (passengerEvent != null) {
            SafeVehicleLog.passengerToast(
                passengerEvent,
                "full=$fullMessage displayed=$displayMessage"
            )
        } else {
            SafeVehicleLog.info(
                "[UI][TOAST][$event] full=$fullMessage displayed=$displayMessage"
            )
        }
        Toast.makeText(this, displayMessage, duration).show()
    }

    /** 화면 하단에 잠시 표시되는 안내를 공통 카드형 알림으로 띄움 */
    private fun showCardNotification(messageResId: Int, vararg formatArgs: Any) {
        val decorView   = window.decorView as? ViewGroup ?: return
        val message     = getString(messageResId, *formatArgs)

        SafeVehicleLog.info("[UI][CARD_NOTIFICATION] message=$message")

        notificationRemoval?.let(notificationHandler::removeCallbacks)
        activeNotificationView?.let { previousView ->
            (previousView.parent as? ViewGroup)?.removeView(previousView)
        }

        val notificationView = layoutInflater.inflate(
            R.layout.view_card_notification, decorView, false)

        notificationView.findViewById<TextView>(R.id.cardNotificationMessage).text = message
        notificationView.announceForAccessibility(message)

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            leftMargin   = dp(16)
            rightMargin  = dp(16)
            bottomMargin = dp(78)
        }

        decorView.addView(notificationView, params)
        activeNotificationView = notificationView

        notificationView.alpha = 0f
        notificationView.translationY = dp(12).toFloat()
        notificationView.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(180)
            .start()

        val removal = Runnable {
            notificationView.animate()
                .alpha(0f)
                .translationY(dp(12).toFloat())
                .setDuration(160)
                .withEndAction {
                    (notificationView.parent as? ViewGroup)?.removeView(notificationView)
                    if (activeNotificationView === notificationView) {
                        activeNotificationView = null
                        notificationRemoval = null
                    }
                }
                .start()
        }

        notificationRemoval = removal
        notificationHandler.postDelayed(removal, 2600L)
    }

    /** 잡음이 없는 합성 차임 파일을 미디어 스트림으로 재생 */
    private fun playAlertChime(chime: AlertChime) {
        val preferenceKey = when (chime) {
            AlertChime.BOARDING_PROMPT -> KEY_SOUND_BOARDING_PROMPT
            AlertChime.BOARDING_RECORDED,
            AlertChime.ALIGHTING_RECORDED -> KEY_SOUND_PASSENGER_RECORDED
            AlertChime.ALIGHTING_COMPLETED -> KEY_SOUND_ALIGHTING_COMPLETED
        }

        if (!prefs.getBoolean(preferenceKey, true)) {
            return
        }

        pendingAlertChimes.addLast(chime)
        playNextAlertChime()
    }

    /** 탑승과 하차 기록에 서로 다른 차임을 재생 */
    private fun playPassengerRecordedChime(action: PassengerAction) {
        playAlertChime(
            if (action == PassengerAction.BOARDING) {
                AlertChime.BOARDING_RECORDED
            } else {
                AlertChime.ALIGHTING_RECORDED
            }
        )
    }

    /** 재생 중인 차임을 끊지 않고 대기열 순서대로 재생 */
    private fun playNextAlertChime() {
        if (alertMediaPlayer != null) return

        while (pendingAlertChimes.isNotEmpty()) {
            val chime = pendingAlertChimes.removeFirst()

            val preferenceKey = when (chime) {
                AlertChime.BOARDING_PROMPT -> KEY_SOUND_BOARDING_PROMPT
                AlertChime.BOARDING_RECORDED,
                AlertChime.ALIGHTING_RECORDED -> KEY_SOUND_PASSENGER_RECORDED
                AlertChime.ALIGHTING_COMPLETED -> KEY_SOUND_ALIGHTING_COMPLETED
            }

            if (!prefs.getBoolean(preferenceKey, true)) continue

            val soundResource = when (chime) {
                AlertChime.BOARDING_PROMPT -> R.raw.boarding_prompt
                AlertChime.BOARDING_RECORDED -> R.raw.boarding_recorded
                AlertChime.ALIGHTING_RECORDED -> R.raw.alighting_recorded
                AlertChime.ALIGHTING_COMPLETED -> R.raw.alighting_completed
            }

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val mediaPlayer = runCatching {
                MediaPlayer.create(this, soundResource, audioAttributes, 0)
            }.onFailure {
                android.util.Log.e("MainActivity", "알림음 초기화 실패: $chime", it)
            }.getOrNull() ?: continue

            alertMediaPlayer = mediaPlayer
            mediaPlayer.setVolume(1f, 1f)

            val finishPlayer: (MediaPlayer) -> Unit = { finishedPlayer ->
                if (alertMediaPlayer === finishedPlayer) alertMediaPlayer = null
                runCatching { finishedPlayer.release() }
                notificationHandler.post { playNextAlertChime() }
            }

            mediaPlayer.setOnCompletionListener(finishPlayer)
            mediaPlayer.setOnErrorListener { failedPlayer, what, extra ->
                android.util.Log.e("MainActivity", "알림음 재생 실패: $chime ($what/$extra)")
                finishPlayer(failedPlayer)
                true
            }

            val started = runCatching { mediaPlayer.start() }.onFailure {
                android.util.Log.e("MainActivity", "알림음 시작 실패: $chime", it)
            }.isSuccess

            if (started) {
                android.util.Log.i("MainActivity", "알림음 재생 시작: $chime")
                return
            }

            if (alertMediaPlayer === mediaPlayer) alertMediaPlayer = null
            runCatching { mediaPlayer.release() }
        }
    }

    /** 사운드 설정을 끄거나 화면을 종료할 때 진행 중인 차임과 예약 해제를 즉시 정리 */
    private fun stopAlertSounds() {
        pendingAlertChimes.clear()

        runCatching { alertMediaPlayer?.stop() }
        runCatching { alertMediaPlayer?.release() }

        alertMediaPlayer = null
    }

    /** 얼굴 감지 후 선택된 동작이 없으면 가능한 작업을 안내 */
    private fun showFaceActionPrompt() {
        if (isTripRecoveryPromptShowing) return

        val boarding = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)

        val message = if (boarding == 0) {
            R.string.camera_status_face_detected_boarding
        } else {
            R.string.camera_status_face_detected_choose_action
        }

        cameraPreview?.showStatus(message)

        if (isFinishing || isDestroyed || faceActionDialog?.isShowing == true) {
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_face_action, null, false)
        dialogView.findViewById<TextView>(R.id.faceActionDialogTitle)
            .setText(R.string.passenger_action_required_title)
        dialogView.findViewById<TextView>(R.id.faceActionDialogMessage).setText(message)

        val alightingButton = dialogView.findViewById<Button>(R.id.faceActionAlighting)
        alightingButton.visibility = if (hasPassengersToAlight()) View.VISIBLE else View.GONE

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()

        faceActionDialog = dialog

        dialog.setOnDismissListener { faceActionDialog = null }
        dialog.setOnCancelListener {
            if (activePassengerAction == null) {
                cameraPreview?.resumeFaceDetection()
                cameraPreview?.showStatus(R.string.camera_status_active)
            }
        }

        dialogView.findViewById<Button>(R.id.faceActionBoarding).setOnClickListener {
            selectPassengerAction(PassengerAction.BOARDING)
            dialog.dismiss()
        }

        alightingButton.setOnClickListener {
            selectPassengerAction(PassengerAction.ALIGHTING)
            dialog.dismiss()
        }

        dialogView.findViewById<TextView>(R.id.faceActionCancel).setOnClickListener {
            dialog.cancel()
        }

        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val horizontalMargin = (32 * resources.displayMetrics.density).toInt()
            setLayout(
                (resources.displayMetrics.widthPixels - horizontalMargin).coerceAtLeast(0),
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        // 팝업이 화면에 표시된 뒤 매번 안내음을 재생해, 재감지 시 안내음이 누락되지 않게 함.
        playAlertChime(AlertChime.BOARDING_PROMPT)
    }

    /** 하차할 수 있는 탑승 인원이 남아 있는지 반환 */
    private fun hasPassengersToAlight(): Boolean {
        val boarding = prefs.getInt(KEY_BOARDING_COUNT, 0).coerceAtLeast(0)
        return boarding > 0
    }

    /** 저장된 탑승·하차 수를 표시하고 하차 수가 탑승 수에 도달하면 버튼을 잠금 */
    private fun updateCounterViews(boarding: Int, alighting: Int) {
        boardingCountLabel?.text    = getString(R.string.count_format, boarding)
        alightingCountLabel?.text   = getString(R.string.count_format, alighting)

        updateManualAdjustmentViews()

        boardingActionButton?.apply {
            val selected = activePassengerAction == PassengerAction.BOARDING

            text = getString(
                if (selected) R.string.boarding_button_active else R.string.boarding_button
            )

            background = roundRect(if (selected) Color.rgb(31, 94, 216) else blue, 15)
        }

        alightingActionButton?.apply {
            isEnabled = boarding > 0

            val selected = activePassengerAction == PassengerAction.ALIGHTING

            text = getString(
                if (selected) R.string.alighting_button_active else R.string.alighting_button
            )

            background = roundRect(if (selected) Color.rgb(216, 112, 44) else orange, 15)
            alpha = if (isEnabled) 1f else 0.45f
        }
    }

    /** 선택된 승하차 모드에 맞는 카메라 안내 문구를 반환 */
    private fun activePassengerStatus(): Int =
        when (activePassengerAction) {
            PassengerAction.BOARDING -> R.string.camera_status_waiting_boarding
            PassengerAction.ALIGHTING -> R.string.camera_status_waiting_alighting
            null -> R.string.camera_status_face_detected_boarding
        }

    /** 비밀번호 변경에 필요한 길이, 소문자, 대문자, 특수 문자 조건을 검사 */
    private fun isValidPassword(value: String): Boolean =
        value.length >= 8 &&
            Regex("[a-z]").containsMatchIn(value) &&
            Regex("[A-Z]").containsMatchIn(value) &&
            value.any { !it.isLetterOrDigit() && !it.isWhitespace() }

    /** 신규는 010 11자리만 허용하고, 기존 고객 수정은 기존 국내 번호 형식을 유지. */
    private fun isValidMobile(digits: String, require010: Boolean = false): Boolean =
        if (require010) {
            Regex("^010[0-9]{8}$").matches(digits)
        } else {
            Regex("^01[016789][0-9]{7,8}$").matches(digits)
        }

    /** 숫자만 있는 휴대폰 번호를 10자리 또는 11자리 형식으로 하이픈을 넣어 표시 */
    private fun formatPhone(value: String): String {
        val digits = value.filter(Char::isDigit)

        return when (digits.length) {
            11 -> "${digits.substring(0, 3)}-${digits.substring(3, 7)}-${digits.substring(7)}"
            10 -> "${digits.substring(0, 3)}-${digits.substring(3, 6)}-${digits.substring(6)}"
            else -> digits
        }
    }

    /** 촬영 이미지를 앱 내부 고객 사진 폴더에 JPEG로 저장하고 파일 경로를 반환 */
    private fun saveFacePhoto(bitmap: Bitmap): String? = runCatching {
        val directory = File(filesDir, "customer_faces").apply { mkdirs() }
        val photo = File(directory, "${System.currentTimeMillis()}-${SecureRandom().nextInt(100000)}.jpg")

        try {
            FileOutputStream(photo).use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
            }
            check(photo.length() > 0L)
            photo.absolutePath
        } catch (error: Exception) {
            photo.delete()
            throw error
        }
    }.getOrNull()

    /** 계정 아이디, 임의 salt, 해시된 비밀번호를 로컬 설정에 기록 */
    private fun savePasswordAccount(id: String, password: String) {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        prefs.edit {
            putString("account_id", id).putString(
                "password_salt",
                salt
            )
                .putString(
                    "password_hash",
                    passwordHash(salt, password)
                )
        }
    }

    /** PBKDF2와 저장 salt를 사용해 비밀번호 해시를 만들고 hex 문자열로 반환 */
    private fun passwordHash(salt: String, password: String): String {
        val saltBytes = ByteArray(salt.length / 2) { index ->
            salt.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

        val spec    = PBEKeySpec(password.toCharArray(), saltBytes, 120_000, 256)
        val factory = runCatching { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256") }
            .getOrElse { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1") }

        return try {
            factory.generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
        } finally {
            spec.clearPassword()
        }
    }

    /** 화면 밀도에 맞춰 dp 값을 픽셀 값으로 변환 */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 화면이 가려지면 카메라 세션과 백그라운드 카메라 스레드를 정리 */
    override fun onPause() {
        isActivityResumed = false
        cameraPreview?.closeCamera()
        super.onPause()
    }

    /** Activity 종료 시 화면 하단에 남아 있는 카드 알림과 예약 작업을 정리 */
    override fun onDestroy() {
        notificationRemoval?.let(notificationHandler::removeCallbacks)

        stopAlertSounds()

        activeNotificationView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
        }

        activeNotificationView  = null
        notificationRemoval     = null

        super.onDestroy()
    }

    /** Activity가 다시 보이면 현재 연결된 카메라 프리뷰를 재시작 */
    override fun onResume() {
        super.onResume()

        isActivityResumed = true
        cameraPreview?.start()

        if (pendingAlightingCompletedDialog) {
            pendingAlightingCompletedDialog = false
            window.decorView.post {
                showAlightingCompletedDialog()
            }
        }
    }

    /** 현재 화면에 맞는 뒤로 이동을 처리하고 메인에서는 종료 확인을 표시 */
    private fun handleBackNavigation() {
        when (currentScreen) {
            SCREEN_MAIN -> showCardAlertDialog(
                title           = getString(R.string.exit_title),
                message         = "", //getString(R.string.exit_message),
                positiveText    = getString(R.string.exit_button),
                negativeText    = getString(R.string.cancel),
                compact         = true,
                onPositive      = {
                    if (!isExitingApp) {
                        isExitingApp = true
                        cameraPreview?.pauseFaceDetection()
                        cameraPreview?.closeCamera()
                        cameraPreview = null
                        detectedFaceBitmap?.recycle()
                        detectedFaceBitmap = null
                        pendingUnregisteredRegistrationPhoto?.recycle()
                        pendingUnregisteredRegistrationPhoto = null
                        activePassengerAction = null

                        lifecycleScope.launch {
                            SafeVehicleLog.kiiInfo("[APP][EXIT][SDK_SHUTDOWN_WAIT]")
                            try {
                                kiiAuth.shutdown()
                            } catch (error: Exception) {
                                SafeVehicleLog.kiiError(
                                    "[APP][EXIT][SDK_SHUTDOWN_FAILURE] " +
                                        "cause=${SafeVehicleLog.summarize(error)}"
                                )
                            } finally {
                                // 프로세스를 곧바로 종료하므로 로그인 해제는 디스크에 동기 저장한다.
                                prefs.edit(commit = true) {
                                    putBoolean(KEY_LOGGED_IN, false)
                                }
                                SafeVehicleLog.kiiInfo("[APP][EXIT][FINISH]")
                                finishAffinity()
                                SafeVehicleLog.kiiInfo(
                                    "[APP][EXIT][PROCESS_TERMINATE] reason=KII_DISPOSE_NOT_REUSABLE"
                                )
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }
                        }
                    }
                }
            )

            "settings"          -> renderMain()
            "manualAdjustment"  -> renderMain()
            "legal", "org", "password" -> renderSettings()
            "customers" -> navigateBackFromCustomerList()
            "customerForm" -> {
                if (editingCustomerId == null) {
                    capturedBitmap?.recycle()
                    capturedBitmap = null
                    if (returnHomeAfterUnregisteredRegistration) {
                        navigateBackFromCustomerList()
                    } else {
                        renderCustomerList()
                    }
                } else {
                    renderCustomerDetail(editingCustomerId?.let(customerDb::getById))
                }
            }
            "customerDetail" -> renderCustomerList()
            else -> renderMain()
        }
    }

    /** 홈에서 시작한 미등록 사용자 등록 흐름을 끝내고 홈으로 복귀한다. */
    private fun navigateBackFromCustomerList() {
        if (returnHomeAfterUnregisteredRegistration) {
            returnHomeAfterUnregisteredRegistration = false
            editingCustomerId = null
            pendingUnregisteredPassengerAction?.let { action ->
                activePassengerAction = action
                pendingUnregisteredPassengerAction = null
            }
            renderMain()
            cameraPreview?.resetPreviewForActionSelection()
        } else {
            renderSettings()
        }
    }
}

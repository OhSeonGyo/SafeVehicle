package com.alpaco.safevehicle

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream

/** 얼굴 사진을 전용 화면에서 촬영하고 선명한 얼굴 사진만 등록 화면으로 반환 */
class CustomerPhotoCaptureActivity : ComponentActivity() {
    companion object {
        /** 촬영 결과 사진이 저장된 임시 파일 경로를 전달하는 Intent extra */
        const val EXTRA_PHOTO_PATH = "customer_photo_path"
    }

    /** 전면 카메라 미리보기와 Camera2 JPEG 촬영을 담당 */
    private var cameraPreview: PhoneCameraPreview? = null

    /** 카메라가 준비되기 전에는 촬영 버튼을 비활성화 */
    private var captureButton: Button? = null

    /** 촬영, 얼굴 확인 진행 상태를 안내 */
    private var guideLabel: TextView? = null

    /** 얼굴 위치와 프레임 안정도에 따른 정렬 진행 링 */
    private var faceProgressRing: FaceCaptureProgressView? = null

    /** 중복 촬영 요청 방지 */
    private var isCheckingPhoto = false
    private var isScreenActive = false

    /** 실시간 얼굴 프레임 분석을 UI 프레임과 겹치지 않게 예약 */
    private val previewCheckHandler = Handler(Looper.getMainLooper())
    private var previewCheckRunnable: Runnable? = null
    private var isAnalyzingPreview = false
    private var automaticCaptureTriggered = false
    private var ignorePreviewFacesUntil = 0L
    private var previousPreviewFaceBounds: Rect? = null
    private var stablePreviewFaceFrames = 0

    /** 원형 프리뷰의 얼굴 정렬 검사에 사용하는 빠른 기기 내 감지기 */
    private val previewFaceDetectorDelegate = lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .build()
        )
    }
    private val previewFaceDetector: FaceDetector by previewFaceDetectorDelegate

    /** 저장 전 촬영 사진에 얼굴이 있는지 검사하는 기기 내 얼굴 감지기 */
    private val faceDetectorDelegate = lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .build()
        )
    }
    private val faceDetector: FaceDetector by faceDetectorDelegate

    /** 촬영 화면을 표시하고 전용 카메라 프리뷰 및 촬영 버튼을 연결 */
    @SuppressLint("InflateParams")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = layoutInflater.inflate(R.layout.screen_customer_photo_capture, null)

        setContentView(root)
        applySystemInsets(root)

        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars     = true
            isAppearanceLightNavigationBars = false
        }

        root.findViewById<View>(R.id.captureBackButton).setOnClickListener { finish() }

        guideLabel          = root.findViewById(R.id.captureGuideLabel)
        faceProgressRing    = root.findViewById(R.id.captureProgressRing)
        captureButton       = root.findViewById<Button>(R.id.capturePhotoButton).apply {
            isEnabled = false
            setOnClickListener { captureAndCheckPhoto() }
        }

        val preview = PhoneCameraPreview(this, faceDetectionEnabled = false)
        cameraPreview = preview

        preview.hideStatusBadge()
        preview.onStatusChanged = { statusResource ->
            if (statusResource != R.string.camera_status_active) {
                guideLabel?.setText(statusResource)
            }
        }

        preview.onCameraReady = {
            captureButton?.isEnabled = true
            guideLabel?.setText(R.string.customer_capture_guide)
            schedulePreviewFaceCheck(350L)
        }

        root.findViewById<FrameLayout>(R.id.captureCameraContainer).addView(
            preview,
            0,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        preview.start()
    }

    /** Camera2 JPEG 원본을 촬영하고 회전 방향과 얼굴 포함 여부를 확인 */
    private fun captureAndCheckPhoto() {
        if (isCheckingPhoto) {
            return
        }

        automaticCaptureTriggered   = true
        isCheckingPhoto             = true
        captureButton?.isEnabled    = false

        guideLabel?.setText(R.string.customer_capture_checking)

        cameraPreview?.captureJpeg { jpeg ->
            if (!isScreenActive || isFinishing || isDestroyed) {
                return@captureJpeg
            }

            if (jpeg == null) {
                showCaptureError(R.string.customer_capture_error_camera)
                return@captureJpeg
            }

            val bitmap = decodeUprightBitmap(jpeg)
            if (bitmap == null) {
                showCaptureError(R.string.customer_capture_error_photo)
                return@captureJpeg
            }

            validateFace(bitmap)
        } ?: showCaptureError(R.string.customer_capture_error_camera)
    }

    /** 프리뷰 프레임을 간격을 두고 분석해 안정된 얼굴이 보이면 자동 촬영 시작 */
    private fun schedulePreviewFaceCheck(delayMillis: Long = 250L) {
        if (!isScreenActive) {
            return
        }

        previewCheckRunnable?.let(previewCheckHandler::removeCallbacks)

        val check = Runnable { analyzePreviewForFace() }

        previewCheckRunnable = check
        previewCheckHandler.postDelayed(check, delayMillis)
    }

    /** 얼굴 중심이 프리뷰 가운데에 있고 타원 가이드 안에서 안정적으로 유지되는지 확인 */
    private fun analyzePreviewForFace() {
        if (!isScreenActive || isCheckingPhoto || automaticCaptureTriggered || isAnalyzingPreview) {
            return
        }

        val cooldownRemaining = ignorePreviewFacesUntil - SystemClock.elapsedRealtime()
        if (cooldownRemaining > 0L) {
            schedulePreviewFaceCheck(cooldownRemaining.coerceAtMost(350L))
            return
        }

        val frame = cameraPreview?.captureBitmap()
        if (frame == null) {
            schedulePreviewFaceCheck(350L)
            return
        }

        isAnalyzingPreview = true
        previewFaceDetector.process(InputImage.fromBitmap(frame, 0))
            .addOnSuccessListener { faces ->
                if (isCheckingPhoto || automaticCaptureTriggered) {
                    return@addOnSuccessListener
                }

                val face = faces.singleOrNull()
                val bounds = face?.boundingBox

                if (bounds == null || !isFaceInsideOval(bounds, frame.width, frame.height)) {
                    faceProgressRing?.setProgress(bounds?.let {
                        calculateAlignmentProgress(it, frame.width, frame.height, stablePreviewFaceFrames)
                    } ?: 0f)

                    resetPreviewFaceStability()

                    val guidance = if (faces.isEmpty()) {
                        R.string.customer_capture_guide
                    } else {
                        R.string.customer_capture_align_face
                    }

                    guideLabel?.setText(guidance)
                    return@addOnSuccessListener
                }

                val isStable = updatePreviewFaceStability(bounds)

                faceProgressRing?.setProgress(
                    calculateAlignmentProgress(
                        bounds, frame.width, frame.height, stablePreviewFaceFrames)
                )

                if (isStable) {
                    automaticCaptureTriggered = true

                    faceProgressRing?.setProgress(1f)
                    captureAndCheckPhoto()
                } else {
                    guideLabel?.setText(R.string.customer_capture_hold_still)
                }
            }
            .addOnFailureListener {
                resetPreviewFaceStability()
                faceProgressRing?.setProgress(0f)
                guideLabel?.setText(R.string.customer_capture_error_face_check)
            }
            .addOnCompleteListener {
                frame.recycle()
                isAnalyzingPreview = false

                if (!isCheckingPhoto && !automaticCaptureTriggered) {
                    schedulePreviewFaceCheck()
                }
            }
    }

    /** 얼굴 중심이 프리뷰의 중앙 20% 안에 있고 얼굴 크기가 가이드에 맞는지 검사 */
    private fun isFaceInsideOval(bounds: Rect, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return false
        }

        val density     = resources.displayMetrics.density
        val ovalRadiusX = 108f * density
        val ovalRadiusY = 130f * density

        val minimumFaceWidth    = frameWidth * 0.22f
        val minimumFaceHeight   = frameHeight * 0.24f

        if (bounds.width() < minimumFaceWidth || bounds.height() < minimumFaceHeight ||
            bounds.width() > ovalRadiusX * 1.65f || bounds.height() > ovalRadiusY * 1.65f
        ) {
            return false
        }

        if (!isFaceCentered(bounds, frameWidth, frameHeight)) {
            return false
        }

        val normalizedX = (bounds.exactCenterX() - frameWidth / 2f) / ovalRadiusX
        val normalizedY = (bounds.exactCenterY() - frameHeight / 2f) / ovalRadiusY

        return normalizedX * normalizedX + normalizedY * normalizedY <= 0.35f
    }

    /** 프리뷰 중앙에서 가로·세로 각각 10% 이내에 얼굴 중심이 있는지 검사 */
    private fun isFaceCentered(bounds: Rect, frameWidth: Int, frameHeight: Int): Boolean {
        if (frameWidth <= 0 || frameHeight <= 0) return false

        val centerX = bounds.exactCenterX() / frameWidth
        val centerY = bounds.exactCenterY() / frameHeight
        return centerX in 0.40f..0.60f && centerY in 0.40f..0.60f
    }

    /** 중심 정렬, 얼굴 크기, 연속 프레임 안정도를 0~1 진행률로 환산 */
    private fun calculateAlignmentProgress(
        bounds: Rect,
        frameWidth: Int,
        frameHeight: Int,
        stableFrames: Int
    ): Float {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return 0f
        }

        val density = resources.displayMetrics.density
        val radiusX = 108f * density
        val radiusY = 130f * density

        val normalizedX = (bounds.exactCenterX() - frameWidth / 2f) / radiusX
        val normalizedY = (bounds.exactCenterY() - frameHeight / 2f) / radiusY

        val centerDistance  = normalizedX * normalizedX + normalizedY * normalizedY
        val centerScore     = (1f - centerDistance / 0.8f).coerceIn(0f, 1f)

        val faceWidthRatio  = bounds.width() / (radiusX * 2f)
        val faceHeightRatio = bounds.height() / (radiusY * 2f)

        val sizeScore = minOf(faceWidthRatio / 0.62f, faceHeightRatio / 0.62f)
            .coerceIn(0f, 1f)
        val stabilityScore = (stableFrames / 5f).coerceIn(0f, 1f)

        return (centerScore * 0.45f + sizeScore * 0.30f + stabilityScore * 0.25f)
            .coerceIn(0f, 1f)
    }

    /** 겹치는 얼굴 위치를 여러 번 확인하고 충분히 안정되면 true 반환 */
    @SuppressLint("CheckResult")
    private fun updatePreviewFaceStability(bounds: Rect): Boolean {
        val previous = previousPreviewFaceBounds

        if (previous == null) {
            stablePreviewFaceFrames = 1
        } else {
            val overlap     = Rect(bounds).apply { intersect(previous) }
            val overlapArea = overlap.width().coerceAtLeast(0) * overlap.height().coerceAtLeast(0)

            val smallerArea = minOf(
                bounds.width() * bounds.height(),
                previous.width() * previous.height()
            ).coerceAtLeast(1)

            stablePreviewFaceFrames = if (overlapArea.toFloat() / smallerArea >= 0.68f) {
                stablePreviewFaceFrames + 1
            } else {
                1
            }
        }

        previousPreviewFaceBounds = Rect(bounds)
        return stablePreviewFaceFrames >= 5
    }

    /** 얼굴이 타원에서 벗어나거나 촬영 오류가 나면 안정 프레임 누적값을 초기화 */
    private fun resetPreviewFaceStability() {
        previousPreviewFaceBounds   = null
        stablePreviewFaceFrames     = 0
    }

    /** JPEG의 EXIF 방향을 적용해 저장과 등록 화면에서 똑바로 보이는 bitmap으로 변환 */
    private fun decodeUprightBitmap(jpeg: ByteArray): Bitmap? = runCatching {
        val sourceBitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null

        val orientation = ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )

        val transform = Matrix()

        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90         -> transform.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180        -> transform.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270        -> transform.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL   -> transform.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL     -> transform.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                transform.postRotate(90f)
                transform.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                transform.postRotate(270f)
                transform.postScale(-1f, 1f)
            }
        }

        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            sourceBitmap
        } else {
            Bitmap.createBitmap(
                sourceBitmap,
                0,
                0,
                sourceBitmap.width,
                sourceBitmap.height,
                transform,
                true
            ).also { corrected ->
                if (corrected !== sourceBitmap) {
                    sourceBitmap.recycle()
                }
            }
        }
    }.getOrNull()

    /** 저장하기 전에 사진 안에 선명하고 충분한 크기의 얼굴 하나가 잡히는지 확인 */
    private fun validateFace(bitmap: Bitmap) {
        faceDetector.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { faces ->
                if (!isScreenActive || isFinishing || isDestroyed) {
                    bitmap.recycle()
                    return@addOnSuccessListener
                }

                val face = faces.singleOrNull()

                when {
                    face == null -> {
                        bitmap.recycle()
                        showCaptureError(R.string.customer_capture_error_one_face)
                    }

                    face.boundingBox.width() < bitmap.width * 0.18f ||
                        face.boundingBox.height() < bitmap.height * 0.18f -> {
                        bitmap.recycle()
                        showCaptureError(R.string.customer_capture_error_face_too_small)
                    }
                    !isFaceCentered(face.boundingBox, bitmap.width, bitmap.height) -> {
                        bitmap.recycle()
                        showCaptureError(R.string.customer_capture_error_face_off_center)
                    }
                    else -> {
                        val facePhoto = cropAroundFace(bitmap, face.boundingBox)

                        if (facePhoto !== bitmap) {
                            bitmap.recycle()
                        }

                        returnPhotoToForm(facePhoto)
                    }
                }
            }
            .addOnFailureListener {
                if (!bitmap.isRecycled) bitmap.recycle()
                if (isScreenActive && !isFinishing && !isDestroyed) {
                    showCaptureError(R.string.customer_capture_error_face_check)
                }
            }
    }

    /** 얼굴 중심을 기준으로 여백을 둔 정사각형 사진을 잘라 식별용 사진으로 사용 */
    private fun cropAroundFace(bitmap: Bitmap, faceBounds: Rect): Bitmap {
        val faceDimension   = maxOf(faceBounds.width(), faceBounds.height())
        val desiredCropSize = (faceDimension * 1.7f).toInt()

        val cropSize    = desiredCropSize.coerceAtMost(minOf(bitmap.width, bitmap.height))
        val cropLeft    = (faceBounds.centerX() - cropSize / 2).coerceIn(0, bitmap.width - cropSize)
        val cropTop     = (faceBounds.centerY() - cropSize / 2).coerceIn(0, bitmap.height - cropSize)

        return Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropSize, cropSize)
    }

    /** 확인된 얼굴 사진을 임시 JPEG로 저장하고 신규 등록 화면에 파일 경로를 반환 */
    @SuppressLint("ThreadConstraint")
    private fun returnPhotoToForm(bitmap: Bitmap) {
        val output = File(cacheDir, "customer-face-${System.currentTimeMillis()}.jpg")

        val saved = runCatching {
            FileOutputStream(output).use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream))
            }
            true
        }.getOrDefault(false)
        bitmap.recycle()

        if (!saved) {
            output.delete()
            showCaptureError(R.string.customer_capture_error_photo)
            return
        }

        setResult(RESULT_OK, Intent().putExtra(EXTRA_PHOTO_PATH, output.absolutePath))
        finish()
    }

    /** 촬영 또는 얼굴 확인 실패를 안내하고 다시 촬영할 수 있게 버튼을 되돌림 */
    private fun showCaptureError(messageResource: Int) {
        if (!isScreenActive || isFinishing || isDestroyed) return

        isCheckingPhoto             = false
        automaticCaptureTriggered   = false
        ignorePreviewFacesUntil     = SystemClock.elapsedRealtime() + 1_500L

        resetPreviewFaceStability()

        faceProgressRing?.setProgress(0f)
        captureButton?.isEnabled = true
        guideLabel?.setText(messageResource)
    }

    /** 촬영 화면 본문에 상태 표시줄과 내비게이션 바 여백을 반영 */
    private fun applySystemInsets(root: View) {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val initialLeft     = root.paddingLeft
        val initialTop      = root.paddingTop
        val initialRight    = root.paddingRight
        val initialBottom   = root.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            view.setPadding(
                initialLeft     + bars.left,
                initialTop      + bars.top,
                initialRight    + bars.right,
                initialBottom   + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** 화면을 다시 열 때 전면 카메라를 재시작 */
    override fun onResume() {
        super.onResume()

        isScreenActive = true
        cameraPreview?.start()
    }

    /** 촬영 화면이 가려지면 카메라 세션을 닫음 */
    override fun onPause() {
        isScreenActive = false

        if (isCheckingPhoto) {
            isCheckingPhoto = false
            automaticCaptureTriggered = false
            faceProgressRing?.setProgress(0f)
        }

        previewCheckRunnable?.let(previewCheckHandler::removeCallbacks)
        previewCheckRunnable = null

        cameraPreview?.closeCamera()

        super.onPause()
    }

    /** Activity 종료 시 얼굴 감지기와 카메라 리소스를 해제 */
    override fun onDestroy() {
        cameraPreview?.closeCamera()

        cameraPreview       = null
        faceProgressRing    = null

        if (faceDetectorDelegate.isInitialized()) {
            faceDetector.close()
        }

        if (previewFaceDetectorDelegate.isInitialized()) {
            previewFaceDetector.close()
        }

        super.onDestroy()
    }
}

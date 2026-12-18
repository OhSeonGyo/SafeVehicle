package com.alpaco.safevehicle

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureFailure
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.TextView
import java.util.concurrent.Executor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions


/**
 * Camera2 전면 카메라 영상을 TextureView에 표시하고 현재 프레임 캡처를 제공
 */
class PhoneCameraPreview(
    context: Context,
    attrs: AttributeSet? = null,
    private val faceDetectionEnabled: Boolean = true
) : FrameLayout(context, attrs) {
    /** 카메라 영상 표면 */
    private val texture = TextureView(context)

    /** 카메라 준비 상태나 오류를 영상 위에 안내 */
    private val status = TextView(context)

    /** 현재 열려 있는 카메라 디바이스 */
    private var camera: CameraDevice? = null

    /** 비동기 카메라 열기 요청의 중복 실행을 막는 상태 */
    @Volatile
    private var isCameraOpening = false

    /** 닫힌 뒤 늦게 도착한 카메라 콜백을 무시하기 위한 요청 세대 번호 */
    @Volatile
    private var cameraOpenAttemptId = 0

    /** 반복 프리뷰 요청을 전달하는 캡처 세션 */
    private var session: CameraCaptureSession? = null

    /** 카메라 처리를 UI 스레드와 분리하는 백그라운드 스레드 */
    private var thread: HandlerThread? = null

    /** 카메라 콜백과 요청을 실행할 Handler */
    private var handler: Handler? = null

    /** 카메라 상태 콜백을 분석 스레드 종료와 분리해 메인 루퍼에서 처리 */
    private val cameraCallbackHandler = Handler(Looper.getMainLooper())

    /** 화면에 맞춰 선택한 카메라 출력 해상도 */
    private var previewSize = Size(1280, 720)

    /** 현재 카메라 센서가 자연 화면 방향에 대해 회전된 각도 */
    private var sensorOrientation = 0

    /** 영상 표시와 얼굴 분석 프레임을 함께 전달받는 ImageReader */
    private var imageReader: ImageReader? = null

    /** 사진 촬영 화면에서 고해상도 JPEG 원본을 받는 ImageReader */
    private var jpegImageReader: ImageReader? = null

    /** JPEG 촬영 결과를 기다리는 단일 콜백 */
    @Volatile
    private var pendingPhotoCallback: ((ByteArray?) -> Unit)? = null

    /** 현재 TextureView 표면에 연결한 카메라 입력 Surface */
    private var previewSurface: Surface? = null

    /** 반복 프리뷰와 얼굴 감지를 재개할 때 사용하는 요청 */
    private var previewRequest: CaptureRequest? = null

    /** 얼굴 감지가 진행 중이면 다음 프레임을 버려 처리 대기열이 쌓이지 않게 함 */
    private var isProcessingFrame = false

    /** 버튼으로 프리뷰 상태를 초기화할 때 진행 중인 이전 분석 결과를 무시 */
    @Volatile
    private var faceAnalysisGeneration = 0

    /** 얼굴을 감지해 영상이 멈춘 상태인지 나타냄 */
    private var isFaceCapturePaused = false

    /** 다음 동작 버튼을 누른 뒤 현재 얼굴이 화면을 떠날 때까지 기다리는 상태 */
    @Volatile
    private var waitingForFaceToLeave = false

    /** 승하차 기록 직후 일시적인 감지 끊김으로 같은 얼굴을 다시 처리하지 않도록 하는 시각 */
    private var ignoreFacesUntilElapsedRealtime = 0L

    /** 얼굴 검출이 잠시 빠져도 같은 사람을 새 얼굴로 다시 처리하지 않음 */
    private var consecutiveEmptyFaceFrames = 0

    /** 크기와 위치가 안정된 얼굴 후보를 연속 프레임에서 추적 */
    private var previousFaceBounds: Rect? = null
    private var stableFaceFrameCount = 0
    private var isShowingFaceNeedsClear = false

    /** 빠른 실시간 얼굴 감지용 on-device ML Kit detector */
    private val faceDetectorDelegate = lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .build()
        FaceDetection.getClient(options)
    }

    private val faceDetector: FaceDetector by faceDetectorDelegate

    /** 얼굴이 잡혀 현재 프레임을 멈췄을 때 복사한 bitmap을 전달 */
    var onFaceDetected: ((Bitmap) -> Unit)? = null

    /** 프리뷰 세션이 준비되어 사진 촬영 요청을 받을 수 있을 때 알림 */
    var onCameraReady: (() -> Unit)? = null

    /** 카메라 상태 문구를 프리뷰 밖의 안내 영역에도 전달 */
    var onStatusChanged: ((Int) -> Unit)? = null

    /** 얼굴 후보가 가이드 안에서 안정되는 진행률을 원형 링에 전달 */
    var onFaceAlignmentProgress: ((Float) -> Unit)? = null

    /** 이전 얼굴이 화면에서 사라졌을 때 대기 중인 얼굴 이미지를 폐기하도록 알림 */
    var onFaceLeft: (() -> Unit)? = null

    /** 영상 뷰와 상태 문구를 배치하고 TextureView 수명주기 이벤트를 연결 */
    init {
        setBackgroundColor(0xFF182430.toInt())

        texture.isOpaque = false

        addView(
            texture,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        status.setText(R.string.camera_status_preparing)

        status.textSize = 12f

        status.isSingleLine = false

        status.maxLines = 2
        status.maxWidth = dp(240)

        status.setHorizontallyScrolling(false)
        status.setTextColor(0xFFFFFFFF.toInt())
        status.setPadding(dp(10), dp(7), dp(10), dp(7))
        status.setBackgroundColor(0xAA0C2521.toInt())

        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setMargins(dp(10), dp(10), dp(10), dp(10))
        })

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            /** 표면이 준비되면 전면 카메라를 염. */
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = openCamera()

            /** 화면 크기가 바뀌면 영상 비율을 유지하도록 TextureView 변환을 다시 계산 */
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                applyPreviewTransform(width, height)
            }

            /** 표면이 사라지면 카메라를 닫고 TextureView가 표면을 해제하도록 허용 */
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                closeCamera()
                return true
            }

            /** 새 프레임 도착 시 별도 처리는 하지 않음 */
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    /** 권한과 표면 상태를 확인한 뒤 전면 카메라 프리뷰를 시작 */
    fun start() {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            updateStatus(R.string.camera_status_permission_needed)
            return
        }

        if (texture.isAvailable) {
            openCamera()
        }
    }

    /** 표면이 준비된 경우 현재 화면의 bitmap을 반환하고, 아니면 null을 반환 */
    fun captureBitmap(): Bitmap? {
        if (!texture.isAvailable) {
            return null
        }

        return texture.bitmap
    }

    /** 미리보기 프레임 대신 카메라 센서의 JPEG 원본을 촬영해 호출자에게 전달 */
    fun captureJpeg(onCaptured: (ByteArray?) -> Unit) {
        val activeCamera    = camera
        val activeSession   = session
        val photoReader     = jpegImageReader
        val requestTemplate = previewRequest

        if (faceDetectionEnabled || activeCamera == null || activeSession == null ||
            photoReader == null || requestTemplate == null || pendingPhotoCallback != null
        ) {
            onCaptured(null)
            return
        }

        pendingPhotoCallback = onCaptured

        try {
            val stillRequest = activeCamera
                .createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                .apply {
                    addTarget(photoReader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.JPEG_ORIENTATION, relativeRotationDegrees())
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                }
                .build()

            activeSession.capture(
                stillRequest,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: android.hardware.camera2.TotalCaptureResult
                    ) {
                        resumePreviewAfterStillCapture(activeSession, requestTemplate)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        finishPhotoCapture(null)
                        resumePreviewAfterStillCapture(activeSession, requestTemplate)
                    }
                },
                cameraCallbackHandler
            )
        } catch (_: Exception) {
            finishPhotoCapture(null)
        }
    }

    /** 촬영 결과 콜백을 메인 스레드에 전달 */
    private fun finishPhotoCapture(jpeg: ByteArray?) {
        val callback = pendingPhotoCallback
        pendingPhotoCallback = null
        cameraCallbackHandler.post { callback?.invoke(jpeg) }
    }

    /** 정지 사진 촬영이 끝나면 실시간 미리보기를 재개 */
    private fun resumePreviewAfterStillCapture(
        activeSession: CameraCaptureSession,
        request: CaptureRequest
    ) {
        runCatching {
            activeSession.setRepeatingRequest(request, null, cameraCallbackHandler)
        }
    }

    /** 완료 안내가 표시되는 동안 프리뷰와 얼굴 감지를 멈춤 */
    fun pauseFaceDetection() {
        isFaceCapturePaused = true
        runCatching { session?.stopRepeating() }
    }

    /** 운영자가 탑승 또는 하차를 기록한 뒤 카메라 프리뷰와 얼굴 감지를 다시 시작 */
    fun resumeFaceDetection(
        waitForFaceToLeave: Boolean = true,
        cooldownAfterResumeMs: Long = 0L
    ) {
        if (isFaceCapturePaused) {
            waitingForFaceToLeave       = waitForFaceToLeave
            consecutiveEmptyFaceFrames  = 0

            if (cooldownAfterResumeMs > 0L) {
                ignoreFacesUntilElapsedRealtime =
                    SystemClock.elapsedRealtime() + cooldownAfterResumeMs
            }
        }

        isFaceCapturePaused = false

        val activeSession = session ?: return
        val request = previewRequest ?: return

        try {
            activeSession.setRepeatingRequest(request, null, cameraCallbackHandler)
            updateStatus(R.string.camera_status_active)
        } catch (_: Exception) {
            updateStatus(R.string.camera_status_preview_failed)
        }
    }

    /** 승하차 모드 선택 시 멈춘 영상과 이전 얼굴 추적을 초기화하고 새 프레임 분석을 시작 */
    fun resetPreviewForActionSelection() {
        faceAnalysisGeneration += 1

        isFaceCapturePaused     = false
        waitingForFaceToLeave   = false

        consecutiveEmptyFaceFrames = 0

        isShowingFaceNeedsClear = false

        ignoreFacesUntilElapsedRealtime = SystemClock.elapsedRealtime() + 350L

        resetFaceStability()
        onFaceAlignmentProgress?.invoke(0f)

        resumeFaceDetection(waitForFaceToLeave = false)
    }

    /** 전면 렌즈가 있는 카메라를 찾아 비동기로 열고 프리뷰 세션을 시작 */
    private fun openCamera() {
        if (camera != null || isCameraOpening || !texture.isAvailable) {
            return
        }

        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        isCameraOpening = true

        val attemptId = ++cameraOpenAttemptId

        try {
            if (thread == null) {
                thread = HandlerThread("PhoneCameraPreview").also { it.start() }
                handler = Handler(thread!!.looper)
            }

            val manager     = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId    = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            }

            if (cameraId == null) {
                isCameraOpening = false
                updateStatus(R.string.camera_status_front_unavailable)
                return
            }

            val characteristics = manager.getCameraCharacteristics(cameraId)

            sensorOrientation   = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            previewSize         = choosePreviewSize(characteristics)

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                /** 열린 카메라 디바이스를 보관하고 프리뷰 세션을 준비 */
                override fun onOpened(device: CameraDevice) {
                    if (attemptId != cameraOpenAttemptId || !texture.isAvailable) {
                        if (attemptId == cameraOpenAttemptId) {
                            isCameraOpening = false
                        }
                        device.close()
                        return
                    }

                    isCameraOpening = false

                    camera = device

                    createPreview(device)
                }

                /** 연결이 끊긴 디바이스를 닫고 상태 문구를 갱신 */
                override fun onDisconnected(device: CameraDevice) {
                    device.close()

                    if (attemptId != cameraOpenAttemptId) {
                        return
                    }

                    isCameraOpening = false

                    if (camera === device) {
                        camera = null
                    }

                    updateStatus(R.string.camera_status_disconnected)
                }

                /** 카메라 열기 오류를 정리하고 사용자에게 상태를 알림 */
                override fun onError(device: CameraDevice, error: Int) {
                    device.close()

                    if (attemptId != cameraOpenAttemptId) {
                        return
                    }

                    isCameraOpening = false

                    if (camera === device) {
                        camera = null
                    }

                    updateStatus(R.string.camera_status_open_failed)
                }
            }, cameraCallbackHandler)
        } catch (_: SecurityException) {
            isCameraOpening = false
            updateStatus(R.string.camera_status_check_permission)
        } catch (_: Exception) {
            isCameraOpening = false
            updateStatus(R.string.camera_status_unavailable)
        }
    }

    /** TextureView 표면을 대상으로 CameraCaptureSession과 반복 프리뷰 요청을 설정 */
    private fun createPreview(device: CameraDevice) {
        try {
            val surfaceTexture = texture.surfaceTexture ?: return

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            applyPreviewTransform(texture.width, texture.height)

            val surface = Surface(surfaceTexture).also { previewSurface = it }
            val outputSurfaces = mutableListOf(surface)

            if (faceDetectionEnabled) {
                val reader = ImageReader.newInstance(
                    previewSize.width,
                    previewSize.height,
                    ImageFormat.YUV_420_888,
                    2
                ).also { imageReader = it }

                reader.setOnImageAvailableListener({ source -> analyzeFrame(source) }, handler)
                outputSurfaces += reader.surface
                previewRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }.build()
            } else {
                val jpegSize = chooseJpegSize(device)
                val photoReader = ImageReader.newInstance(
                    jpegSize.width,
                    jpegSize.height,
                    ImageFormat.JPEG,
                    2
                ).also { jpegImageReader = it }

                photoReader.setOnImageAvailableListener({ source ->
                    val image   = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val jpeg    = image.use { capturedImage ->
                        val buffer = capturedImage.planes.firstOrNull()?.buffer
                            ?: return@use null
                        ByteArray(buffer.remaining()).also(buffer::get)
                    }
                    finishPhotoCapture(jpeg)
                }, handler)
                outputSurfaces += photoReader.surface

                previewRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }.build()
            }

            val request = previewRequest ?: return
            val callback = object : CameraCaptureSession.StateCallback() {
                /** 설정된 세션에서 프리뷰 요청을 반복해 영상을 표시 */
                override fun onConfigured(created: CameraCaptureSession) {
                    if (camera !== device) {
                        created.close()
                        return
                    }

                    session = created

                    try {
                        created.setRepeatingRequest(request, null, cameraCallbackHandler)
                        updateStatus(R.string.camera_status_active)
                        onCameraReady?.invoke()
                    } catch (_: Exception) {
                        updateStatus(R.string.camera_status_preview_failed)
                    }
                }

                /** 세션 구성이 실패하면 오류 문구를 표시 */
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    updateStatus(R.string.camera_status_preview_failed)
                }
            }
            createCaptureSession(device, outputSurfaces, callback)
        } catch (_: Exception) {
            updateStatus(R.string.camera_status_preview_failed)
        }
    }

    /** ImageReader 프레임을 ML Kit에 전달하고 얼굴이 나타나면 표시 영상과 감지를 멈춤 */
    private fun analyzeFrame(reader: ImageReader) {
        val frame = reader.acquireLatestImage() ?: return

        if (isFaceCapturePaused || isProcessingFrame) {
            frame.close()
            return
        }

        isProcessingFrame = true
        val frameGeneration = faceAnalysisGeneration

        // ML Kit processes the Image asynchronously and may invalidate the Image before its
        // success callback runs, so read all frame metadata while the Image is still open.
        val frameWidth  = frame.width
        val frameHeight = frame.height

        val rotationDegrees = frameRotationDegrees()
        val input = try {
            InputImage.fromMediaImage(frame, rotationDegrees)
        } catch (_: Exception) {
            runCatching { frame.close() }
            isProcessingFrame = false
            return
        }

        faceDetector.process(input)
            .addOnSuccessListener { faces ->
                if (frameGeneration != faceAnalysisGeneration) {
                    return@addOnSuccessListener
                }

                if (waitingForFaceToLeave) {
                    if (faces.isEmpty()) {
                        consecutiveEmptyFaceFrames += 1

                        if (consecutiveEmptyFaceFrames >= 10) {
                            waitingForFaceToLeave = false
                            consecutiveEmptyFaceFrames = 0
                            resetFaceStability()
                            onFaceLeft?.invoke()
                        }
                    } else {
                        consecutiveEmptyFaceFrames = 0
                    }
                } else if (!isFaceCapturePaused) {
                    if (faces.isEmpty()) {
                        resetFaceStability()
                        onFaceAlignmentProgress?.invoke(0f)

                        if (isShowingFaceNeedsClear) {
                            isShowingFaceNeedsClear = false
                            updateStatus(R.string.camera_status_active)
                        }
                    } else if (SystemClock.elapsedRealtime() < ignoreFacesUntilElapsedRealtime) {
                        resetFaceStability()
                    } else if (hasStableClearFace(
                            faces,
                            frameWidth,
                            frameHeight,
                            rotationDegrees
                        )
                    ) {
                        isShowingFaceNeedsClear = false
                        pauseForFaceCapture()
                    } else if (!isShowingFaceNeedsClear) {
                        isShowingFaceNeedsClear = true
                        updateStatus(R.string.camera_status_face_needs_clear)
                    }
                }
            }
            .addOnCompleteListener {
                runCatching { frame.close() }
                isProcessingFrame = false
            }
    }

    /** 첫 얼굴 감지에서 마지막 프레임을 멈추고 화면에 사용할 사진을 복사 */
    private fun pauseForFaceCapture() {
        isFaceCapturePaused = true

        runCatching { session?.stopRepeating() }

        val capturedFrame = texture.bitmap
        if (capturedFrame == null) {
            resetFaceStability()
            resumeFaceDetection(waitForFaceToLeave = false)
            return
        }

        resetFaceStability()
        updateStatus(R.string.camera_status_face_detected)
        onFaceDetected?.invoke(capturedFrame)
    }

    /** 얼굴 중심이 프리뷰 정중앙에 있고, 크기와 위치가 안정된 경우에만 감지를 확정 */
    @SuppressLint("CheckResult")
    private fun hasStableClearFace(
        faces: List<com.google.mlkit.vision.face.Face>,
        rawWidth: Int,
        rawHeight: Int,
        rotationDegrees: Int
    ): Boolean {
        val swapsDimensions = rotationDegrees == 90 || rotationDegrees == 270
        val frameWidth      = if (swapsDimensions) rawHeight else rawWidth
        val frameHeight     = if (swapsDimensions) rawWidth else rawHeight

        if (frameWidth <= 0 || frameHeight <= 0) {
            resetFaceStability()
            onFaceAlignmentProgress?.invoke(0f)
            return false
        }

        val candidate = faces
            .map { face -> face.boundingBox }
            .filter { bounds ->
                val widthRatio  = bounds.width().toFloat() / frameWidth
                val heightRatio = bounds.height().toFloat() / frameHeight
                val centerX     = bounds.exactCenterX() / frameWidth
                val centerY     = bounds.exactCenterY() / frameHeight
                widthRatio >= 0.18f &&
                    heightRatio >= 0.20f &&
                    centerX in 0.40f..0.60f &&
                    centerY in 0.40f..0.60f
            }
            .maxByOrNull { bounds -> bounds.width().toLong() * bounds.height() }

        if (candidate == null) {
            resetFaceStability()
            onFaceAlignmentProgress?.invoke(0f)
            return false
        }

        val previous = previousFaceBounds
        if (previous != null) {
            val overlap     = Rect(candidate).apply { intersect(previous) }
            val overlapArea = overlap.width().coerceAtLeast(0) * overlap.height().coerceAtLeast(0)
            val smallerArea = minOf(
                candidate.width() * candidate.height(),
                previous.width() * previous.height()
            ).coerceAtLeast(1)

            stableFaceFrameCount = if (overlapArea.toFloat() / smallerArea >= 0.65f) {
                stableFaceFrameCount + 1
            } else {
                1
            }
        } else {
            stableFaceFrameCount = 1
        }

        previousFaceBounds = Rect(candidate)
        onFaceAlignmentProgress?.invoke((stableFaceFrameCount / 4f).coerceIn(0f, 1f))
        return stableFaceFrameCount >= 4
    }

    /** 얼굴 후보가 바뀌거나 화면에서 사라졌을 때 추적 상태를 초기화 */
    private fun resetFaceStability() {
        previousFaceBounds      = null
        stableFaceFrameCount    = 0
    }

    /** 메인 화면의 버튼 선택에 따라 카메라 상태 배지를 안내 문구로 바꿈 */
    fun showStatus(messageResId: Int) {
        updateStatus(messageResId)
    }

    /** 호출 화면이 별도 안내 문구를 표시할 때 프리뷰 안쪽 배지를 숨김 */
    fun hideStatusBadge() {
        status.visibility = GONE
    }

    /** 원형 프리뷰의 가장자리에서 잘리지 않도록 상태 배지를 위쪽 중앙에 배치 */
    fun centerStatusBadge() {
        status.gravity = android.view.Gravity.CENTER
        status.maxWidth = dp(210)

        (status.layoutParams as? LayoutParams)?.let { params ->
            params.gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            params.setMargins(0, dp(18), 0, 0)
            status.layoutParams = params
        }
    }

    /** 프리뷰 위 상태 배지에 새 안내 문구를 표시 */
    private fun updateStatus(messageResId: Int) {
        status.setText(messageResId)
        onStatusChanged?.invoke(messageResId)
    }

    /** ML Kit에 전달할 이미지 방향을 화면 회전과 카메라 센서 각도에서 계산 */
    private fun frameRotationDegrees(): Int = relativeRotationDegrees()

    /** 표시 영역의 비율에 가깝고 충분한 해상도를 제공하는 카메라 출력을 고름 */
    private fun choosePreviewSize(characteristics: CameraCharacteristics): Size {
        val supportedSizes = characteristics
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java)
            ?.toList()
            .orEmpty()

        if (supportedSizes.isEmpty()) {
            return Size(1280, 720)
        }

        val viewWidth   = texture.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val viewHeight  = texture.height.takeIf { it > 0 } ?: viewWidth
        val targetRatio = viewWidth.toFloat() / viewHeight
        val candidates  = supportedSizes.filter { size ->
            size.width.toLong() * size.height <= 1920L * 1080L &&
                size.width >= viewWidth && size.height >= viewHeight
        }.ifEmpty {
            supportedSizes.filter { size ->
                size.width.toLong() * size.height <= 1920L * 1080L
            }
        }.ifEmpty {
            supportedSizes
        }

        val nearestRatio = candidates.minOf { size ->
            kotlin.math.abs(size.width.toFloat() / size.height - targetRatio)
        }

        return candidates
            .filter { size ->
                kotlin.math.abs(size.width.toFloat() / size.height - targetRatio) <= nearestRatio + 0.15f
            }
            .maxByOrNull { size -> size.width.toLong() * size.height }
            ?: candidates.first()
    }

    /** 카메라가 지원하는 JPEG 중 얼굴 사진에 충분한 4MP 이하의 가장 큰 크기를 선택 */
    private fun chooseJpegSize(device: CameraDevice): Size {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val sizes = manager.getCameraCharacteristics(device.id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.JPEG)
            ?.toList()
            .orEmpty()

        if (sizes.isEmpty()) {
            return previewSize
        }

        val safeSizes = sizes.filter { size ->
            size.width.toLong() * size.height <= 4_000_000L
        }

        return (safeSizes.ifEmpty { sizes })
            .maxByOrNull { size -> size.width.toLong() * size.height }
            ?: previewSize
    }

    /** TextureView의 실제 크기를 기준으로 영상 비율을 유지해 중앙에 최대 크기로 표시 */
    private fun applyPreviewTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) {
            return
        }

        val viewRatio       = viewWidth.toFloat() / viewHeight
        val previewRatio    = previewSize.width.toFloat() / previewSize.height

        // TextureView가 출력 영상을 뷰 크기에 맞춰 늘린 비율을 보정합니다.
        // 영상이 더 넓으면 가로를, 더 길면 세로를 보정해 중앙을 자릅니다.
        val scaleX = if (previewRatio > viewRatio) previewRatio / viewRatio else 1f
        val scaleY = if (previewRatio < viewRatio) viewRatio / previewRatio else 1f

        val transform = Matrix().apply {
            setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
        }

        texture.setTransform(transform)
    }

    /** 센서 기준 회전값과 현재 화면 방향을 함께 반영한 프리뷰 회전 각도를 반환 */
    private fun relativeRotationDegrees(): Int =
        (sensorOrientation - displayRotationDegrees() + 360) % 360

    /** 화면 회전을 도 단위로 반환 */
    private fun displayRotationDegrees(): Int =
        when (texture.display?.rotation ?: Surface.ROTATION_0) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    /** API 28 이상은 SessionConfiguration을 사용하고, 이전 OS는 지원 API로 폴백 */
    @Suppress("DEPRECATION")
    private fun createCaptureSession(
        device: CameraDevice,
        outputSurfaces: List<Surface>,
        callback: CameraCaptureSession.StateCallback
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val callbackExecutor = Executor { command ->
                cameraCallbackHandler.post(command)
            }

            val configuration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputSurfaces.map(::OutputConfiguration),
                callbackExecutor,
                callback
            )

            device.createCaptureSession(configuration)
        } else {
            device.createCaptureSession(outputSurfaces, callback, cameraCallbackHandler)
        }
    }

    /** 반복 요청, 세션, 디바이스, 스레드를 순서대로 안전하게 종료 */
    fun closeCamera() {
        cameraOpenAttemptId += 1
        isCameraOpening = false

        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }

        session = null

        runCatching { camera?.close() }

        camera = null
        imageReader?.setOnImageAvailableListener(null, null)

        runCatching { imageReader?.close() }

        imageReader = null

        jpegImageReader?.setOnImageAvailableListener(null, null)

        runCatching { jpegImageReader?.close() }

        jpegImageReader         = null
        pendingPhotoCallback    = null

        runCatching { previewSurface?.release() }

        previewSurface = null
        previewRequest = null

        isProcessingFrame   = false
        isFaceCapturePaused = false

        thread?.quitSafely()

        thread = null
        handler = null
    }

    /** 뷰가 화면 트리에서 제거될 때 카메라 자원을 정리 */
    override fun onDetachedFromWindow() {
        closeCamera()

        if (faceDetectorDelegate.isInitialized()) {
            faceDetector.close()
        }

        super.onDetachedFromWindow()
    }

    /** 화면 밀도를 반영해 dp 값을 픽셀로 변환 */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

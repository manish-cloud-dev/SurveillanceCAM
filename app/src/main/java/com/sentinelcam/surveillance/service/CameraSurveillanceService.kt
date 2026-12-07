package com.sentinelcam.surveillance.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.sentinelcam.surveillance.MainActivity
import com.sentinelcam.surveillance.R
import com.sentinelcam.surveillance.data.MotionSensitivity
import com.sentinelcam.surveillance.data.SurveillancePrefs
import com.sentinelcam.surveillance.data.SurveillanceState
import com.sentinelcam.surveillance.detector.MotionDetector
import com.sentinelcam.surveillance.network.EmbeddedHttpServer
import com.sentinelcam.surveillance.network.ServerCommandHandler
import com.sentinelcam.surveillance.util.MediaStoreHelper
import com.sentinelcam.surveillance.util.SystemGuard
import com.sentinelcam.surveillance.util.WifiLockManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class CameraSurveillanceService : LifecycleService(), ServerCommandHandler {

    inner class LocalBinder : Binder() {
        fun getService(): CameraSurveillanceService = this@CameraSurveillanceService
    }

    companion object {
        const val CHANNEL_ID = "sentinel_surveillance_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.sentinelcam.ACTION_START"
        const val ACTION_STOP = "com.sentinelcam.ACTION_STOP"
        const val ACTION_RESTART = "com.sentinelcam.ACTION_RESTART"

        private val _sharedState = MutableStateFlow(SurveillanceState())
        val sharedState: StateFlow<SurveillanceState> = _sharedState.asStateFlow()
    }

    private val binder = LocalBinder()
    private lateinit var prefs: SurveillancePrefs
    private lateinit var wifiManager: WifiLockManager
    private lateinit var systemGuard: SystemGuard
    private lateinit var httpServer: EmbeddedHttpServer
    private lateinit var motionDetector: MotionDetector

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private lateinit var cameraExecutor: ExecutorService
    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var previewSurfaceProvider: Preview.SurfaceProvider? = null

    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private var lastProcessedFrameMs = 0L

    private val timestampPaint = Paint().apply {
        color = Color.WHITE
        textSize = 26f
        isAntiAlias = true
        setShadowLayer(4f, 2f, 2f, Color.BLACK)
    }

    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    private val labelBgPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint().apply {
        color = Color.WHITE
        textSize = 22f
        isAntiAlias = true
        isFakeBoldText = true
    }

    override fun onCreate() {
        super.onCreate()
        prefs = SurveillancePrefs(this)
        wifiManager = WifiLockManager(this)
        systemGuard = SystemGuard(this)
        cameraExecutor = Executors.newSingleThreadExecutor()
        motionDetector = MotionDetector(this, cooldownMs = 5_000L)
        httpServer = EmbeddedHttpServer(port = 8080, handler = this)

        motionDetector.detectHumans = prefs.detectHumans
        motionDetector.detectVehicles = prefs.detectVehicles
        motionDetector.sensitivity = prefs.sensitivity
        motionDetector.selectedModel = config.modelFile


        _sharedState.update {
            it.copy(
                username = prefs.username,
                password = prefs.password,
                jpegQuality = prefs.jpegQuality,
                detectHumans = prefs.detectHumans,
                detectVehicles = prefs.detectVehicles,
                sensitivity = prefs.sensitivity,
                isFrontCamera = prefs.isFrontCamera
            )
        }

        createNotificationChannel()
        observeSystemMonitors()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSurveillance()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopSurveillance()
                startSurveillance()
            }
            else -> startSurveillance()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    private fun startSurveillance() {
        val notification = buildNotification("Initializing 24/7 Surveillance...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireWakeLock()
        wifiManager.startMonitoring()
        systemGuard.start()
        _sharedState.update { it.copy(isServiceRunning = true) }

        if (wifiManager.checkCurrentWifi()) {
            httpServer.start()
        }
        bindCameraUseCases()
    }

    private fun stopSurveillance() {
        httpServer.stop()
        wifiManager.stopMonitoring()
        systemGuard.stop()
        runCatching { cameraProvider?.unbindAll() }
        releaseWakeLock()
        _sharedState.update {
            it.copy(
                isServiceRunning = false,
                isStreamingActive = false,
                isTorchOn = false,
                motionDetected = false,
                detectedLabel = ""
            )
        }
    }
    private fun observeSystemMonitors() {
        lifecycleScope.launch {
            combine(
                wifiManager.isWifiConnected,
                wifiManager.wifiIpAddress,
                systemGuard.health
            ) { wifiOk, ip, health ->
                Triple(wifiOk, ip, health)
            }.collect { (wifiOk, ip, health) ->
                val running = _sharedState.value.isServiceRunning
                if (running) {
                    if (wifiOk && !httpServer.isRunning) {
                        httpServer.start()
                    } else if (!wifiOk && httpServer.isRunning) {
                        httpServer.stop()
                    }
                }
                _sharedState.update {
                    it.copy(
                        isWifiConnected = wifiOk,
                        localIpAddress = ip,
                        isStreamingActive = running && wifiOk,
                        batteryPercent = health.batteryPercent,
                        temperatureCelsius = health.temperatureCelsius,
                        isThermalThrottled = health.isOverheating,
                        targetFps = health.recommendedFps
                    )
                }
                if (running) {
                    val statusText = if (wifiOk) {
                        "Live on http://$ip:8080 (${health.recommendedFps} FPS)"
                    } else {
                        "Paused: Waiting for Wi-Fi connection"
                    }
                    updateNotification(statusText)
                }
            }
        }
    }

    fun attachPreviewSurface(surfaceProvider: Preview.SurfaceProvider?) {
        previewSurfaceProvider = surfaceProvider
        if (_sharedState.value.isServiceRunning) {
            bindCameraUseCases()
        }
    }

    private fun bindCameraUseCases() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            cameraProvider = provider
            provider.unbindAll()

            val lensFacing = if (_sharedState.value.isFrontCamera) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                .build()
                .also { it.setAnalyzer(cameraExecutor, ::processImageFrame) }

            val useCases = mutableListOf<androidx.camera.core.UseCase>(analysis)
            previewSurfaceProvider?.let { sp ->
                val preview = Preview.Builder().build().also { it.surfaceProvider = sp }
                useCases.add(preview)
            }

            try {
                camera = provider.bindToLifecycle(this, selector, *useCases.toTypedArray())
                val torchDesired = _sharedState.value.isTorchOn && !_sharedState.value.isFrontCamera
                camera?.cameraControl?.enableTorch(torchDesired)
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImageFrame(image: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val minFrameInterval = 1000L / _sharedState.value.targetFps.coerceAtLeast(1)
            if (now - lastProcessedFrameMs < minFrameInterval) return
            lastProcessedFrameMs = now

            val yBuffer = image.planes[0].buffer
            val yBytes = ByteArray(yBuffer.remaining())
            yBuffer.get(yBytes)

            val bitmap = image.toBitmap()
            val rotated = rotateBitmap(bitmap, image.imageInfo.rotationDegrees)
            if (rotated !== bitmap) bitmap.recycle()

            val motion = motionDetector.analyzeFrame(yBytes, image.width, image.height, rotated, now)

            val canvas = Canvas(rotated)
            for (target in motion.targets) {
                val color = if (target.category == "HUMAN") Color.parseColor("#FF3B30") else Color.parseColor("#00E5FF")
                boxPaint.color = color
                labelBgPaint.color = color
                val rect = target.boundingBox
                canvas.drawRect(rect, boxPaint)
                val tag = "${target.category} (${target.rawLabel} ${(target.score * 100).toInt()}%)"
                val textW = labelTextPaint.measureText(tag)
                val topY = (rect.top - 28f).coerceAtLeast(0f)
                canvas.drawRect(rect.left, topY, rect.left + textW + 14f, topY + 28f, labelBgPaint)
                canvas.drawText(tag, rect.left + 7f, topY + 21f, labelTextPaint)
            }

            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(now))
            val label = if (motion.isMotion) "$stamp [${motion.primaryCategory}]" else stamp
            canvas.drawText(label, 20f, rotated.height - 24f, timestampPaint)

            val baos = ByteArrayOutputStream()
            rotated.compress(Bitmap.CompressFormat.JPEG, _sharedState.value.jpegQuality, baos)
            rotated.recycle()
            val jpegBytes = baos.toByteArray()
            latestJpeg.set(jpegBytes)

            var snapCount = _sharedState.value.snapshotsTaken
            if (motion.shouldSaveSnapshot) {
                if (MediaStoreHelper.saveJpegSnapshot(this, jpegBytes, motion.primaryCategory)) {
                    snapCount++
                }
            }
                        _sharedState.update {
                it.copy(
                    motionDetected = motion.isMotion,
                    detectedLabel = motion.primaryCategory,
                    detectedTargets = motion.targets,
                    analysisWidth = motion.frameWidth,
                    analysisHeight = motion.frameHeight,
                    lastMotionTimestamp = if (motion.isMotion) now else it.lastMotionTimestamp,
                    snapshotsTaken = snapCount
                )
            }

        } finally {
            image.close()
        }
    }

    private fun rotateBitmap(source: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return source
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    override fun getCurrentState(): SurveillanceState = _sharedState.value
    override fun getLatestJpegFrame(): ByteArray? = latestJpeg.get()

    override fun onFlipCamera() {
        val nextFront = !_sharedState.value.isFrontCamera
        prefs.isFrontCamera = nextFront
        motionDetector.reset()
        _sharedState.update {
            it.copy(isFrontCamera = nextFront, isTorchOn = if (nextFront) false else it.isTorchOn)
        }
        ContextCompat.getMainExecutor(this).execute { bindCameraUseCases() }
    }

    override fun onToggleTorch() {
        if (_sharedState.value.isFrontCamera) return
        val nextTorch = !_sharedState.value.isTorchOn
        _sharedState.update { it.copy(isTorchOn = nextTorch) }
        camera?.cameraControl?.enableTorch(nextTorch)
    }

    override fun onTakeSnapshot(): Boolean {
        val frame = latestJpeg.get() ?: return false
        val saved = MediaStoreHelper.saveJpegSnapshot(this, frame, "MANUAL")
        if (saved) _sharedState.update { it.copy(snapshotsTaken = it.snapshotsTaken + 1) }
        return saved
    }

    override fun onSetQuality(quality: Int) {
        prefs.jpegQuality = quality
        _sharedState.update { it.copy(jpegQuality = quality) }
    }

    override fun onSetSensitivity(sensitivity: MotionSensitivity) {
        prefs.sensitivity = sensitivity
        motionDetector.sensitivity = sensitivity
        _sharedState.update { it.copy(sensitivity = sensitivity) }
    }

    override fun onSetDetectHumans(enabled: Boolean) {
        prefs.detectHumans = enabled
        motionDetector.detectHumans = enabled
        _sharedState.update { it.copy(detectHumans = enabled) }
    }

    override fun onSetDetectVehicles(enabled: Boolean) {
        prefs.detectVehicles = enabled
        motionDetector.detectVehicles = enabled
        _sharedState.update { it.copy(detectVehicles = enabled) }
    }

    fun onSetModel(modelFile: String) {
        prefs.modelFile = modelFile
        motionDetector.selectedModel = modelFile
        motionDetector.reset()
        _sharedState.update { it.copy(modelFile = modelFile) }
    }


    fun updateCredentials(user: String, pass: String) {
        prefs.username = user
        prefs.password = pass
        _sharedState.update { it.copy(username = prefs.username, password = prefs.password) }
    }

    fun setPreviewVisible(visible: Boolean) {
        _sharedState.update { it.copy(isPreviewVisible = visible) }
    }

    fun setStealthMode(enabled: Boolean) {
        _sharedState.update { it.copy(isStealthMode = enabled) }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SentinelCam::SurveillanceWakeLock")
                .apply { acquire() }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "SentinelCam::WifiStreamLock")
                .apply { acquire() }
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SentinelCam 24/7 Service",
            NotificationManager.IMPORTANCE_LOW
        )
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
}

private fun buildNotification(text: String): Notification {
    val openIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )
    return NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("SentinelCam Active")
        .setContentText(text)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentIntent(openIntent)
        .setOngoing(true)
        .build()
}

private fun updateNotification(text: String) {
    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
}

override fun onDestroy() {
    stopSurveillance()
    motionDetector.close()
    cameraExecutor.shutdown()
    super.onDestroy()
}
}

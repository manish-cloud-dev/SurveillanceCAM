package com.sentinelcam.surveillance

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Preview
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sentinelcam.surveillance.detector.MotionDetector
import com.sentinelcam.surveillance.service.CameraSurveillanceService
import com.sentinelcam.surveillance.ui.DashboardScreen
import com.sentinelcam.surveillance.ui.SentinelCamTheme

class MainActivity : ComponentActivity() {

    private var surveillanceService: CameraSurveillanceService? = null
    private var isBound = false
    private var pendingSurfaceProvider: Preview.SurfaceProvider? = null
    private var hasCameraPermission by mutableStateOf(false)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CameraSurveillanceService.LocalBinder ?: return
            surveillanceService = binder.getService()
            isBound = true
            surveillanceService?.attachPreviewSurface(pendingSurfaceProvider)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            surveillanceService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        hasCameraPermission = cameraGranted
        if (cameraGranted) {
            bindSurveillanceService()
            requestBatteryOptimizationExemption()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        hasCameraPermission = checkCameraPermission()
        if (hasCameraPermission) {
            bindSurveillanceService()
            requestBatteryOptimizationExemption()
        } else {
            requestRequiredPermissions()
        }

        setContent {
            SentinelCamTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (!hasCameraPermission) {
                        PermissionGateScreen(onGrantClick = { requestRequiredPermissions() })
                    } else {
                        val state by CameraSurveillanceService.sharedState.collectAsStateWithLifecycle()
                        val availableModels = remember {
                            MotionDetector.getAvailableModels(this@MainActivity)
                        }

                        DashboardScreen(
                            state = state,
                            availableModels = availableModels,
                            onModelChange = { surveillanceService?.onSetModel(it) },
                            onStartService = { sendServiceAction(CameraSurveillanceService.ACTION_START) },
                            onStopService = { sendServiceAction(CameraSurveillanceService.ACTION_STOP) },
                            onRestartService = { sendServiceAction(CameraSurveillanceService.ACTION_RESTART) },
                            onQuitApp = { quitAppCompletely() },
                            onFlipCamera = { surveillanceService?.onFlipCamera() },
                            onToggleTorch = { surveillanceService?.onToggleTorch() },
                            onTogglePreview = { surveillanceService?.setPreviewVisible(it) },
                            onToggleStealth = { surveillanceService?.setStealthMode(it) },
                            onQualityChange = { surveillanceService?.onSetQuality(it) },
                            onSensitivityChange = { surveillanceService?.onSetSensitivity(it) },
                            onToggleHumans = { surveillanceService?.onSetDetectHumans(it) },
                            onToggleVehicles = { surveillanceService?.onSetDetectVehicles(it) },
                            onSaveCredentials = { u, p -> surveillanceService?.updateCredentials(u, p) },
                            onSurfaceProviderReady = { sp ->
                                pendingSurfaceProvider = sp
                                surveillanceService?.attachPreviewSurface(sp)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun checkCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestRequiredPermissions() {
        val perms = buildList {
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()
        permissionLauncher.launch(perms)
    }

    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        }
    }

    private fun sendServiceAction(action: String) {
        if (!checkCameraPermission()) {
            requestRequiredPermissions()
            return
        }
        val intent = Intent(this, CameraSurveillanceService::class.java).apply {
            this.action = action
        }
        if (action == CameraSurveillanceService.ACTION_START || action == CameraSurveillanceService.ACTION_RESTART) {
            ContextCompat.startForegroundService(this, intent)
            bindSurveillanceService()
        } else {
            startService(intent)
        }
    }

    private fun bindSurveillanceService() {
        if (isBound) return
        val intent = Intent(this, CameraSurveillanceService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun quitAppCompletely() {
        if (isBound) {
            runCatching { unbindService(serviceConnection) }
            isBound = false
        }
        stopService(Intent(this, CameraSurveillanceService::class.java))
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        if (isBound) {
            runCatching { unbindService(serviceConnection) }
            isBound = false
        }
        super.onDestroy()
    }
}

@Composable
private fun PermissionGateScreen(onGrantClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Camera Permission Required",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "SentinelCam needs camera access to monitor and stream live surveillance footage.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(onClick = onGrantClick) {
            Text("Grant Permissions")
        }
    }
}

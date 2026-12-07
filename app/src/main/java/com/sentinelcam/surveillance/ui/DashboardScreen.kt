package com.sentinelcam.surveillance.ui

import androidx.camera.core.Preview
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.sentinelcam.surveillance.data.MotionSensitivity
import com.sentinelcam.surveillance.data.SurveillanceState
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    state: SurveillanceState,
    availableModels: List<String>,
    onModelChange: (String) -> Unit,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onRestartService: () -> Unit,
    onQuitApp: () -> Unit,
    onFlipCamera: () -> Unit,
    onToggleTorch: () -> Unit,
    onTogglePreview: (Boolean) -> Unit,
    onToggleStealth: (Boolean) -> Unit,
    onQualityChange: (Int) -> Unit,
    onSensitivityChange: (MotionSensitivity) -> Unit,
    onToggleHumans: (Boolean) -> Unit,
    onToggleVehicles: (Boolean) -> Unit,
    onSaveCredentials: (String, String) -> Unit,
    onSurfaceProviderReady: (Preview.SurfaceProvider?) -> Unit
) {
    if (state.isStealthMode) {
        StealthClockOverlay(
            isStreaming = state.isStreamingActive,
            batteryPercent = state.batteryPercent,
            onExitStealth = { onToggleStealth(false) }
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("SentinelCam", fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    IconButton(onClick = { onToggleStealth(true) }) {
                        Icon(
                            imageVector = Icons.Default.DarkMode,
                            contentDescription = "OLED Stealth Blackout",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    IconButton(onClick = onQuitApp) {
                        Icon(
                            imageVector = Icons.Default.PowerSettingsNew,
                            contentDescription = "Quit App",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusBannerCard(state = state)

            PreviewCard(
                state = state,
                onTogglePreview = onTogglePreview,
                onFlipCamera = onFlipCamera,
                onToggleTorch = onToggleTorch,
                onSurfaceProviderReady = onSurfaceProviderReady
            )

            ServiceControlCard(
                isRunning = state.isServiceRunning,
                onStart = onStartService,
                onStop = onStopService,
                onRestart = onRestartService
            )

            DetectionAndQualityCard(
                state = state,
                availableModels = availableModels,
                onModelChange = onModelChange,
                onQualityChange = onQualityChange,
                onSensitivityChange = onSensitivityChange,
                onToggleHumans = onToggleHumans,
                onToggleVehicles = onToggleVehicles
            )

            CredentialsCard(
                currentUsername = state.username,
                currentPassword = state.password,
                onSaveCredentials = onSaveCredentials
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
@Composable
private fun StatusBannerCard(state: SurveillanceState) {
    val dotColor = when {
        state.isStreamingActive -> Color(0xFF3FB950)
        state.isServiceRunning -> Color(0xFFD29922)
        else -> Color(0xFFFF453A)
    }
    val statusTitle = when {
        state.isStreamingActive -> "STREAMING LIVE (WI-FI LOCKED)"
        state.isServiceRunning && !state.isWifiConnected -> "PAUSED — WAITING FOR WI-FI"
        else -> "SURVEILLANCE STOPPED"
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(10.dp).clip(CircleShape).background(dotColor))
                Spacer(modifier = Modifier.width(8.dp))
                Text(statusTitle, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            if (state.detectedLabel.isNotEmpty()) {
                Text(
                    text = "Status: ${state.detectedLabel}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Text(
                text = if (state.isWifiConnected) {
                    "http://${state.localIpAddress}:${state.port}"
                } else {
                    "Connect to Wi-Fi to enable Web Command Center"
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.primary
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val tempText = String.format(Locale.US, "%.1f°C", state.temperatureCelsius)
                Text(
                    text = "Bat: ${state.batteryPercent}%",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = if (state.isThermalThrottled) "Temp: $tempText (THROTTLED)" else "Temp: $tempText",
                    fontSize = 12.sp,
                    color = if (state.isThermalThrottled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("${state.targetFps} FPS", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Snaps: ${state.snapshotsTaken}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PreviewCard(
    state: SurveillanceState,
    onTogglePreview: (Boolean) -> Unit,
    onFlipCamera: () -> Unit,
    onToggleTorch: () -> Unit,
    onSurfaceProviderReady: (Preview.SurfaceProvider?) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Local Camera Feed", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onFlipCamera) {
                        Icon(Icons.Default.Cameraswitch, contentDescription = "Flip Camera")
                    }
                    IconButton(onClick = onToggleTorch, enabled = !state.isFrontCamera) {
                        Icon(
                            imageVector = if (state.isTorchOn) Icons.Default.FlashlightOn else Icons.Default.FlashlightOff,
                            contentDescription = "Toggle Torch",
                            tint = if (state.isTorchOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { onTogglePreview(!state.isPreviewVisible) }) {
                        Icon(
                            imageVector = if (state.isPreviewVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = "Show/Hide Preview"
                        )
                    }
                }
            }

            if (state.isPreviewVisible) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black)
                        .border(
                            width = if (state.motionDetected) 2.dp else 1.dp,
                            color = if (state.motionDetected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                            shape = RoundedCornerShape(10.dp)
                        )
                ) {
                    AndroidView(
                        factory = { ctx ->
                            PreviewView(ctx).apply {
                                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                scaleType = PreviewView.ScaleType.FIT_CENTER
                                onSurfaceProviderReady(surfaceProvider)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
                        if (state.analysisWidth > 0 && state.analysisHeight > 0 && state.detectedTargets.isNotEmpty()) {
                            val scale = minOf(
                                size.width / state.analysisWidth.toFloat(),
                                size.height / state.analysisHeight.toFloat()
                            )
                            val offsetX = (size.width - state.analysisWidth * scale) / 2f
                            val offsetY = (size.height - state.analysisHeight * scale) / 2f

                            for (target in state.detectedTargets) {
                                val boxColor = if (target.category == "HUMAN") Color(0xFFFF3B30) else Color(0xFF00E5FF)
                                val left = offsetX + target.boundingBox.left * scale
                                val top = offsetY + target.boundingBox.top * scale
                                val right = offsetX + target.boundingBox.right * scale
                                val bottom = offsetY + target.boundingBox.bottom * scale

                                drawRect(
                                    color = boxColor,
                                    topLeft = androidx.compose.ui.geometry.Offset(left, top),
                                    size = androidx.compose.ui.geometry.Size(right - left, bottom - top),
                                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 6f)
                                )
                            }
                        }
                    }
                    DisposableEffect(Unit) {
                        onDispose { onSurfaceProviderReady(null) }
                    }
                }
            } else {
                Text(
                    text = "Preview hidden to conserve CPU & battery.",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        }
    }
}
@Composable
private fun ServiceControlCard(
    isRunning: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Service Controls", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onStart,
                    enabled = !isRunning,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Start", fontSize = 12.sp)
                }
                Button(
                    onClick = onStop,
                    enabled = isRunning,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Stop", fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onRestart,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp)
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Restart", fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun DetectionAndQualityCard(
    state: SurveillanceState,
    availableModels: List<String>,
    onModelChange: (String) -> Unit,
    onQualityChange: (Int) -> Unit,
    onSensitivityChange: (MotionSensitivity) -> Unit,
    onToggleHumans: (Boolean) -> Unit,
    onToggleVehicles: (Boolean) -> Unit
) {
    val isAnyAiEnabled = state.detectHumans || state.detectVehicles

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("AI Object Motion Detection", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Person, contentDescription = null, tint = Color(0xFFFF3B30), modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Detect Humans", fontSize = 13.sp)
                }
                Switch(checked = state.detectHumans, onCheckedChange = onToggleHumans)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.DirectionsCar, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Detect Vehicles", fontSize = 13.sp)
                }
                Switch(checked = state.detectVehicles, onCheckedChange = onToggleVehicles)
            }

            if (isAnyAiEnabled) {
                if (availableModels.isNotEmpty()) {
                    Text("Detection Model", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        availableModels.forEach { fileName ->
                            val label = fileName.removeSuffix(".tflite").replace("_", " ")
                            FilterChip(
                                selected = state.modelFile == fileName,
                                onClick = { onModelChange(fileName) },
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }
                }

                Text("AI Confidence Sensitivity", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MotionSensitivity.entries.forEach { level ->
                        FilterChip(
                            selected = state.sensitivity == level,
                            onClick = { onSensitivityChange(level) },
                            label = { Text(level.label, fontSize = 12.sp) }
                        )
                    }
                }
            } else {
                Text(
                    text = "AI tracking OFF (saves to Download/SurveillanceCam/YYYY-MM-DD/HH)",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("Stream JPEG Quality: ${state.jpegQuality}%", fontSize = 13.sp)
            Slider(
                value = state.jpegQuality.toFloat(),
                onValueChange = { onQualityChange(it.toInt()) },
                valueRange = 20f..95f
            )
        }
    }
}
@Composable
private fun CredentialsCard(
    currentUsername: String,
    currentPassword: String,
    onSaveCredentials: (String, String) -> Unit
) {
    var userInput by remember(currentUsername) { mutableStateOf(currentUsername) }
    var passInput by remember(currentPassword) { mutableStateOf(currentPassword) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Web Command Center Auth (Basic)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            OutlinedTextField(
                value = userInput,
                onValueChange = { userInput = it },
                label = { Text("Username") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = passInput,
                onValueChange = { passInput = it },
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = { onSaveCredentials(userInput, passInput) },
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Update Credentials")
            }
        }
    }
}

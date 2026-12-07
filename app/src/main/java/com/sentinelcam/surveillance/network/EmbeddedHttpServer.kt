package com.sentinelcam.surveillance.network

import android.util.Base64
import com.sentinelcam.surveillance.data.MotionSensitivity
import com.sentinelcam.surveillance.data.SurveillanceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale

interface ServerCommandHandler {
    fun getCurrentState(): SurveillanceState
    fun getLatestJpegFrame(): ByteArray?
    fun onFlipCamera()
    fun onToggleTorch()
    fun onTakeSnapshot(): Boolean
    fun onSetQuality(quality: Int)
    fun onSetSensitivity(sensitivity: MotionSensitivity)
}

class EmbeddedHttpServer(
    private val port: Int = 8080,
    private val handler: ServerCommandHandler
) {
    private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        if (isRunning) return
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        isRunning = true

        acceptJob = newScope.launch {
            try {
                val socket = ServerSocket(port).apply { reuseAddress = true }
                serverSocket = socket
                while (isActive && isRunning) {
                    val client = socket.accept()
                    launch { handleClient(client) }
                }
            } catch (_: Exception) {
                isRunning = false
            }
        }
    }

    fun stop() {
        isRunning = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptJob?.cancel()
        scope?.cancel()
        scope = null
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
            val out = BufferedOutputStream(client.getOutputStream())

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val pathWithQuery = parts[1]

            var authHeader: String? = null
            var line: String?
            while (reader.readLine().also { line = it } != null && !line.isNullOrEmpty()) {
                if (line!!.startsWith("Authorization:", ignoreCase = true)) {
                    authHeader = line!!.substringAfter(":").trim()
                }
            }

            if (!isAuthorized(authHeader)) {
                sendUnauthorized(out)
                return
            }

            val path = pathWithQuery.substringBefore("?")
            val query = pathWithQuery.substringAfter("?", "")

            when (path) {
                "/" -> sendHtml(out, buildDashboardHtml())
                "/stream" -> streamMjpeg(client, out)
                "/shot.jpg" -> sendSnapshot(out)
                "/api/status" -> sendJson(out, buildStatusJson())
                "/api/flip" -> {
                    handler.onFlipCamera()
                    sendJson(out, """{"ok":true}""")
                }
                "/api/torch" -> {
                    handler.onToggleTorch()
                    sendJson(out, """{"ok":true}""")
                }
                "/api/snapshot" -> {
                    val saved = handler.onTakeSnapshot()
                    sendJson(out, """{"ok":$saved}""")
                }
                "/api/quality" -> {
                    val v = parseQueryParam(query, "v")?.toIntOrNull()
                    if (v != null) handler.onSetQuality(v.coerceIn(20, 95))
                    sendJson(out, """{"ok":true}""")
                }
                "/api/sensitivity" -> {
                    val v = parseQueryParam(query, "v")?.toIntOrNull()
                    if (v != null) handler.onSetSensitivity(MotionSensitivity.fromOrdinal(v))
                    sendJson(out, """{"ok":true}""")
                }
                else -> sendNotFound(out)
            }
        }
    }

    private fun isAuthorized(authHeader: String?): Boolean {
        if (authHeader == null || !authHeader.startsWith("Basic ", ignoreCase = true)) return false
        val encoded = authHeader.substring(6).trim()
        val decoded = runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), StandardCharsets.UTF_8)
        }.getOrNull() ?: return false
        val state = handler.getCurrentState()
        return decoded == "${state.username}:${state.password}"
    }

    private fun parseQueryParam(query: String, key: String): String? =
        query.split("&").firstOrNull { it.startsWith("$key=") }?.substringAfter("=")

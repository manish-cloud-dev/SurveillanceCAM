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
    fun onSetDetectHumans(enabled: Boolean)
    fun onSetDetectVehicles(enabled: Boolean)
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
                "/api/humans/toggle" -> {
                    handler.onSetDetectHumans(!handler.getCurrentState().detectHumans)
                    sendJson(out, """{"ok":true}""")
                }
                "/api/vehicles/toggle" -> {
                    handler.onSetDetectVehicles(!handler.getCurrentState().detectVehicles)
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
    private suspend fun streamMjpeg(client: Socket, out: BufferedOutputStream) {
        client.soTimeout = 0
        val boundary = "sentinel_frame_boundary"
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(headers)
        out.flush()

        while (isRunning && !client.isClosed) {
            val state = handler.getCurrentState()
            if (!state.isWifiConnected || !state.isStreamingActive) {
                delay(500L)
                continue
            }
            val frame = handler.getLatestJpegFrame()
            if (frame != null && frame.isNotEmpty()) {
                try {
                    val partHeader = (
                        "--$boundary\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame.size}\r\n\r\n"
                        ).toByteArray(StandardCharsets.UTF_8)
                    out.write(partHeader)
                    out.write(frame)
                    out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                } catch (_: Exception) {
                    break
                }
            }
            val intervalMs = (1000L / state.targetFps.coerceAtLeast(1)).coerceAtLeast(50L)
            delay(intervalMs)
        }
    }

    private fun sendSnapshot(out: BufferedOutputStream) {
        val jpeg = handler.getLatestJpegFrame()
        if (jpeg == null || jpeg.isEmpty()) {
            sendNotFound(out)
            return
        }
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${jpeg.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(headers)
        out.write(jpeg)
        out.flush()
    }

    private fun sendUnauthorized(out: BufferedOutputStream) {
        val body = "401 Unauthorized"
        val response = (
            "HTTP/1.1 401 Unauthorized\r\n" +
                "WWW-Authenticate: Basic realm=\"SentinelCam Command Center\"\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n\r\n$body"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(response)
        out.flush()
    }

    private fun sendNotFound(out: BufferedOutputStream) {
        val body = "404 Not Found"
        val response = (
            "HTTP/1.1 404 Not Found\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n\r\n$body"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(response)
        out.flush()
    }

    private fun sendJson(out: BufferedOutputStream, json: String) {
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(headers)
        out.write(bytes)
        out.flush()
    }

    private fun sendHtml(out: BufferedOutputStream, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        out.write(headers)
        out.write(bytes)
        out.flush()
    }

    private fun buildStatusJson(): String {
        val s = handler.getCurrentState()
        val tempStr = String.format(Locale.US, "%.1f", s.temperatureCelsius)
        return """{"motion":${s.motionDetected},"label":"${s.detectedLabel}","humans":${s.detectHumans},"vehicles":${s.detectVehicles},"battery":${s.batteryPercent},"temp":$tempStr,"fps":${s.targetFps},"quality":${s.jpegQuality},"sens":${s.sensitivity.ordinal},"snapshots":${s.snapshotsTaken}}"""
    }

    private fun buildDashboardHtml(): String {
        val s = handler.getCurrentState()
        val anyAiOn = s.detectHumans || s.detectVehicles
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SentinelCam Command Center</title>
<style>
body{margin:0;background:#0A0E14;color:#E6EDF3;font-family:system-ui,sans-serif;display:flex;flex-direction:column;align-items:center;padding:16px}
.wrap{width:100%;max-width:640px}
.card{background:#161B22;border:1px solid #30363D;border-radius:12px;padding:14px;margin-bottom:12px}
.hdr{display:flex;justify-content:space-between;align-items:center;margin-bottom:10px}
.badge{padding:4px 10px;border-radius:99px;font-size:12px;font-weight:700;background:#1F6FEB}
.alert{background:#DA3633}.off{background:#484F58}
img{width:100%;border-radius:8px;background:#000;display:block;min-height:220px;object-fit:contain}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-top:10px}
.grid2{display:grid;grid-template-columns:repeat(2,1fr);gap:8px;margin-top:8px}
button{background:#21262D;color:#E6EDF3;border:1px solid #30363D;border-radius:8px;padding:11px;font-weight:600;cursor:pointer}
.on{border-color:#00E5FF;color:#00E5FF}
.row{display:flex;justify-content:space-between;align-items:center;margin-top:10px;gap:12px}
input[type=range]{flex:1;accent-color:#00E5FF}
select{background:#21262D;color:#E6EDF3;border:1px solid #30363D;padding:8px;border-radius:8px}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <div class="hdr">
      <strong>SENTINEL CAM // AI VISION</strong>
      <span id="mot" class="badge ${if (!anyAiOn) "off" else ""}">${if (!anyAiOn) "AI OFF" else "SCANNING"}</span>
    </div>
    <img src="/stream" alt="Live Stream" />
    <div class="row" style="font-size:13px;color:#8B949E">
      <span id="bat">Battery: ${s.batteryPercent}%</span>
      <span id="tmp">Temp: ${s.temperatureCelsius}°C</span>
      <span id="fps">FPS: ${s.targetFps}</span>
    </div>
  </div>
  <div class="card">
    <div class="grid">
      <button onclick="api('/api/flip')">Flip Cam</button>
      <button onclick="api('/api/torch')">Torch</button>
      <button onclick="api('/api/snapshot')">Snapshot</button>
    </div>
    <div class="grid2">
      <button id="hbtn" class="${if (s.detectHumans) "on" else ""}" onclick="api('/api/humans/toggle')">Humans: ${if (s.detectHumans) "ON" else "OFF"}</button>
      <button id="vbtn" class="${if (s.detectVehicles) "on" else ""}" onclick="api('/api/vehicles/toggle')">Vehicles: ${if (s.detectVehicles) "ON" else "OFF"}</button>
    </div>
    <div class="row">
      <label>Quality (<span id="qv">${s.jpegQuality}</span>%)</label>
      <input type="range" min="20" max="95" value="${s.jpegQuality}" oninput="document.getElementById('qv').innerText=this.value" onchange="api('/api/quality?v='+this.value)">
    </div>
    <div class="row">
      <label>AI Confidence</label>
      <select id="sens" onchange="api('/api/sensitivity?v='+this.value)">
        <option value="0">Low (65%)</option><option value="1">Medium (50%)</option><option value="2">High (35%)</option>
      </select>
    </div>
  </div>
</div>
<script>
document.getElementById('sens').value='${s.sensitivity.ordinal}';
function api(u){fetch(u).then(()=>poll());}
function poll(){fetch('/api/status').then(r=>r.json()).then(d=>{
  const m=document.getElementById('mot');
  const aiOn=d.humans||d.vehicles;
  m.innerText=!aiOn?'AI OFF':(d.motion?(d.label+' DETECTED'):'SCANNING');
  m.className=!aiOn?'badge off':(d.motion?'badge alert':'badge');
  const hb=document.getElementById('hbtn');hb.innerText='Humans: '+(d.humans?'ON':'OFF');hb.className=d.humans?'on':'';
  const vb=document.getElementById('vbtn');vb.innerText='Vehicles: '+(d.vehicles?'ON':'OFF');vb.className=d.vehicles?'on':'';
  document.getElementById('sens').value=d.sens;
  document.getElementById('bat').innerText='Battery: '+d.battery+'%';
  document.getElementById('tmp').innerText='Temp: '+d.temp+'°C';
  document.getElementById('fps').innerText='FPS: '+d.fps;
}).catch(()=>{});}
setInterval(poll,2000);
</script>
</body>
</html>
        """.trimIndent()
    }
}

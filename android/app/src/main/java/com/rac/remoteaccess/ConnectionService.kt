package com.rac.remoteaccess

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AccessRequest(val id: String, val kind: String) // kind: front | back | mic

data class UiState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val paired: Boolean = false,
    val pairCode: String? = null,
    val camera: String? = null,
    val mic: Boolean = false,
    val pending: AccessRequest? = null,
    val log: List<String> = emptyList(),
)

fun kindLabel(k: String?) = when (k) {
    "front" -> "câmera frontal"; "back" -> "câmera traseira"; "mic" -> "microfone"; else -> k ?: ""
}

/**
 * Mantém a conexão criptografada (wss/TLS) com o servidor e controla câmera/microfone.
 * Nada é capturado sem que o proprietário toque em "Permitir" na ConsentActivity.
 */
class ConnectionService : LifecycleService() {

    companion object {
        const val ACTION_CONNECT = "rac.CONNECT"
        const val ACTION_DISCONNECT = "rac.DISCONNECT"
        const val ACTION_ACCEPT = "rac.ACCEPT"
        const val ACTION_DENY = "rac.DENY"
        const val ACTION_STOP_CAMERA = "rac.STOP_CAMERA"
        const val ACTION_STOP_MIC = "rac.STOP_MIC"
        const val EXTRA_REQ = "req"
        private const val CH_STATUS = "status"
        private const val CH_REQ = "requests"
        private const val NOTIF_STATUS = 1
        private const val NOTIF_REQ = 2

        val state = MutableStateFlow(UiState())

        fun send(ctx: Context, action: String, reqId: String? = null) {
            val i = Intent(ctx, ConnectionService::class.java).setAction(action)
            if (reqId != null) i.putExtra(EXTRA_REQ, reqId)
            ctx.startService(i)
        }
    }

    private lateinit var prefs: Prefs
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    @Volatile private var ws: WebSocket? = null
    private var wantConnected = false
    private var retry = 0
    private var rtcCam: RtcStream? = null
    private var rtcMic: RtcStream? = null
    private var iceServers = Rtc.iceServers(null)
    private val nm by lazy { getSystemService(NotificationManager::class.java) }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Status e indicador de captura", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_REQ, "Solicitações de acesso", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_CONNECT -> {
                goForeground()
                state.update { it.copy(running = true) }
                wantConnected = true
                retry = 0
                connect()
            }
            ACTION_DISCONNECT -> shutdown()
            ACTION_ACCEPT -> intent.getStringExtra(EXTRA_REQ)?.let { accept(it) }
            ACTION_DENY -> intent.getStringExtra(EXTRA_REQ)?.let { deny(it) }
            ACTION_STOP_CAMERA -> stopCamera("device")
            ACTION_STOP_MIC -> stopMic("device")
            null -> stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------------- Conexão ----------------

    private fun connect() {
        val base = prefs.serverUrl.trimEnd('/')
        if (!base.startsWith("wss://")) {
            log("Endereço inválido: use wss:// (conexão criptografada).")
            shutdown(); return
        }
        val req = Request.Builder().url("$base/ws/device").build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (webSocket !== ws) return@post
                    retry = 0
                    val hello = JSONObject().put("type", "hello").put("name", prefs.name)
                    prefs.deviceId?.let { hello.put("deviceId", it) }
                    prefs.token?.let { hello.put("token", it) }
                    webSocket.send(hello.toString())
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post { if (webSocket === ws) handle(JSONObject(text)) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { if (webSocket === ws) onDropped("Conexão encerrada ($reason)") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { if (webSocket === ws) onDropped("Falha de conexão: ${t.message}") }
            }
        })
        log("Conectando a $base …")
    }

    private fun onDropped(msg: String) {
        ws = null
        stopCamera(null); stopMic(null) // sem conexão, nenhuma captura continua
        clearPending()
        state.update { it.copy(connected = false) }
        log(msg)
        if (wantConnected) {
            val delay = minOf(30_000L, 1000L shl minOf(retry++, 5))
            main.postDelayed({ if (wantConnected && ws == null) connect() }, delay)
        }
    }

    private fun handle(m: JSONObject) {
        when (m.optString("type")) {
            "welcome" -> {
                if (!m.isNull("token")) {
                    prefs.deviceId = m.getString("deviceId")
                    prefs.token = m.getString("token")
                }
                iceServers = Rtc.iceServers(m.optJSONArray("iceServers"))
                val paired = m.optBoolean("paired")
                val code = if (m.isNull("pairCode")) null else m.optString("pairCode")
                state.update { it.copy(connected = true, paired = paired, pairCode = code) }
                log(if (paired) "Conectado (pareado)." else "Conectado. Código de pareamento: $code")
            }
            "paired" -> {
                state.update { it.copy(paired = true, pairCode = null) }
                log("Pareado com o painel.")
            }
            "request" -> {
                val req = AccessRequest(m.getString("requestId"), m.getString("kind"))
                if (state.value.pending != null) { sendJson(consent(req.id, false)); return }
                state.update { it.copy(pending = req) }
                log("Painel solicitou ${kindLabel(req.kind)}.")
                showRequest(req)
            }
            "cancel" -> if (state.value.pending?.id == m.optString("requestId")) {
                clearPending(); log("Solicitação expirou.")
            }
            "signal" -> {
                val d = m.optJSONObject("data") ?: return
                when (m.optString("stream")) {
                    "camera" -> rtcCam?.onSignal(d)
                    "mic" -> rtcMic?.onSignal(d)
                }
            }
            "stop" -> when (m.optString("kind")) {
                "camera" -> stopCamera("panel")
                "mic" -> stopMic("panel")
            }
            "revoked" -> {
                log("Este aparelho foi revogado pelo painel.")
                prefs.clearCreds()
                state.update { it.copy(paired = false, pairCode = null) }
                shutdown()
            }
        }
    }

    private fun sendJson(o: JSONObject) { ws?.send(o.toString()) }
    private fun consent(id: String, ok: Boolean) = JSONObject().put("type", "consent").put("requestId", id).put("accepted", ok)

    private fun signalOut(stream: String, data: JSONObject) {
        ws?.send(JSONObject().put("type", "signal").put("stream", stream).put("data", data).toString())
    }

    private fun sendState() {
        val s = state.value
        sendJson(JSONObject().put("type", "state").put("camera", s.camera ?: JSONObject.NULL).put("mic", s.mic))
    }

    // ---------------- Consentimento ----------------

    private fun showRequest(req: AccessRequest) {
        val i = Intent(this, ConsentActivity::class.java)
            .putExtra(EXTRA_REQ, req.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(this, 10, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CH_REQ)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Solicitação de acesso")
            .setContentText("O painel pede acesso à ${kindLabel(req.kind)}. Toque para responder.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_REQ, n)
        if (MainActivity.inForeground) startActivity(i)
    }

    private fun clearPending() {
        state.update { it.copy(pending = null) }
        nm.cancel(NOTIF_REQ)
    }

    private fun accept(reqId: String) {
        val req = state.value.pending?.takeIf { it.id == reqId } ?: return
        clearPending()
        sendJson(consent(req.id, true))
        log("Você PERMITIU ${kindLabel(req.kind)}.")
        if (req.kind == "mic") startMic() else startCamera(req.kind)
    }

    private fun deny(reqId: String) {
        val req = state.value.pending?.takeIf { it.id == reqId } ?: return
        clearPending()
        sendJson(consent(req.id, false))
        log("Você RECUSOU ${kindLabel(req.kind)}.")
    }

    // ---------------- Captura ----------------

    private fun startCamera(kind: String) {
        rtcCam?.stop(); rtcCam = null
        state.update { it.copy(camera = kind) }
        goForeground() // tipo "camera" antes de abrir a câmera
        sendState()
        try {
            rtcCam = RtcStream(this, kind, iceServers, { signalOut("camera", it) }, {
                log("Conexão de vídeo falhou (rede bloqueou; configure TURN)."); stopCamera("device")
            }).also { it.offer() }
        } catch (e: Throwable) {
            log("Erro na câmera: ${e.message}"); stopCamera("device")
        }
    }

    private fun stopCamera(by: String?) {
        val was = state.value.camera ?: return
        rtcCam?.stop(); rtcCam = null
        state.update { it.copy(camera = null) }
        goForeground()
        sendState()
        if (by != null) sendJson(JSONObject().put("type", "stopped").put("kind", was).put("by", by))
        log("Câmera interrompida.")
    }

    private fun startMic() {
        rtcMic?.stop(); rtcMic = null
        state.update { it.copy(mic = true) }
        goForeground()
        sendState()
        try {
            rtcMic = RtcStream(this, "mic", iceServers, { signalOut("mic", it) }, {
                log("Conexão de áudio falhou (rede bloqueou; configure TURN)."); stopMic("device")
            }).also { it.offer() }
        } catch (e: Throwable) {
            log("Erro no microfone: ${e.message}"); stopMic("device")
        }
    }

    private fun stopMic(by: String?) {
        if (!state.value.mic) return
        rtcMic?.stop(); rtcMic = null
        state.update { it.copy(mic = false) }
        goForeground()
        sendState()
        if (by != null) sendJson(JSONObject().put("type", "stopped").put("kind", "mic").put("by", by))
        log("Microfone interrompido.")
    }

    private fun shutdown() {
        wantConnected = false
        stopCamera("device"); stopMic("device")
        clearPending()
        ws?.close(1000, "bye"); ws = null
        state.update { it.copy(running = false, connected = false) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---------------- Notificação / indicador permanente ----------------

    private fun fgsType(): Int {
        if (Build.VERSION.SDK_INT < 30) return 0
        var t = 0
        if (Build.VERSION.SDK_INT >= 34) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        if (state.value.camera != null) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (state.value.mic) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        return t
    }

    private fun goForeground() {
        ServiceCompat.startForeground(this, NOTIF_STATUS, buildStatus(), fgsType())
    }

    private fun buildStatus(): Notification {
        val s = state.value
        val parts = mutableListOf<String>()
        s.camera?.let { parts += "🔴 ${kindLabel(it).replaceFirstChar { c -> c.uppercase() }} ATIVA" }
        if (s.mic) parts += "🎙 Microfone ATIVO"
        val text = if (parts.isEmpty()) "Conectado ao painel — nenhuma captura ativa" else parts.joinToString(" · ")
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(if (parts.isEmpty()) android.R.drawable.stat_sys_upload_done else android.R.drawable.ic_menu_camera)
            .setContentTitle("Remote Access Control")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (s.camera != null) b.addAction(0, "Parar câmera", svc(ACTION_STOP_CAMERA, 1))
        if (s.mic) b.addAction(0, "Parar microfone", svc(ACTION_STOP_MIC, 2))
        b.addAction(0, "Desconectar", svc(ACTION_DISCONNECT, 3))
        return b.build()
    }

    private fun svc(action: String, code: Int) = PendingIntent.getService(
        this, code, Intent(this, ConnectionService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
    )

    private fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()) + "  " + msg
        state.update { it.copy(log = (listOf(line) + it.log).take(60)) }
        if (state.value.running) nm.notify(NOTIF_STATUS, buildStatus())
    }

    override fun onDestroy() {
        wantConnected = false
        rtcCam?.stop(); rtcMic?.stop()
        ws?.close(1000, null)
        state.update { it.copy(running = false, connected = false, camera = null, mic = false, pending = null) }
        super.onDestroy()
    }
}

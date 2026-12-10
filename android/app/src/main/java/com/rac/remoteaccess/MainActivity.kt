package com.rac.remoteaccess

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object { @Volatile var inForeground = false }
    private var lastShownReq: String? = null

    private lateinit var prefs: Prefs
    private lateinit var url: EditText
    private lateinit var name: EditText
    private lateinit var connectBtn: Button
    private lateinit var status: TextView
    private lateinit var code: TextView
    private lateinit var indicator: TextView
    private lateinit var stopCam: Button
    private lateinit var stopMic: Button
    private lateinit var stopScreen: Button
    private lateinit var logView: TextView

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        title = "Remote Access Control"

        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 4) }
        root.addView(label("Endereço do servidor (wss://…)"))
        url = EditText(this).apply {
            hint = "wss://seu-servidor.exemplo.com"; setText(prefs.serverUrl)
            inputType = InputType.TYPE_TEXT_VARIATION_URI; isSingleLine = true
        }
        root.addView(url)
        root.addView(label("Nome deste aparelho"))
        name = EditText(this).apply { setText(prefs.name); isSingleLine = true }
        root.addView(name)

        connectBtn = Button(this)
        root.addView(connectBtn)

        status = TextView(this).apply { textSize = 16f; setPadding(0, pad, 0, 0) }
        root.addView(status)
        code = TextView(this).apply {
            textSize = 34f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER; letterSpacing = 0.2f
            setPadding(0, pad / 2, 0, pad / 2)
        }
        root.addView(code)

        indicator = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#C62828")); setTextColor(Color.WHITE)
            textSize = 18f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        root.addView(indicator)
        val stopRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        stopCam = Button(this).apply { text = "⏹ Parar câmera"; setOnClickListener { ConnectionService.send(this@MainActivity, ConnectionService.ACTION_STOP_CAMERA) } }
        stopMic = Button(this).apply { text = "⏹ Parar microfone"; setOnClickListener { ConnectionService.send(this@MainActivity, ConnectionService.ACTION_STOP_MIC) } }
        stopRow.addView(stopCam, LinearLayout.LayoutParams(0, -2, 1f))
        stopRow.addView(stopMic, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(stopRow)
        stopScreen = Button(this).apply { text = "⏹ Parar compartilhamento de tela"; setOnClickListener { ConnectionService.send(this@MainActivity, ConnectionService.ACTION_STOP_SCREEN) } }
        root.addView(stopScreen)

        root.addView(label("Registro"))
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 12f }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        connectBtn.setOnClickListener {
            if (ConnectionService.state.value.running) {
                ConnectionService.send(this, ConnectionService.ACTION_DISCONNECT)
            } else {
                val u = url.text.toString().trim()
                if (!u.startsWith("wss://")) {
                    Toast.makeText(this, "Use um endereço wss:// (criptografado)", Toast.LENGTH_LONG).show(); return@setOnClickListener
                }
                prefs.serverUrl = u
                prefs.name = name.text.toString().ifBlank { prefs.name }
                ContextCompat.startForegroundService(this,
                    Intent(this, ConnectionService::class.java).setAction(ConnectionService.ACTION_CONNECT))
            }
        }

        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ConnectionService.state.collect { s ->
                    connectBtn.text = if (s.running) "Desconectar" else "Conectar"
                    url.isEnabled = !s.running; name.isEnabled = !s.running
                    status.text = when {
                        !s.running -> "Desconectado"
                        !s.connected -> "Conectando…"
                        s.paired -> "✅ Conectado e pareado com o painel"
                        else -> "Conectado. Digite este código no painel para parear:"
                    }
                    code.text = if (s.connected && !s.paired) s.pairCode ?: "" else ""
                    code.visibility = if (code.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                    val active = listOfNotNull(
                        s.camera?.let { "● ${kindLabel(it).uppercase()} ATIVA" },
                        if (s.mic) "● MICROFONE ATIVO" else null,
                        if (s.screen) "● TELA SENDO COMPARTILHADA" else null
                    )
                    indicator.text = active.joinToString("\n")
                    indicator.visibility = if (active.isEmpty()) View.GONE else View.VISIBLE
                    stopCam.visibility = if (s.camera != null) View.VISIBLE else View.GONE
                    stopMic.visibility = if (s.mic) View.VISIBLE else View.GONE
                    stopScreen.visibility = if (s.screen) View.VISIBLE else View.GONE
                    logView.text = s.log.joinToString("\n")
                }
            }
        }
    }

    override fun onResume() {
        super.onResume(); inForeground = true
        // Se uma solicitação chegou enquanto o app estava em segundo plano, mostra a tela de autorização
        ConnectionService.state.value.pending?.takeIf { it.id != lastShownReq }?.let {
            lastShownReq = it.id
            startActivity(Intent(this, ConsentActivity::class.java).putExtra(ConnectionService.EXTRA_REQ, it.id))
        }
    }
    override fun onPause() { inForeground = false; super.onPause() }
}

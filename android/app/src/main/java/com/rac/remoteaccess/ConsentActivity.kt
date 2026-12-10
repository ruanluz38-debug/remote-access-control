package com.rac.remoteaccess

import android.Manifest
import android.app.Activity
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/** Tela de autorização exibida no celular. Só o toque em "Permitir" inicia a captura. */
class ConsentActivity : AppCompatActivity() {

    private var reqId: String? = null
    private var kind: String? = null

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val id = reqId ?: return@registerForActivityResult
        if (granted) {
            ConnectionService.send(this, ConnectionService.ACTION_ACCEPT, id)
        } else {
            Toast.makeText(this, "Permissão do Android negada — solicitação recusada.", Toast.LENGTH_LONG).show()
            ConnectionService.send(this, ConnectionService.ACTION_DENY, id)
        }
        finish()
    }

    // Diálogo oficial do Android para captura de tela (MediaProjection)
    private val projLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val id = reqId ?: return@registerForActivityResult
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            ConnectionService.acceptScreen(this, id, r.resultCode, data)
        } else {
            Toast.makeText(this, "Compartilhamento de tela não autorizado.", Toast.LENGTH_LONG).show()
            ConnectionService.send(this, ConnectionService.ACTION_DENY, id)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Autorização de acesso"
        val req = ConnectionService.state.value.pending
        if (req == null || req.id != intent.getStringExtra(ConnectionService.EXTRA_REQ)) { finish(); return }
        reqId = req.id; kind = req.kind

        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = when (req.kind) { "mic" -> "🎙"; "screen" -> "📱"; else -> "📷" }; textSize = 64f; gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = if (req.kind == "screen") "O painel de controle quer VER A TELA\ndeste celular ao vivo"
                   else "O painel de controle está solicitando acesso à\n${kindLabel(req.kind).uppercase()}"
            textSize = 20f; gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD); setPadding(0, pad / 2, 0, pad / 2)
        })
        root.addView(TextView(this).apply {
            text = (if (req.kind == "screen") "Tudo o que aparecer na tela (mensagens, fotos, senhas digitadas) ficará visível para o painel. Em seguida o Android também vai pedir confirmação. " else "") +
                "A transmissão só começa se você permitir. Um aviso permanente ficará visível enquanto estiver ativa e você pode interrompê-la a qualquer momento."
            gravity = Gravity.CENTER; setPadding(0, 0, 0, pad)
        })
        root.addView(Button(this).apply { text = "Permitir"; setOnClickListener { allow() } })
        root.addView(Button(this).apply {
            text = "Recusar"
            setOnClickListener { ConnectionService.send(this@ConsentActivity, ConnectionService.ACTION_DENY, reqId); finish() }
        })
        setContentView(root)

        // Fecha se a solicitação expirar ou for respondida em outro lugar
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                ConnectionService.state.collect { if (it.pending?.id != reqId) finish() }
            }
        }
    }

    private fun allow() {
        if (kind == "screen") {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            projLauncher.launch(intent)
            return
        }
        val perm = if (kind == "mic") Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            ConnectionService.send(this, ConnectionService.ACTION_ACCEPT, reqId)
            finish()
        } else {
            permLauncher.launch(perm) // diálogo oficial do Android
        }
    }
}

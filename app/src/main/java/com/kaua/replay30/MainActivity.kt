package com.kaua.replay30

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val prefs by lazy { getSharedPreferences("replay30", MODE_PRIVATE) }
    private lateinit var statusText: TextView

    private val resolutions = intArrayOf(480, 720, 1080)
    private val bitrates = intArrayOf(2, 4, 6, 8)
    private val audioModes = arrayOf("Áudio interno", "Microfone", "Interno + microfone")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.parseColor("#101418"))
        }

        root.addView(text("Replay 30s", 30f, true))
        root.addView(text(
            "Gravador leve para celular fraco. Ele guarda continuamente só os últimos " +
                "30 segundos na memória. Toque na bolinha flutuante para salvar esse trecho " +
                "na galeria, sem ficar gravando arquivos o tempo todo.",
            16f, false
        ).apply { setPadding(0, dp(8), 0, dp(18)) })

        root.addView(label("Resolução"))
        root.addView(spinner(
            arrayOf("480p (mais leve)", "720p (recomendado no Moto G20)", "1080p (se a tela permitir)"),
            resolutions.indexOf(prefs.getInt("resolution", 720)).coerceAtLeast(0)
        ) { prefs.edit().putInt("resolution", resolutions[it]).apply() })

        root.addView(label("Qualidade do vídeo (bitrate)"))
        root.addView(spinner(
            arrayOf("2 Mbps (mais leve)", "4 Mbps (recomendado)", "6 Mbps", "8 Mbps (mais pesado)"),
            bitrates.indexOf(prefs.getInt("bitrate", 4)).coerceAtLeast(0)
        ) { prefs.edit().putInt("bitrate", bitrates[it]).apply() })

        root.addView(label("Áudio"))
        root.addView(spinner(
            audioModes,
            prefs.getInt("audioMode", 0).coerceIn(0, 2)
        ) { prefs.edit().putInt("audioMode", it).apply() })

        root.addView(text(
            "Duração do replay: 30 segundos  •  30 fps  •  padrão pensado para o Moto G20 (4 GB de RAM): 720p + 4 Mbps.",
            14f, false
        ).apply { setPadding(0, dp(16), 0, dp(16)) })

        val startButton = Button(this).apply {
            text = "Iniciar replay de 30s"
            textSize = 18f
            setOnClickListener { startFlow() }
        }
        root.addView(startButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(58)
        ))

        val stopButton = Button(this).apply {
            text = "Parar"
            textSize = 16f
            setOnClickListener {
                startService(Intent(this@MainActivity, ReplayService::class.java).apply {
                    action = ReplayService.ACTION_STOP
                })
                updateStatus()
            }
        }
        root.addView(stopButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
        ).apply { topMargin = dp(10) })

        statusText = text("", 15f, false).apply { setPadding(0, dp(16), 0, dp(8)) }
        root.addView(statusText)

        root.addView(text(
            "Como usar:\n" +
                "1. Toque em Iniciar e permita a bolinha flutuante, o áudio e a captura de tela.\n" +
                "2. Jogue normalmente. O app mantém só os últimos 30 segundos.\n" +
                "3. Toque na bolinha vermelha para salvar os últimos 30s em Filmes/Replay30 (galeria).\n" +
                "4. Segure a bolinha para parar. Você também pode arrastá-la para outro canto.\n\n" +
                "Observação: alguns jogos/apps bloqueiam o áudio interno ou a captura da tela. " +
                "Nesses casos o vídeo pode sair sem som interno ou preto, por limitação do Android/app.",
            14f, false
        ))

        setContentView(ScrollView(this).apply { addView(root) })
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        if (::statusText.isInitialized) updateStatus()
    }

    private fun updateStatus() {
        statusText.text = if (ReplayService.isRunning) {
            "Status: gravando o buffer de 30s. Toque na bolinha para salvar."
        } else {
            "Status: parado."
        }
    }

    private fun startFlow() {
        if (ReplayService.isRunning) {
            Toast.makeText(this, "Já está gravando o buffer de 30s.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Permita a bolinha flutuante e volte aqui.", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        // RECORD_AUDIO is also required by Android for internal-audio capture.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        requestProjection()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (requestCode == REQ_AUDIO) {
            if (granted) startFlow()
            else Toast.makeText(
                this,
                "Sem permissão de áudio o Android não libera nem o áudio interno.",
                Toast.LENGTH_LONG
            ).show()
        } else if (requestCode == REQ_NOTIF) {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    @Deprecated("Used to avoid extra dependencies and keep the APK light")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Captura de tela não permitida.", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, ReplayService::class.java).apply {
            action = ReplayService.ACTION_START
            putExtra(ReplayService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ReplayService.EXTRA_RESULT_DATA, data)
            putExtra("resolution", prefs.getInt("resolution", 720))
            putExtra("bitrate", prefs.getInt("bitrate", 4))
            putExtra("audioMode", prefs.getInt("audioMode", 0))
        }
        startForegroundService(intent)
        Toast.makeText(this, "Buffer de 30s iniciado.", Toast.LENGTH_SHORT).show()
        // Let the user go straight to the game.
        moveTaskToBack(true)
    }

    private fun spinner(items: Array<String>, selected: Int, onPick: (Int) -> Unit): Spinner {
        return Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                items
            )
            setSelection(selected)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) = onPick(position)

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            )
        }
    }

    private fun label(value: String): TextView = text(value, 15f, true).apply {
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun text(value: String, size: Float, bold: Boolean): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.START
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PROJECTION = 1001
        private const val REQ_AUDIO = 1002
        private const val REQ_NOTIF = 1003
    }
}

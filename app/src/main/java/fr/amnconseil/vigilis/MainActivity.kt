package fr.amnconseil.vigilis

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var btn: Button
    private lateinit var bubbleBtn: Button
    private lateinit var status: TextView
    private lateinit var front: Switch
    private lateinit var audio: Switch
    private lateinit var quality: Spinner
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 1000) } }
    private val receiver = object : BroadcastReceiver() { override fun onReceive(c: Context?, i: Intent?) = refresh() }

    private val perms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.CAMERA] == true) startRec()
        else Toast.makeText(this, "Permission caméra requise", Toast.LENGTH_LONG).show()
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null)
            ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java)
                .putExtra(OverlayService.EXTRA_CODE, r.resultCode).putExtra(OverlayService.EXTRA_DATA, r.data))
    }

    private fun toggleBubble() {
        if (OverlayService.running) {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP)); return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Autorisez l'affichage par-dessus les autres applis", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))); return
        }
        projectionLauncher.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val navy = Color.parseColor("#1B2A4A"); val accent = Color.parseColor("#E85D2A")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(64, 160, 64, 64); setBackgroundColor(navy)
        }
        root.addView(TextView(this).apply { text = "Vigilis"; textSize = 34f; setTextColor(Color.WHITE) })
        root.addView(TextView(this).apply {
            text = "Filme en arrière-plan, même écran éteint"; setTextColor(Color.LTGRAY); setPadding(0, 8, 0, 64)
        })
        front = Switch(this).apply { text = "Caméra frontale"; setTextColor(Color.WHITE) }
        audio = Switch(this).apply { text = "Enregistrer le son"; isChecked = true; setTextColor(Color.WHITE) }
        quality = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("FHD", "UHD", "HD"))
        }
        listOf(front, audio, quality).forEach { root.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = 24 }) }
        btn = Button(this).apply {
            textSize = 20f; setTextColor(Color.WHITE); setBackgroundColor(accent)
            setOnClickListener { if (RecordingService.isRecording) stopRec() else askAndStart() }
        }
        root.addView(btn, LinearLayout.LayoutParams(-1, 180).apply { topMargin = 80 })
        bubbleBtn = Button(this).apply {
            textSize = 16f; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#2E4470"))
            setOnClickListener { toggleBubble() }
        }
        root.addView(bubbleBtn, LinearLayout.LayoutParams(-1, 150).apply { topMargin = 32 })
        status = TextView(this).apply { setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, 32, 0, 0) }
        root.addView(status)
        root.addView(TextView(this).apply {
            text = "Vidéos : Galerie › Movies/Vigilis\nVous pouvez verrouiller l'écran une fois l'enregistrement lancé."
            setTextColor(Color.GRAY); gravity = Gravity.CENTER; setPadding(0, 64, 0, 0)
        })
        root.addView(TextView(this).apply {
            text = "Version ${BuildConfig.VERSION_NAME} · Vérifier les mises à jour"
            setTextColor(Color.parseColor("#E85D2A")); gravity = Gravity.CENTER; setPadding(0, 48, 0, 0)
            setOnClickListener { Updater.check(this@MainActivity, manual = true) }
        })
        setContentView(root)
        Updater.check(this)
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(this, receiver, IntentFilter("fr.amnconseil.vigilis.STATE"), ContextCompat.RECEIVER_NOT_EXPORTED)
        handler.post(tick)
    }
    override fun onPause() { super.onPause(); unregisterReceiver(receiver); handler.removeCallbacks(tick) }

    private fun askAndStart() {
        val need = mutableListOf(Manifest.permission.CAMERA)
        if (audio.isChecked) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28) need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startRec() else perms.launch(missing.toTypedArray())
    }

    private fun startRec() {
        ContextCompat.startForegroundService(this, Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_START)
            .putExtra(RecordingService.EXTRA_FRONT, front.isChecked)
            .putExtra(RecordingService.EXTRA_AUDIO, audio.isChecked)
            .putExtra(RecordingService.EXTRA_QUALITY, quality.selectedItem as String))
    }

    private fun stopRec() {
        startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
    }

    private fun refresh() {
        val rec = RecordingService.isRecording
        btn.text = if (rec) "■  Arrêter" else "●  Enregistrer"
        status.text = if (rec) {
            val s = (System.currentTimeMillis() - RecordingService.startedAt) / 1000
            "Enregistrement… %02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        } else "Prêt"
        listOf(front, audio, quality).forEach { it.isEnabled = !rec }
        bubbleBtn.text = if (OverlayService.running) "Fermer la pastille" else "Afficher la pastille (capture / écran)"
    }
}

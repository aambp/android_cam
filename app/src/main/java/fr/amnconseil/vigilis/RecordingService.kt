package fr.amnconseil.vigilis

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import android.provider.MediaStore
import android.widget.Toast
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.*

class RecordingService : LifecycleService() {
    companion object {
        const val ACTION_START = "start"; const val ACTION_STOP = "stop"; const val ACTION_TORCH = "torch"
        private const val CHANNEL = "rec"; private const val NOTIF_ID = 1
        fun start(c: Context): Boolean = try {
            ContextCompat.startForegroundService(c, Intent(c, RecordingService::class.java).setAction(ACTION_START)); true
        } catch (e: Exception) {
            Toast.makeText(c, "Ouvrez Vigilis pour lancer la caméra", Toast.LENGTH_LONG).show(); false
        }
        fun stop(c: Context) { try { c.startService(Intent(c, RecordingService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {} }
        fun torch(c: Context) { try { c.startService(Intent(c, RecordingService::class.java).setAction(ACTION_TORCH)) } catch (_: Exception) {} }
    }

    private var recording: Recording? = null
    private var camera: Camera? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var starting = false
    private var recorderObj: Recorder? = null
    private var audioOn = false
    private var splitting = false
    private var segment = 0
    private val handler = Handler(Looper.getMainLooper())
    private val splitter = Runnable { val r = recording; if (r != null) { splitting = true; recording = null; r.stop() } }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> if (!AppState.cam.value.recording && !starting) start()
            ACTION_STOP -> stopRecording()
            ACTION_TORCH -> toggleTorch()
        }
        return START_NOT_STICKY
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun start() {
        if (!has(Manifest.permission.CAMERA)) { toast("Permission caméra manquante : ouvrez Vigilis"); stopSelf(); return }
        starting = true
        val audio = Prefs.camAudio && has(Manifest.permission.RECORD_AUDIO)
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or (if (audio) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try { ServiceCompat.startForeground(this, NOTIF_ID, notification(), type) }
        catch (e: Exception) { toast("Ouvrez Vigilis pour lancer la caméra"); starting = false; stopSelf(); return }

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vigilis:cam").apply { acquire() }

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            val q = when (Prefs.camQuality) { "UHD" -> Quality.UHD; "HD" -> Quality.HD; else -> Quality.FHD }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))).build()
            val vc = VideoCapture.withOutput(recorder)
            val sel = if (Prefs.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            try { provider.unbindAll(); camera = provider.bindToLifecycle(this, sel, vc) }
            catch (e: Exception) { toast("Caméra indisponible"); cleanup(); return@addListener }

            recorderObj = recorder; audioOn = audio; segment = 0
            if (!startSegment()) { cleanup(); return@addListener }
            starting = false
            AppState.cam.value = CamState(true, System.currentTimeMillis(), false)
            refreshNotification()
            Haptics.tick(this, true)
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startSegment(): Boolean {
        val recorder = recorderObj ?: return false
        if (freeBytes() < 300L * 1024 * 1024) { toast("Stockage presque plein : arrêt"); return false }
        segment++
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "Vigilis_cam_" + stamp() + (if (segment > 1) "_p$segment" else ""))
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Vigilis")
        }
        val out = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        var pending = recorder.prepareRecording(this, out)
        if (audioOn) pending = pending.withAudioEnabled()
        recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
            if (ev is VideoRecordEvent.Finalize) {
                AppState.notifyMedia()
                if (splitting) { splitting = false; if (!startSegment()) cleanup(); return@start }
                if (ev.hasError() && ev.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE)
                    toast("Enregistrement interrompu (${ev.error})")
                else toast("Vidéo enregistrée dans Movies/Vigilis")
                cleanup()
            }
        }
        val seg = Prefs.segmentMin
        handler.removeCallbacks(splitter)
        if (seg > 0) handler.postDelayed(splitter, seg * 60_000L)
        return true
    }

    private fun toggleTorch() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) { toast("Pas de flash sur cette caméra"); return }
        val on = !AppState.cam.value.torch
        cam.cameraControl.enableTorch(on)
        AppState.cam.value = AppState.cam.value.copy(torch = on)
        refreshNotification()
    }

    private fun stopRecording() {
        handler.removeCallbacks(splitter); splitting = false
        val r = recording
        if (r != null) { recording = null; r.stop() } else cleanup()
    }

    private fun cleanup() {
        handler.removeCallbacks(splitter)
        starting = false; recorderObj = null
        camera = null
        AppState.cam.value = CamState()
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { recording?.stop(); recording = null; AppState.cam.value = CamState(); super.onDestroy() }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date())
    private fun toast(m: String) = Handler(Looper.getMainLooper()).post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Enregistrement caméra", NotificationManager.IMPORTANCE_LOW))
        fun pi(action: String, rc: Int) = PendingIntent.getService(this, rc,
            Intent(this, RecordingService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val st = AppState.cam.value
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle("Vigilis filme")
            .setContentText(if (Prefs.front) "Caméra frontale" else "Caméra arrière")
            .setOngoing(true).setUsesChronometer(true)
            .setWhen(if (st.recording) st.startedAt else System.currentTimeMillis())
            .setContentIntent(open)
            .addAction(0, "Arrêter", pi(ACTION_STOP, 1))
            .addAction(0, if (st.torch) "Lampe off" else "Lampe", pi(ACTION_TORCH, 2))
            .build()
    }
}

package fr.amnconseil.vigilis

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import android.provider.MediaStore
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
        const val ACTION_START = "start"; const val ACTION_STOP = "stop"
        const val EXTRA_FRONT = "front"; const val EXTRA_AUDIO = "audio"; const val EXTRA_QUALITY = "quality"
        const val CHANNEL = "rec"; const val NOTIF_ID = 1
        @Volatile var isRecording = false
            private set
        var startedAt = 0L
            private set
    }

    private var recording: Recording? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> if (!isRecording) start(
                intent.getBooleanExtra(EXTRA_FRONT, false),
                intent.getBooleanExtra(EXTRA_AUDIO, true),
                intent.getStringExtra(EXTRA_QUALITY) ?: "FHD")
            ACTION_STOP -> stopRecording()
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun start(front: Boolean, audioWanted: Boolean, q: String) {
        val audio = audioWanted && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
            (if (audio) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        ServiceCompat.startForeground(this, NOTIF_ID, notification(), if (Build.VERSION.SDK_INT >= 30) type else 0)

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vigilis:rec").apply { acquire() }

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val quality = when (q) { "UHD" -> Quality.UHD; "HD" -> Quality.HD; else -> Quality.FHD }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
                .build()
            val videoCapture = VideoCapture.withOutput(recorder)
            val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, selector, videoCapture)
            } catch (e: Exception) { stopSelf(); return@addListener }

            val name = "Vigilis_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Vigilis")
            }
            val output = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                .setContentValues(values).build()
            var pending = recorder.prepareRecording(this, output)
            if (audio) pending = pending.withAudioEnabled()
            recording = pending.start(ContextCompat.getMainExecutor(this)) { ev ->
                if (ev is VideoRecordEvent.Finalize) { isRecording = false; cleanup() }
            }
            isRecording = true; startedAt = System.currentTimeMillis()
            sendBroadcast(Intent("fr.amnconseil.vigilis.STATE").setPackage(packageName))
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopRecording() {
        if (recording != null) { recording?.stop(); recording = null } else cleanup()
    }

    private fun cleanup() {
        isRecording = false
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        sendBroadcast(Intent("fr.amnconseil.vigilis.STATE").setPackage(packageName))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { recording?.stop(); recording = null; super.onDestroy() }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Enregistrement", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_rec)
            .setContentTitle("Vigilis enregistre")
            .setContentText("Caméra active – appuyez sur Arrêter pour terminer")
            .setOngoing(true).setUsesChronometer(true).setWhen(System.currentTimeMillis())
            .setContentIntent(open)
            .addAction(0, "Arrêter", stop)
            .build()
    }
}

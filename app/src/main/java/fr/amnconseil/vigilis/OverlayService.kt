package fr.amnconseil.vigilis

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.*
import android.widget.ImageView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs

class OverlayService : Service() {
    companion object {
        const val EXTRA_CODE = "code"; const val EXTRA_DATA = "data"; const val ACTION_STOP = "stop"
        @Volatile var running = false
            private set
    }

    private lateinit var wm: WindowManager
    private lateinit var bubble: ImageView
    private lateinit var lp: WindowManager.LayoutParams
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recPfd: ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    private var w = 0; private var h = 0; private var dpi = 0
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (running) return START_NOT_STICKY
        ServiceCompat.startForeground(this, 2, notification(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        val data: Intent = (if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)) ?: run { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = mpm.getMediaProjection(intent!!.getIntExtra(EXTRA_CODE, 0), data)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)
        setupDisplay(); showBubble(); running = true
        return START_NOT_STICKY
    }

    private fun setupDisplay() {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(m)
        w = m.widthPixels; h = m.heightPixels; dpi = m.densityDpi
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        // Un seul VirtualDisplay (obligatoire Android 14) : on bascule sa surface entre capture et enregistrement
        display = projection!!.createVirtualDisplay("vigilis", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, main)
    }

    private fun showBubble() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val size = (56 * resources.displayMetrics.density).toInt()
        bubble = ImageView(this).apply {
            setImageResource(R.drawable.ic_bubble); setPadding(size / 5, size / 5, size / 5, size / 5)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#E61B2A4A")) }
        }
        lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = 0; y = 400
        }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        val longPress = Runnable { moved = true; toggleRecording() }
        bubble.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; moved = false
                    main.postDelayed(longPress, 600) }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - tx; val dy = e.rawY - ty
                    if (abs(dx) > 15 || abs(dy) > 15) { moved = true; main.removeCallbacks(longPress) }
                    if (moved) { lp.x = sx + dx.toInt(); lp.y = sy + dy.toInt(); wm.updateViewLayout(bubble, lp) }
                }
                MotionEvent.ACTION_UP -> { main.removeCallbacks(longPress); if (!moved) screenshot() }
            }
            true
        }
        wm.addView(bubble, lp)
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.FRANCE).format(Date())

    private fun screenshot() {
        if (recorder != null) { Toast.makeText(this, "Arrêtez l'enregistrement d'abord (appui long)", Toast.LENGTH_SHORT).show(); return }
        bubble.visibility = View.INVISIBLE
        reader?.acquireLatestImage()?.close() // purge
        main.postDelayed({
            val img = reader?.acquireLatestImage()
            bubble.visibility = View.VISIBLE
            if (img == null) { Toast.makeText(this, "Capture indisponible, réessayez", Toast.LENGTH_SHORT).show(); return@postDelayed }
            val p = img.planes[0]
            val bmp = Bitmap.createBitmap(p.rowStride / p.pixelStride, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(p.buffer); img.close()
            val out = Bitmap.createBitmap(bmp, 0, 0, w, h)
            val v = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Vigilis_${stamp()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vigilis")
            }
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)?.let { u ->
                contentResolver.openOutputStream(u)?.use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            flash(); Toast.makeText(this, "Capture enregistrée", Toast.LENGTH_SHORT).show()
        }, 250)
    }

    private fun flash() { bubble.animate().scaleX(1.3f).scaleY(1.3f).setDuration(120).withEndAction {
        bubble.animate().scaleX(1f).scaleY(1f).setDuration(120) } }

    private fun setBubbleColor(c: String) { (bubble.background as GradientDrawable).setColor(Color.parseColor(c)) }

    private fun toggleRecording() {
        if (recorder == null) startRec() else stopRec()
    }

    private fun startRec() {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "Vigilis_ecran_${stamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Vigilis")
        }
        recUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return
        recPfd = contentResolver.openFileDescriptor(recUri!!, "w")
        val rw = w / 2 * 2; val rh = h / 2 * 2
        recorder = (if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()).apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(rw, rh); setVideoFrameRate(30); setVideoEncodingBitRate(8_000_000)
            setOutputFile(recPfd!!.fileDescriptor)
            prepare()
        }
        display?.resize(rw, rh, dpi)
        display?.surface = recorder!!.surface
        recorder!!.start()
        setBubbleColor("#E6E53935"); flash()
        Toast.makeText(this, "Enregistrement de l'écran… (appui long pour arrêter)", Toast.LENGTH_SHORT).show()
    }

    private fun stopRec() {
        try { recorder?.stop() } catch (_: Exception) { recUri?.let { contentResolver.delete(it, null, null) } }
        recorder?.release(); recorder = null
        recPfd?.close(); recPfd = null
        display?.resize(w, h, dpi)
        display?.surface = reader?.surface
        if (::bubble.isInitialized) { setBubbleColor("#E61B2A4A"); flash() }
        Toast.makeText(this, "Vidéo enregistrée dans Movies/Vigilis", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        if (recorder != null) stopRec()
        running = false
        if (::bubble.isInitialized) try { wm.removeView(bubble) } catch (_: Exception) {}
        display?.release(); reader?.close(); projection?.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bubble", "Pastille", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, "bubble").setSmallIcon(R.drawable.ic_rec)
            .setContentTitle("Pastille Vigilis active")
            .setContentText("Toucher : capture · Appui long : enregistrer l'écran")
            .setOngoing(true).addAction(0, "Fermer la pastille", stop).build()
    }
}

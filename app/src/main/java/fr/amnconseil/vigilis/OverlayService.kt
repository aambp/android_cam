package fr.amnconseil.vigilis

import android.Manifest
import android.animation.ValueAnimator
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.*
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pastille flottante.
 * Toucher : capture instantanée (ou arrêt / reprise de l'enregistrement écran).
 * Maintenir : palette (glisser le doigt sur un choix puis relâcher).
 * Glisser : déplacer ; lâcher à moitié hors de l'écran : ranger (si la languette est activée).
 */
class OverlayService : LifecycleService() {
    companion object {
        const val EXTRA_CODE = "code"; const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"; const val ACTION_STOP_REC = "stoprec"; const val ACTION_CAM = "cam"
        const val ACTION_PROJECTION = "projection"; const val ACTION_PROJECTION_DENIED = "projection_denied"
        // ajout aam 
        const val ACTION_RELEASE = "release"
        internal val NAVY = Color.parseColor("#E615254A")
        internal val TEAL = Color.parseColor("#2AA39C")
        internal val RED = Color.parseColor("#E53935")
        internal val PILL = Color.parseColor("#F215254A")
        internal val PILL_HOVER = Color.parseColor("#FF22407F")
    }

    internal class PItem(val icon: Int, val label: String, val action: () -> Unit)

    internal lateinit var wm: WindowManager

    internal lateinit var bubble: FrameLayout

    internal lateinit var icon: ImageView

    internal lateinit var label: TextView

    internal lateinit var bubbleBg: GradientDrawable

    internal lateinit var lp: WindowManager.LayoutParams

    internal var palette: View? = null

    internal var paletteRows = listOf<Pair<View, PItem>>()

    internal var hovered: Pair<View, PItem>? = null

    internal var preview: View? = null

    internal var handle: View? = null

    internal var parked = false

    internal var shownAt = 0L

    internal var longBar: View? = null

    internal var longShots: MutableList<Bitmap>? = null

    internal var longCount: TextView? = null

    internal var camWin: View? = null

    internal var camPreview: Preview? = null

    internal var projection: MediaProjection? = null

    internal var display: VirtualDisplay? = null

    internal var reader: ImageReader? = null

    internal var encoder: ScreenEncoder? = null

    internal var recPfd: ParcelFileDescriptor? = null

    internal var recUri: Uri? = null

    internal var w = 0; internal var h = 0; internal var dpi = 0

    internal var micAllowed = false

    internal var internalAllowed = false

    internal var camAllowed = false

    internal val main = Handler(Looper.getMainLooper())

    internal val bgThread = HandlerThread("vigilis-capture").apply { start() }

    internal val bg = Handler(bgThread.looper)

    internal var held: Image? = null

    internal var armed: ((Image?) -> Unit)? = null

    internal var capturing = false
    /** Détection de contenu protégé (FLAG_SECURE) sur les frames capturées. */
    @Volatile internal var secureBlocked = false
    internal var blackHits = 0
    internal var frameTick = 0
    internal var secureHint: TextView? = null
    internal var lastHintAt = 0L

    internal val size by lazy { dp(Prefs.bubbleSize) }

    internal fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    internal fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    internal val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> if (Prefs.chargerStart && !AppState.cam.value.recording) RecordingService.start(c)
                Intent.ACTION_POWER_DISCONNECTED -> if (Prefs.chargerStart && Prefs.chargerStop && AppState.cam.value.recording) RecordingService.stop(c)
            }
        }
    }

    internal var started = false

    internal var afterProjection: (() -> Unit)? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_STOP_REC -> { if (encoder != null) stopRec(); return START_NOT_STICKY }
            ACTION_CAM -> { if (!AppState.cam.value.recording) RecordingService.start(this); return START_NOT_STICKY }
            ACTION_PROJECTION -> { if (started) attachProjection(intent); return START_NOT_STICKY }
            ACTION_PROJECTION_DENIED -> { afterProjection = null; return START_NOT_STICKY }
            ACTION_RELEASE -> { releaseProjection(); return START_NOT_STICKY }
        }
        if (started) return START_NOT_STICKY
        if (!android.provider.Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (!startFg(false)) { stopSelf(); return START_NOT_STICKY }
        started = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        readMetrics()
        showBubble()
        if (Prefs.edgeHandle && Prefs.parkOnStart && !Prefs.alwaysFull) park(silent = true)
        AppState.overlay.value = OverlayState(active = true)
        ContextCompat.registerReceiver(this, powerReceiver,
            IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) },
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return START_NOT_STICKY
    }

    /** Service au premier plan : « usage spécial » tant qu'il n'y a pas de capture, puis projection d'écran (+ micro/caméra). */
    internal fun startFg(proj: Boolean): Boolean {
        val type = if (proj) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                (if (micAllowed || internalAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                (if (camAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        } else if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return try { ServiceCompat.startForeground(this, 2, notification(), type); true } catch (e: Exception) { false }
    }

    /** Lance l'autorisation Android de capture si besoin (une fois par session), puis exécute l'action. */
    internal fun withProjection(action: () -> Unit) {
        if (projection != null) { action(); return }
        afterProjection = action
        hidePalette()
        try {
            startActivity(Intent(this, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { afterProjection = null; toast("Ouvrez Vigilis pour autoriser la capture") }
    }

    internal fun attachProjection(intent: Intent) {
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
        if (data == null || projection != null) return
        val audioPerm = granted(Manifest.permission.RECORD_AUDIO)
        micAllowed = Prefs.screenMic && audioPerm
        internalAllowed = Prefs.internalAudio && audioPerm
        camAllowed = Prefs.camOverlay && granted(Manifest.permission.CAMERA)
        if (!startFg(true)) { toast("Capture refusée par Android"); afterProjection = null; return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = try { mpm.getMediaProjection(intent.getIntExtra(EXTRA_CODE, 0), data) } catch (e: Exception) { null }
        if (projection == null) { startFg(false); afterProjection = null; toast("Capture indisponible"); return }
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { detachProjection() } }
        }, main)
     /*   readMetrics()
        reader = newReader()
        display = projection!!.createVirtualDisplay("vigilis", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, if (Prefs.stealth) null else reader!!.surface, null, main)
        val next = afterProjection; afterProjection = null
        // laisse disparaître la fenêtre d'autorisation avant d'agir
        if (next != null) main.postDelayed({ next() }, 550)
    }*/
    // aam 
    readMetrics()
        reader = newReader()
        val surf = if (Prefs.stealth) null else reader!!.surface
        var flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
        if (Prefs.secureDisplay) flags = flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE
        display = try {
            projection!!.createVirtualDisplay("vigilis", w, h, dpi, flags, surf, null, main)
        } catch (e: Exception) {
            if (flags != DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) {
                toast("Affichage sécurisé refusé, repli standard")
                runCatching {
                    projection!!.createVirtualDisplay("vigilis", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, main)
                }.getOrNull()
            } else null
        }
        if (display == null) {
            try { projection?.stop() } catch (_: Exception) {}
            projection = null
            reader?.close(); reader = null
            startFg(false); afterProjection = null
            toast("Capture indisponible")
            return
        }
        val next = afterProjection; afterProjection = null

    /** Discrétion maximale : libère complètement la capture (l'autorisation sera redemandée). */
    internal fun releaseProjection() {
        val p = projection ?: return
        detachProjection()
        try { p.stop() } catch (_: Exception) {}
    }
/*
    /** Fin de la capture (arrêt depuis la barre système…) : la pastille reste, l'autorisation sera redemandée. */
    internal fun detachProjection() {
        if (encoder != null) stopRec()
        display?.release(); display = null
        val r = reader; reader = null
        bg.post { held?.close(); held = null; r?.close() }
        projection = null
        if (started) startFg(false)
    }
    */
    //aam
    internal fun detachProjection() {
        if (encoder != null) stopRec()
        display?.release(); display = null
        val r = reader; reader = null
        bg.post { held?.close(); held = null; r?.close() }
        projection = null
        hideSecureHint(); secureBlocked = false; blackHits = 0
        if (started) startFg(false)
    }

    internal val timer = object : Runnable {
        override fun run() {
            val st = AppState.overlay.value
            if (!st.screenRec) return
            label.text = if (st.paused) "II" else fmtDuration(st.elapsed(System.currentTimeMillis()))
            main.postDelayed(this, 1000)
        }
    }

    internal val fade = Runnable {
        if (!::bubble.isInitialized || capturing || palette != null || parked) return@Runnable
        val st = AppState.overlay.value
        if (st.screenRec || st.countdown > 0 || longShots != null || preview != null) return@Runnable
        if (Prefs.edgeHandle && Prefs.autoPark && !Prefs.alwaysFull) park(silent = true)
        else if (Prefs.bubbleFade) bubble.animate().alpha(0.45f).setDuration(400).start()
    }

    internal var previewKey: String? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (encoder != null || display == null) return
        readMetrics()
        val old = reader
        val nr = newReader()
        reader = nr
       // display?.resize(w, h, dpi)
        //Aam
        runCatching { display?.resize(w, h, dpi) }
        idleSurface()
        bg.post { held?.close(); held = null; old?.close() }
        if (::bubble.isInitialized && !parked) snapToEdge()
        if (parked) { parked = false; park(silent = true) }
    }

    internal fun toast(m: String) { main.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }
    //aam
    internal fun openSecureSettings() = Root.open(this)
    override fun onDestroy() {
        if (encoder != null) stopRec()
        if (longShots != null) { longShots = null; longBar?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} } }
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        if (::wm.isInitialized) {
            hidePalette(); removePreview(); hideCamWin();hideSecureHint()
            handle?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
            if (::bubble.isInitialized) try { wm.removeViewImmediate(bubble) } catch (_: Exception) {}
        }
        display?.release(); display = null
        val r = reader; reader = null
        bg.post { held?.close(); held = null; r?.close(); bgThread.quitSafely() }
        projection?.stop(); projection = null
        AppState.overlay.value = OverlayState()
        super.onDestroy()
    }

    internal fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(2, notification())
    }

    internal fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bubble", "Pastille", NotificationManager.IMPORTANCE_LOW))
        fun pi(a: String, rc: Int) = PendingIntent.getService(this, rc,
            Intent(this, OverlayService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        val st = AppState.overlay.value
        val b = NotificationCompat.Builder(this, "bubble").setSmallIcon(R.drawable.ic_rec).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        if (encoder != null) b.setContentTitle(if (st.paused) "Enregistrement de l'écran en pause" else "Enregistrement de l'écran")
            .setUsesChronometer(!st.paused).setWhen(st.startedAt).addAction(0, "Arrêter", pi(ACTION_STOP_REC, 3))
        else b.setContentTitle("Pastille Vigilis active").setContentText("Toucher : capture · Maintenir : palette")
        return b.addAction(0, "Fermer la pastille", pi(ACTION_STOP, 4)).build()
    }
}

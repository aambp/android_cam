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
        private val NAVY = Color.parseColor("#E615254A")
        private val TEAL = Color.parseColor("#2AA39C")
        private val RED = Color.parseColor("#E53935")
        private val PILL = Color.parseColor("#F215254A")
        private val PILL_HOVER = Color.parseColor("#FF22407F")
    }

    private class PItem(val icon: Int, val label: String, val action: () -> Unit)

    private lateinit var wm: WindowManager
    private lateinit var bubble: FrameLayout
    private lateinit var icon: ImageView
    private lateinit var label: TextView
    private lateinit var bubbleBg: GradientDrawable
    private lateinit var lp: WindowManager.LayoutParams
    private var palette: View? = null
    private var paletteRows = listOf<Pair<View, PItem>>()
    private var hovered: Pair<View, PItem>? = null
    private var preview: View? = null
    private var handle: View? = null
    private var parked = false
    private var shownAt = 0L
    private var longBar: View? = null
    private var longShots: MutableList<Bitmap>? = null
    private var longCount: TextView? = null
    private var camWin: View? = null
    private var camPreview: Preview? = null

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var encoder: ScreenEncoder? = null
    private var recPfd: ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    private var w = 0; private var h = 0; private var dpi = 0
    private var micAllowed = false
    private var internalAllowed = false
    private var camAllowed = false

    private val main = Handler(Looper.getMainLooper())
    private val bgThread = HandlerThread("vigilis-capture").apply { start() }
    private val bg = Handler(bgThread.looper)
    private var held: Image? = null
    private var armed: ((Image?) -> Unit)? = null

    private var capturing = false
    private val size by lazy { dp(Prefs.bubbleSize) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> if (Prefs.chargerStart && !AppState.cam.value.recording) RecordingService.start(c)
                Intent.ACTION_POWER_DISCONNECTED -> if (Prefs.chargerStart && Prefs.chargerStop && AppState.cam.value.recording) RecordingService.stop(c)
            }
        }
    }

    private var started = false
    private var afterProjection: (() -> Unit)? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_STOP_REC -> { if (encoder != null) stopRec(); return START_NOT_STICKY }
            ACTION_CAM -> { if (!AppState.cam.value.recording) RecordingService.start(this); return START_NOT_STICKY }
            ACTION_PROJECTION -> { if (started) attachProjection(intent); return START_NOT_STICKY }
            ACTION_PROJECTION_DENIED -> { afterProjection = null; return START_NOT_STICKY }
        }
        if (started) return START_NOT_STICKY
        if (!android.provider.Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (!startFg(false)) { stopSelf(); return START_NOT_STICKY }
        started = true
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        readMetrics()
        showBubble()
        if (Prefs.edgeHandle && Prefs.parkOnStart) park(silent = true)
        AppState.overlay.value = OverlayState(active = true)
        ContextCompat.registerReceiver(this, powerReceiver,
            IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) },
            ContextCompat.RECEIVER_NOT_EXPORTED)
        return START_NOT_STICKY
    }

    /** Service au premier plan : « usage spécial » tant qu'il n'y a pas de capture, puis projection d'écran (+ micro/caméra). */
    private fun startFg(proj: Boolean): Boolean {
        val type = if (proj) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                (if (micAllowed || internalAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                (if (camAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        } else if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return try { ServiceCompat.startForeground(this, 2, notification(), type); true } catch (e: Exception) { false }
    }

    /** Lance l'autorisation Android de capture si besoin (une fois par session), puis exécute l'action. */
    private fun withProjection(action: () -> Unit) {
        if (projection != null) { action(); return }
        afterProjection = action
        hidePalette()
        try {
            startActivity(Intent(this, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { afterProjection = null; toast("Ouvrez Vigilis pour autoriser la capture") }
    }

    private fun attachProjection(intent: Intent) {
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
        readMetrics()
        reader = newReader()
        display = projection!!.createVirtualDisplay("vigilis", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, main)
        idleSurface()
        val next = afterProjection; afterProjection = null
        // laisse disparaître la fenêtre d'autorisation avant d'agir
        if (next != null) main.postDelayed({ next() }, 550)
    }

    /** Fin de la capture (arrêt depuis la barre système…) : la pastille reste, l'autorisation sera redemandée. */
    private fun detachProjection() {
        if (encoder != null) stopRec()
        display?.release(); display = null
        val r = reader; reader = null
        bg.post { held?.close(); held = null; r?.close() }
        projection = null
        if (started) startFg(false)
    }

    // ================= Capture d'image =================

    private fun readMetrics() {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        w = m.widthPixels; h = m.heightPixels; dpi = m.densityDpi
    }

    private fun newReader(): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r -> onFrame(r) }, bg)
        }

    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        held?.close(); held = img
        val cb = armed
        if (cb != null) { armed = null; held = null; cb(img) }
    }

    /** Mode discret : hors capture, l'écran n'est pas diffusé (les applis ne voient pas d'enregistrement). */
    private fun idleSurface() {
        if (encoder == null) display?.surface = if (Prefs.stealth) null else reader?.surface
    }

    /** Masque les vues, attend que l'écran sans elles soit composé, puis rend un Bitmap (thread bg). */
    private fun grab(hide: List<View?>, done0: (Bitmap?) -> Unit) {
        val stealth = Prefs.stealth && encoder == null
        val done: (Bitmap?) -> Unit = { b -> if (stealth) main.post { idleSurface() }; done0(b) }
        if (stealth) { bg.post { held?.close(); held = null }; display?.surface = reader?.surface }
        val wait = if (stealth) 350L else 60L
        hide.forEach { it?.alpha = 0f }
        val ch = Choreographer.getInstance()
        ch.postFrameCallback { ch.postFrameCallback {
            bg.post {
                val cb: (Image?) -> Unit = { img -> done(img?.let { toBitmap(it) }) }
                armed = cb
                bg.postDelayed({
                    if (armed === cb) { armed = null; val i = held; held = null; cb(i) }
                }, wait)
            }
        } }
    }

    private fun toBitmap(img: Image): Bitmap? = try {
        val p = img.planes[0]
        val rowPx = p.rowStride / p.pixelStride
        val full = Bitmap.createBitmap(rowPx, img.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(p.buffer)
        if (rowPx != img.width) Bitmap.createBitmap(full, 0, 0, img.width, img.height).also { full.recycle() } else full
    } catch (e: Exception) { null } finally { img.close() }

    private fun screenshot() {
        if (projection == null) { withProjection { screenshot() }; return }
        if (capturing || reader == null || longShots != null) return
        if (encoder != null) { toast("Capture impossible pendant l'enregistrement de l'écran"); return }
        capturing = true
        Haptics.tick(this)
        hidePalette(); removePreview()
        grab(listOf(bubble, camWin)) { bmp ->
            main.post { restoreViews(); if (bmp != null) pulse() }
            if (bmp == null) { toast("Capture indisponible, réessayez"); return@grab }
            deliver(bmp)
        }
    }

    private fun restoreViews() {
        bubble.alpha = 1f; camWin?.alpha = 1f; longBar?.alpha = 1f
        capturing = false; scheduleFade()
    }

    /** Thread bg : aperçu en attente (rien n'est enregistré tant que l'aperçu est affiché), ou enregistrement direct. */
    private fun deliver(bmp: Bitmap) {
        if (!Prefs.preview) { if (Media.saveImage(this, bmp) == null) toast("Échec de l'enregistrement"); return }
        val key = PendingStore.put(bmp)
        main.post { showPreview(bmp, key) }
    }

    private fun commitPending(key: String) {
        val b = PendingStore.take(key) ?: return
        bg.post { if (Media.saveImage(this, b) == null) toast("Échec de l'enregistrement") }
    }

    private fun saveImage(bmp: Bitmap): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Vigilis_${stamp()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vigilis")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        return try {
            contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) { contentResolver.delete(uri, null, null); null }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.FRANCE).format(Date())

    // ================= Capture longue =================

    private fun startLong() {
        if (projection == null) { withProjection { startLong() }; return }
        if (encoder != null || longShots != null) return
        hidePalette(); removePreview()
        longShots = mutableListOf()
        bubble.visibility = View.INVISIBLE
        showLongBar()
        addLong()
    }

    private fun addLong() {
        if (capturing) return
        capturing = true; Haptics.tick(this)
        grab(listOf(longBar, camWin)) { bmp ->
            main.post {
                if (bmp != null) longShots?.add(bmp)
                restoreViews()
                updateLongBar()
                if (bmp == null) toast("Image ignorée, réessayez")
            }
        }
    }

    private fun finishLong(cancel: Boolean) {
        val shots = longShots ?: return
        longShots = null
        longBar?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; longBar = null
        bubble.visibility = View.VISIBLE; scheduleFade()
        if (cancel || shots.isEmpty()) { toast("Capture longue annulée"); return }
        toast("Assemblage…")
        bg.post {
            val out = try { Stitcher.stitch(shots) } catch (e: Throwable) { null }
            if (out == null) toast("Échec de l'assemblage") else { main.post { pulse() }; deliver(out) }
        }
    }

    private fun showLongBar() {
        fun btn(text: String, color: Int, onClick: () -> Unit) = TextView(this).apply {
            this.text = text; setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(color) }
            setOnClickListener { onClick() }
        }
        val count = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(8), 0, dp(8), 0) }
        longCount = count
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply { cornerRadius = dp(30).toFloat(); setColor(PILL) }
            elevation = dp(8).toFloat()
            addView(btn("✕", Color.parseColor("#33FFFFFF")) { finishLong(true) })
            addView(count)
            addView(btn("＋ Ajouter", Color.parseColor("#22407F")) { addLong() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(btn("✓ Terminer", TEAL) { finishLong(false) })
        }
        val l = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(90)
        }
        wm.addView(row, l); longBar = row
        toast("Faites défiler un peu, puis « Ajouter ». Répétez, puis « Terminer ».")
    }

    private fun updateLongBar() { longCount?.text = "${longShots?.size ?: 0} img" }

    // ================= Enregistrement écran =================

    private fun startRecWithCountdown() {
        hidePalette()
        if (projection == null) { withProjection { startRecWithCountdown() }; return }
        if (encoder != null || AppState.overlay.value.countdown > 0) return
        if (!Prefs.countdown) { startRec(); return }
        var n = 3
        wake(); bubbleBg.setColor(TEAL); icon.visibility = View.GONE; label.visibility = View.VISIBLE
        val tick = object : Runnable {
            override fun run() {
                if (n == 0) { AppState.overlay.value = AppState.overlay.value.copy(countdown = 0); startRec(); return }
                label.text = n.toString(); pulse(); Haptics.tick(this@OverlayService)
                AppState.overlay.value = AppState.overlay.value.copy(countdown = n)
                n--; main.postDelayed(this, 1000)
            }
        }
        tick.run()
    }

    private fun startRec() {
        try {
            val scale = Prefs.screenScale
            val rw = (w * scale / 100) / 16 * 16
            val rh = (h * scale / 100) / 16 * 16
            val fps = Prefs.screenFps
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "Vigilis_ecran_${stamp()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Vigilis")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            recUri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException()
            recPfd = contentResolver.openFileDescriptor(recUri!!, "rw")
            val bitrate = (rw.toLong() * rh * fps / 8).coerceIn(2_000_000, 20_000_000).toInt()
            val enc = ScreenEncoder(rw, rh, fps, bitrate, recPfd!!.fileDescriptor, projection, internalAllowed, micAllowed)
            enc.start()
            encoder = enc
            display?.resize(rw, rh, dpi)
            display?.surface = enc.surface
            if ((internalAllowed || micAllowed) && !enc.hasAudio) toast("Son indisponible : vidéo sans audio")
        } catch (e: Exception) {
            encoder = null
            recPfd?.close(); recPfd = null
            recUri?.let { contentResolver.delete(it, null, null) }; recUri = null
            display?.resize(w, h, dpi); idleSurface()
            setIdleLook(); toast("Impossible d'enregistrer l'écran"); return
        }
        AppState.overlay.value = OverlayState(active = true, screenRec = true, startedAt = System.currentTimeMillis())
        bubbleBg.setColor(RED); icon.visibility = View.GONE; label.visibility = View.VISIBLE
        label.text = "00:00"
        Haptics.tick(this, true); pulse(); wake()
        if (camAllowed) showCamWin()
        main.post(timer)
        updateNotification()
    }

    private val timer = object : Runnable {
        override fun run() {
            val st = AppState.overlay.value
            if (!st.screenRec) return
            label.text = if (st.paused) "II" else fmtDuration(st.elapsed(System.currentTimeMillis()))
            main.postDelayed(this, 1000)
        }
    }

    private fun togglePause() {
        val enc = encoder ?: return
        val st = AppState.overlay.value
        val now = System.currentTimeMillis()
        if (st.paused) {
            enc.resume()
            AppState.overlay.value = st.copy(paused = false, startedAt = st.startedAt + (now - st.pausedAt))
            bubbleBg.setColor(RED)
        } else {
            enc.pause()
            AppState.overlay.value = st.copy(paused = true, pausedAt = now)
            bubbleBg.setColor(TEAL)
        }
        Haptics.tick(this); pulse(); main.removeCallbacks(timer); main.post(timer); updateNotification()
    }

    private fun stopRec() {
        hidePalette()
        main.removeCallbacks(timer)
        val enc = encoder ?: return
        encoder = null
        display?.resize(w, h, dpi)
        idleSurface()
        hideCamWin()
        AppState.overlay.value = OverlayState(active = true)
        setIdleLook(); Haptics.tick(this, true); pulse(); scheduleFade()
        updateNotification()
        val pfd = recPfd; val uri = recUri
        recPfd = null; recUri = null
        Thread {
            val ok = enc.stop()
            try { pfd?.close() } catch (_: Exception) {}
            uri?.let { u ->
                if (ok) contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                else contentResolver.delete(u, null, null)
            }
            AppState.notifyMedia()
            toast(if (ok) "Vidéo de l'écran enregistrée" else "Enregistrement trop court")
        }.start()
    }

    // ================= Vignette caméra =================

    private fun showCamWin() {
        if (camWin != null) return
        val s = dp(118)
        val pv = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        val frame = FrameLayout(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
            outlineProvider = ViewOutlineProvider.BACKGROUND; clipToOutline = true
            elevation = dp(6).toFloat()
            addView(pv, FrameLayout.LayoutParams(-1, -1))
            addView(View(context).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(3), TEAL); setColor(Color.TRANSPARENT) }
            }, FrameLayout.LayoutParams(-1, -1))
        }
        val clp = WindowManager.LayoutParams(s, s, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = dp(16); y = dp(140)
        }
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        frame.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = clp.x; sy = clp.y; tx = e.rawX; ty = e.rawY }
                MotionEvent.ACTION_MOVE -> { clp.x = sx + (e.rawX - tx).toInt(); clp.y = sy + (e.rawY - ty).toInt(); wm.updateViewLayout(frame, clp) }
            }
            true
        }
        wm.addView(frame, clp); camWin = frame
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try {
                val prev = Preview.Builder().build().also { it.setSurfaceProvider(pv.surfaceProvider) }
                f.get().bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, prev)
                camPreview = prev
            } catch (e: Exception) { toast("Caméra frontale indisponible"); hideCamWin() }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun hideCamWin() {
        camPreview?.let { p -> try { ProcessCameraProvider.getInstance(this).get().unbind(p) } catch (_: Exception) {} }
        camPreview = null
        camWin?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; camWin = null
    }

    // ================= Pastille =================

    private fun setIdleLook() {
        bubbleBg.setColor(NAVY); icon.visibility = View.VISIBLE; label.visibility = View.GONE
    }

    private val fade = Runnable {
        if (!::bubble.isInitialized || capturing || palette != null || parked) return@Runnable
        val st = AppState.overlay.value
        if (st.screenRec || st.countdown > 0 || longShots != null || preview != null) return@Runnable
        if (Prefs.edgeHandle && Prefs.autoPark) park(silent = true)
        else if (Prefs.bubbleFade) bubble.animate().alpha(0.45f).setDuration(400).start()
    }
    private fun scheduleFade() {
        main.removeCallbacks(fade)
        if (Prefs.bubbleFade || (Prefs.edgeHandle && Prefs.autoPark)) main.postDelayed(fade, if (Prefs.autoPark) 5000 else 3000)
    }
    private fun wake() { main.removeCallbacks(fade); if (!capturing) { bubble.animate().cancel(); bubble.alpha = 1f } }

    private fun showBubble() {
        bubbleBg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(NAVY); setStroke(dp(2), TEAL) }
        icon = ImageView(this).apply { setImageResource(R.drawable.ic_bubble) }
        label = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; visibility = View.GONE
        }
        bubble = FrameLayout(this).apply {
            background = bubbleBg; elevation = dp(6).toFloat()
            val pad = size / 5
            addView(icon, FrameLayout.LayoutParams(size - 2 * pad, size - 2 * pad, Gravity.CENTER))
            addView(label, FrameLayout.LayoutParams(-1, -1))
        }
        lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = if (Prefs.edgeLeft) w - size - dp(4) else dp(4); y = h / 2 - size / 2 }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        var dragging = false; var longFired = false; var wakeOnly = false
        val longPress = Runnable { longFired = true; showPalette() }

        bubble.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeOnly = bubble.alpha < 0.9f || System.currentTimeMillis() - shownAt < 600
                    wake()
                    sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY; dragging = false; longFired = false
                    main.postDelayed(longPress, 320)
                    bubble.animate().scaleX(0.88f).scaleY(0.88f).setDuration(70).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longFired) hover(e.rawX, e.rawY)
                    else {
                        if (!dragging && hypot(e.rawX - tx, e.rawY - ty) > slop) {
                            dragging = true; main.removeCallbacks(longPress); hidePalette()
                        }
                        if (dragging) {
                            lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                            wm.updateViewLayout(bubble, lp)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    bubble.animate().scaleX(1f).scaleY(1f).setDuration(90).start()
                    if (!capturing) scheduleFade()
                    if (e.actionMasked == MotionEvent.ACTION_CANCEL) return@setOnTouchListener true
                    when {
                        longFired -> hovered?.let { (_, item) -> hidePalette(); item.action() }
                        dragging -> {
                            val off = lp.x < -size / 2 || lp.x > w - size / 2
                            if (off && Prefs.edgeHandle && encoder == null) park() else snapToEdge()
                        }
                        wakeOnly -> { pulse(); Haptics.tick(this) }
                        else -> onTap()
                    }
                }
            }
            true
        }
        wm.addView(bubble, lp)
        bubble.scaleX = 0f; bubble.scaleY = 0f
        bubble.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator()).setDuration(250).start()
        scheduleFade()
    }

    private fun onTap() {
        val st = AppState.overlay.value
        when {
            palette != null -> hidePalette()
            st.countdown > 0 -> {}
            encoder != null && st.paused -> togglePause()
            encoder != null -> stopRec()
            else -> screenshot()
        }
    }

    private fun snapToEdge() {
        readMetrics()
        val target = if (lp.x + size / 2 < w / 2) dp(4) else w - size - dp(4)
        lp.y = lp.y.coerceIn(0, h - size)
        ValueAnimator.ofInt(lp.x, target).apply {
            duration = 180
            addUpdateListener { lp.x = it.animatedValue as Int; try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {} }
        }.start()
    }

    private fun pulse() {
        bubble.animate().scaleX(1.25f).scaleY(1.25f).setDuration(90).withEndAction {
            bubble.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
        }.start()
    }

    // ================= Languette (pastille rangée) =================

    private fun park(silent: Boolean = false) {
        if (parked) return
        hidePalette()
        parked = true
        val left = Prefs.edgeLeft
        bubble.visibility = View.GONE
        val hw = dp(24); val hh = dp(180)
        val bar = View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(3).toFloat()
                setColor(if (Prefs.handleVisible) Color.parseColor("#802AA39C") else Color.TRANSPARENT)
            }
        }
        val frame = FrameLayout(this).apply {
            addView(bar, FrameLayout.LayoutParams(dp(5), dp(100), Gravity.CENTER_VERTICAL or (if (left) Gravity.START else Gravity.END)))
        }
        val hlp = WindowManager.LayoutParams(hw, hh, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END); x = 0
            y = (lp.y + size / 2 - hh / 2).coerceIn(0, (h - hh).coerceAtLeast(0))
        }
        var tx = 0f; var dragging = false
        frame.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { tx = e.rawX; dragging = false }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && abs(e.rawX - tx) > dp(12)) { dragging = true; showBubbleAt(e.rawY) }
                    if (dragging) {
                        lp.x = (e.rawX - size / 2).toInt(); lp.y = (e.rawY - size / 2).toInt()
                        try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    removeHandle()
                    if (dragging) flyToSide(!Prefs.edgeLeft) else unpark()
                    scheduleFade()
                }
            }
            true
        }
        wm.addView(frame, hlp); handle = frame
        frame.post { frame.systemGestureExclusionRects = listOf(Rect(0, 0, frame.width, frame.height)) }
        if (!silent) { Haptics.tick(this); toast("Pastille rangée : glissez depuis le bord pour la rappeler") }
    }

    private fun removeHandle() { handle?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; handle = null }

    /** Fait apparaître la pastille sous le doigt (glissé depuis la languette). */
    private fun showBubbleAt(rawY: Float) {
        parked = false
        readMetrics()
        lp.y = (rawY - size / 2).toInt().coerceIn(0, h - size)
        lp.x = if (Prefs.edgeLeft) dp(4) else w - size - dp(4)
        bubble.alpha = 1f; bubble.visibility = View.VISIBLE
        try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {}
        shownAt = System.currentTimeMillis()
        wake(); Haptics.tick(this)
    }

    /** Envoie la pastille sur un bord (droite = true), à la hauteur actuelle. */
    private fun flyToSide(right: Boolean) {
        readMetrics()
        val target = if (right) w - size - dp(4) else dp(4)
        lp.y = lp.y.coerceIn(0, h - size)
        ValueAnimator.ofInt(lp.x, target).apply {
            duration = 220
            addUpdateListener { lp.x = it.animatedValue as Int; try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {} }
        }.start()
    }

    private fun unpark() {
        if (!parked) return
        parked = false
        removeHandle()
        readMetrics()
        lp.x = if (Prefs.edgeLeft) w - size - dp(4) else dp(4)
        lp.y = lp.y.coerceIn(0, h - size)
        bubble.alpha = 1f; bubble.visibility = View.VISIBLE
        try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {}
        bubble.translationX = (if (Prefs.edgeLeft) size else -size).toFloat()
        bubble.animate().translationX(0f).setDuration(160).start()
        shownAt = System.currentTimeMillis()
        wake(); Haptics.tick(this); scheduleFade()
    }

    // ================= Palette =================

    private fun showPalette() {
        if (palette != null) return
        Haptics.tick(this, true)
        val rec = encoder != null
        val paused = AppState.overlay.value.paused
        val camRec = AppState.cam.value.recording
        val items = mutableListOf<PItem>()
        if (!rec) items += PItem(R.drawable.ic_shot, "Capture") { screenshot() }
        if (!rec && Prefs.longShot) items += PItem(R.drawable.ic_long, "Capture longue") { startLong() }
        if (rec) items += PItem(if (paused) R.drawable.ic_screen else R.drawable.ic_pause, if (paused) "Reprendre" else "Pause") { togglePause() }
        items += PItem(if (rec) R.drawable.ic_stop else R.drawable.ic_screen, if (rec) "Arrêter l'écran" else "Enregistrer l'écran") {
            if (encoder != null) stopRec() else startRecWithCountdown()
        }
        items += PItem(if (camRec) R.drawable.ic_stop else R.drawable.ic_cam, if (camRec) "Arrêter la caméra" else "Filmer (caméra)") {
            if (AppState.cam.value.recording) RecordingService.stop(this) else RecordingService.start(this)
        }
        if (!rec && Prefs.edgeHandle) items += PItem(R.drawable.ic_park, "Ranger la pastille") { park() }
        items += PItem(R.drawable.ic_close, "Fermer la pastille") { stopSelf() }

        val left = lp.x + size / 2 < w / 2
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4)) }
        val rows = items.map { item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(16), dp(10))
                background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(PILL) }
                elevation = dp(4).toFloat()
                addView(ImageView(context).apply { setImageResource(item.icon) }, LinearLayout.LayoutParams(dp(22), dp(22)))
                addView(TextView(context).apply {
                    text = item.label; setTextColor(Color.WHITE); textSize = 15f; setPadding(dp(10), 0, 0, 0)
                })
                setOnClickListener { hidePalette(); item.action() }
            }
            col.addView(row, LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(4); bottomMargin = dp(4); gravity = if (left) Gravity.START else Gravity.END
            })
            row to item
        }
        val root = FrameLayout(this).apply {
            addView(col)
            setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) hidePalette(); false }
        }
        val estH = items.size * dp(52)
        val plp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END)
            x = if (left) lp.x + size + dp(6) else w - lp.x + dp(6)
            y = (lp.y + size / 2 - estH / 2).coerceIn(0, (h - estH).coerceAtLeast(0))
        }
        wm.addView(root, plp)
        palette = root; paletteRows = rows; hovered = null
        col.alpha = 0f; col.translationX = (if (left) -dp(16) else dp(16)).toFloat()
        col.animate().alpha(1f).translationX(0f).setDuration(140).start()
    }

    private fun hover(x: Float, y: Float) {
        val loc = IntArray(2)
        val hit = paletteRows.firstOrNull { (v, _) ->
            v.getLocationOnScreen(loc)
            x >= loc[0] && x <= loc[0] + v.width && y >= loc[1] && y <= loc[1] + v.height
        }
        if (hit?.first != hovered?.first) {
            hovered?.first?.let { (it.background as GradientDrawable).setColor(PILL) }
            hit?.first?.let { (it.background as GradientDrawable).setColor(PILL_HOVER); Haptics.tick(this) }
            hovered = hit
        }
    }

    private fun hidePalette() {
        palette?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
        palette = null; paletteRows = emptyList(); hovered = null
    }

    // ================= Aperçu =================

    private var previewKey: String? = null

    private fun showPreview(bmp: Bitmap, key: String) {
        removePreview()
        previewKey = key
        val pw = dp(84); val ph = (pw * bmp.height / bmp.width.toFloat()).toInt().coerceIn(dp(60), dp(180))
        val img = ImageView(this).apply {
            setImageBitmap(bmp); scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.BLACK); setStroke(dp(2), Color.WHITE) }
            outlineProvider = ViewOutlineProvider.BACKGROUND; clipToOutline = true
            elevation = dp(8).toFloat()
            setOnClickListener { previewKey = null; removePreview(); edit(key) }
            setOnLongClickListener {
                previewKey = null; removePreview()
                val b = PendingStore.take(key)
                if (b != null) bg.post { Media.saveImage(this@OverlayService, b)?.let { u -> main.post { share(u) } } }
                true
            }
        }
        val plp = WindowManager.LayoutParams(pw, ph, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            val bubbleLeft = lp.x + size / 2 < w / 2
            gravity = Gravity.BOTTOM or (if (bubbleLeft) Gravity.END else Gravity.START); x = dp(16); y = dp(96)
        }
        wm.addView(img, plp); preview = img
        img.translationX = (if (lp.x + size / 2 < w / 2) pw else -pw).toFloat(); img.animate().translationX(0f).setDuration(180).start()
        main.postDelayed({ if (preview === img) removePreview() }, 4000)
    }

    /** Retire l'aperçu ; une capture non touchée est enregistrée telle quelle. */
    private fun removePreview() {
        preview?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; preview = null
        previewKey?.let { previewKey = null; commitPending(it) }
    }

    private fun edit(key: String) {
        if (!Prefs.editor) { commitPending(key); return }
        try {
            startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_PENDING, key)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { commitPending(key); toast("Éditeur indisponible : capture enregistrée") }
    }

    private fun share(uri: Uri) {
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    // ================= Divers =================

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (encoder != null || display == null) return
        readMetrics()
        val old = reader
        val nr = newReader()
        reader = nr
        display?.resize(w, h, dpi)
        idleSurface()
        bg.post { held?.close(); held = null; old?.close() }
        if (::bubble.isInitialized && !parked) snapToEdge()
        if (parked) { removeHandle(); parked = false; park(silent = true) }
    }

    private fun toast(m: String) { main.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() } }

    override fun onDestroy() {
        if (encoder != null) stopRec()
        if (longShots != null) { longShots = null; longBar?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} } }
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        if (::wm.isInitialized) {
            hidePalette(); removePreview(); hideCamWin()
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

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(2, notification())
    }

    private fun notification(): Notification {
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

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
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.*
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.hypot

/**
 * Pastille flottante.
 * Toucher : capture instantanée (ou arrêt de l'enregistrement écran en cours).
 * Maintenir : palette Capture / Écran / Caméra / Fermer (on peut glisser le doigt sur un choix puis relâcher).
 * Glisser : déplacer (aimantée au bord).
 */
class OverlayService : Service() {
    companion object {
        const val EXTRA_CODE = "code"; const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"; const val ACTION_STOP_REC = "stoprec"
        private val NAVY = Color.parseColor("#E615254A")
        private val ACCENT = Color.parseColor("#2AA39C")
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

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var recorder: MediaRecorder? = null
    private var recPfd: ParcelFileDescriptor? = null
    private var recUri: Uri? = null
    private var w = 0; private var h = 0; private var dpi = 0
    private var micAllowed = false

    private val main = Handler(Looper.getMainLooper())
    private val bgThread = HandlerThread("vigilis-capture").apply { start() }
    private val bg = Handler(bgThread.looper)
    // Accès uniquement depuis le thread bg
    private var held: Image? = null
    private var armed = false

    private var capturing = false
    private val size by lazy { dp(Prefs.bubbleSize) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_STOP_REC -> { if (recorder != null) stopRec(); return START_NOT_STICKY }
        }
        if (projection != null) return START_NOT_STICKY

        micAllowed = Prefs.screenMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            (if (micAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        try { ServiceCompat.startForeground(this, 2, notification(false), type) }
        catch (e: Exception) { stopSelf(); return START_NOT_STICKY }

        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        projection = try { mpm.getMediaProjection(intent!!.getIntExtra(EXTRA_CODE, 0), data) } catch (e: Exception) { null }
        if (projection == null) { stopSelf(); return START_NOT_STICKY }
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopSelf() } }
        }, main)

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        readMetrics()
        reader = newReader()
        display = projection!!.createVirtualDisplay("vigilis", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, main)
        showBubble()
        AppState.overlay.value = OverlayState(active = true)
        return START_NOT_STICKY
    }

    // ---------- Écran / capture ----------

    private fun readMetrics() {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        w = m.widthPixels; h = m.heightPixels; dpi = m.densityDpi
    }

    private fun newReader(): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r -> onFrame(r) }, bg)
        }

    /** Garde toujours la dernière image affichée ; si une capture est armée, l'utilise immédiatement. */
    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        held?.close(); held = img
        if (armed) { armed = false; val i = held!!; held = null; process(i) }
    }

    private fun screenshot() {
        if (capturing || reader == null) return
        if (recorder != null) { toast("Capture impossible pendant l'enregistrement de l'écran"); return }
        capturing = true
        Haptics.tick(this)
        hidePalette(); removePreview()
        bubble.alpha = 0f
        // Deux frames pour que l'écran sans pastille soit composé, puis on prend la prochaine image (ou la dernière).
        val ch = Choreographer.getInstance()
        ch.postFrameCallback { ch.postFrameCallback {
            bg.post {
                armed = true
                bg.postDelayed({
                    if (armed) {
                        armed = false
                        val i = held; held = null
                        if (i != null) process(i) else main.post { restoreBubble(); toast("Capture indisponible, réessayez") }
                    }
                }, 60)
            }
        } }
    }

    /** Thread bg. */
    private fun process(img: Image) {
        val bmp: Bitmap
        try {
            val p = img.planes[0]
            val rowPx = p.rowStride / p.pixelStride
            val iw = img.width; val ih = img.height
            val full = Bitmap.createBitmap(rowPx, ih, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(p.buffer)
            bmp = if (rowPx != iw) Bitmap.createBitmap(full, 0, 0, iw, ih).also { full.recycle() } else full
        } catch (e: Exception) {
            main.post { restoreBubble(); toast("Échec de la capture") }; return
        } finally { img.close() }
        main.post { restoreBubble(); pulse() }
        val uri = saveImage(bmp)
        AppState.notifyMedia()
        main.post { if (uri != null && Prefs.preview) showPreview(bmp, uri) else if (uri == null) toast("Échec de l'enregistrement") }
    }

    private fun restoreBubble() { bubble.alpha = 1f; capturing = false; scheduleFade() }

    private val fade = Runnable {
        if (::bubble.isInitialized && !capturing && palette == null && !AppState.overlay.value.screenRec)
            bubble.animate().alpha(0.45f).setDuration(400).start()
    }
    private fun scheduleFade() { main.removeCallbacks(fade); if (Prefs.bubbleFade) main.postDelayed(fade, 3000) }
    private fun wake() { main.removeCallbacks(fade); if (!capturing) { bubble.animate().cancel(); bubble.alpha = 1f } }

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

    // ---------- Enregistrement écran ----------

    private fun startRecWithCountdown() {
        hidePalette()
        if (recorder != null || AppState.overlay.value.countdown > 0) return
        if (!Prefs.countdown) { startRec(); return }
        var n = 3
        bubbleBg.setColor(ACCENT); icon.visibility = View.GONE; label.visibility = View.VISIBLE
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
            recPfd = contentResolver.openFileDescriptor(recUri!!, "w")
            val mr = MediaRecorder(this)
            if (micAllowed) mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (micAllowed) {
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mr.setAudioEncodingBitRate(128_000); mr.setAudioSamplingRate(44_100)
            }
            mr.setVideoSize(rw, rh); mr.setVideoFrameRate(fps)
            mr.setVideoEncodingBitRate((rw.toLong() * rh * fps / 8).coerceIn(2_000_000, 20_000_000).toInt())
            mr.setOutputFile(recPfd!!.fileDescriptor)
            mr.prepare()
            recorder = mr
            display?.resize(rw, rh, dpi)
            display?.surface = mr.surface
            mr.start()
        } catch (e: Exception) {
            recorder?.release(); recorder = null
            recPfd?.close(); recPfd = null
            recUri?.let { contentResolver.delete(it, null, null) }; recUri = null
            display?.resize(w, h, dpi); display?.surface = reader?.surface
            setIdleLook(); toast("Impossible d'enregistrer l'écran"); return
        }
        val now = System.currentTimeMillis()
        AppState.overlay.value = OverlayState(active = true, screenRec = true, startedAt = now)
        bubbleBg.setColor(RED); icon.visibility = View.GONE; label.visibility = View.VISIBLE
        label.text = "00:00"
        Haptics.tick(this, true); pulse()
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
        val mr = recorder ?: return
        val st = AppState.overlay.value
        val now = System.currentTimeMillis()
        try {
            if (st.paused) {
                mr.resume()
                AppState.overlay.value = st.copy(paused = false, startedAt = st.startedAt + (now - st.pausedAt))
                bubbleBg.setColor(RED)
            } else {
                mr.pause()
                AppState.overlay.value = st.copy(paused = true, pausedAt = now)
                bubbleBg.setColor(ACCENT)
            }
        } catch (e: Exception) { toast("Pause indisponible"); return }
        Haptics.tick(this); pulse(); main.removeCallbacks(timer); main.post(timer); updateNotification()
    }

    private fun stopRec() {
        hidePalette()
        main.removeCallbacks(timer)
        val mr = recorder ?: return
        recorder = null
        var ok = true
        try { mr.stop() } catch (e: Exception) { ok = false }
        mr.release()
        recPfd?.close(); recPfd = null
        recUri?.let { u ->
            if (ok) contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            else contentResolver.delete(u, null, null)
        }
        recUri = null
        display?.resize(w, h, dpi)
        display?.surface = reader?.surface
        AppState.overlay.value = OverlayState(active = true)
        AppState.notifyMedia()
        setIdleLook(); Haptics.tick(this, true); pulse(); scheduleFade()
        toast(if (ok) "Vidéo de l'écran enregistrée" else "Enregistrement trop court")
        updateNotification()
    }

    // ---------- Pastille ----------

    private fun setIdleLook() {
        bubbleBg.setColor(NAVY); icon.visibility = View.VISIBLE; label.visibility = View.GONE
    }

    private fun showBubble() {
        bubbleBg = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(NAVY); setStroke(dp(2), ACCENT) }
        icon = ImageView(this).apply { setImageResource(R.drawable.ic_bubble) }
        label = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; visibility = View.GONE
        }
        bubble = FrameLayout(this).apply {
            background = bubbleBg; elevation = dp(6).toFloat()
            val pad = size / 4
            addView(icon, FrameLayout.LayoutParams(size - 2 * pad, size - 2 * pad, Gravity.CENTER))
            addView(label, FrameLayout.LayoutParams(-1, -1))
        }
        lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = w - size - dp(4); y = h / 3 }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        var dragging = false; var longFired = false
        val longPress = Runnable { longFired = true; showPalette() }

        bubble.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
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
                        dragging -> snapToEdge()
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
        when {
            palette != null -> hidePalette()
            AppState.overlay.value.countdown > 0 -> {}
            recorder != null && AppState.overlay.value.paused -> togglePause()
            recorder != null -> stopRec()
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

    // ---------- Palette ----------

    private fun showPalette() {
        if (palette != null) return
        Haptics.tick(this, true)
        val rec = recorder != null
        val camRec = AppState.cam.value.recording
        val items = listOf(
            PItem(R.drawable.ic_shot, "Capture") { screenshot() },
            *(if (rec) arrayOf(PItem(if (AppState.overlay.value.paused) R.drawable.ic_screen else R.drawable.ic_pause,
                if (AppState.overlay.value.paused) "Reprendre" else "Pause") { togglePause() }) else emptyArray()),
            PItem(if (rec) R.drawable.ic_stop else R.drawable.ic_screen, if (rec) "Arrêter l'écran" else "Enregistrer l'écran") {
                if (recorder != null) stopRec() else startRecWithCountdown()
            },
            PItem(if (camRec) R.drawable.ic_stop else R.drawable.ic_cam, if (camRec) "Arrêter la caméra" else "Filmer (caméra)") {
                if (AppState.cam.value.recording) RecordingService.stop(this) else RecordingService.start(this)
            },
            PItem(R.drawable.ic_close, "Fermer la pastille") { stopSelf() }
        )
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
        val plp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END)
            x = if (left) lp.x + size + dp(6) else w - lp.x + dp(6)
            y = (lp.y - dp(70)).coerceIn(0, (h - dp(260)).coerceAtLeast(0))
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

    // ---------- Aperçu de capture ----------

    private fun showPreview(bmp: Bitmap, uri: Uri) {
        removePreview()
        val pw = dp(84); val ph = (pw * bmp.height / bmp.width.toFloat()).toInt().coerceAtMost(dp(180))
        val img = ImageView(this).apply {
            setImageBitmap(bmp); scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.BLACK); setStroke(dp(2), Color.WHITE) }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            elevation = dp(8).toFloat()
            setOnClickListener { removePreview(); open(uri, "image/png") }
            setOnLongClickListener { removePreview(); share(uri, "image/png"); true }
        }
        val plp = WindowManager.LayoutParams(pw, ph, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START; x = dp(16); y = dp(96)
        }
        wm.addView(img, plp); preview = img
        img.translationX = -pw.toFloat(); img.animate().translationX(0f).setDuration(180).start()
        main.postDelayed({ if (preview === img) removePreview() }, 3500)
    }

    private fun removePreview() { preview?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; preview = null }

    private fun open(uri: Uri, mime: String) = try {
        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) { toast("Aucune appli pour ouvrir l'image") }

    private fun share(uri: Uri, mime: String) = try {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}

    // ---------- Divers ----------

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (recorder != null || display == null) return
        readMetrics()
        val old = reader
        val nr = newReader()
        reader = nr
        display?.resize(w, h, dpi)
        display?.surface = nr.surface
        bg.post { held?.close(); held = null; old?.close() }
        if (::bubble.isInitialized) snapToEdge()
    }

    private fun toast(m: String) = main.post { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    override fun onDestroy() {
        if (recorder != null) stopRec()
        main.removeCallbacksAndMessages(null)
        hidePalette(); removePreview()
        if (::bubble.isInitialized) try { wm.removeViewImmediate(bubble) } catch (_: Exception) {}
        display?.release(); display = null
        val r = reader; reader = null
        bg.post { held?.close(); held = null; r?.close(); bgThread.quitSafely() }
        projection?.stop(); projection = null
        AppState.overlay.value = OverlayState()
        super.onDestroy()
    }

    private fun updateNotification() =
        getSystemService(NotificationManager::class.java).notify(2, notification(recorder != null))

    private fun notification(rec: Boolean): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bubble", "Pastille", NotificationManager.IMPORTANCE_LOW))
        fun pi(a: String, rc: Int) = PendingIntent.getService(this, rc,
            Intent(this, OverlayService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, "bubble").setSmallIcon(R.drawable.ic_rec).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        if (rec) b.setContentTitle(if (AppState.overlay.value.paused) "Enregistrement de l'écran en pause" else "Enregistrement de l'écran")
            .setUsesChronometer(!AppState.overlay.value.paused)
            .setWhen(AppState.overlay.value.startedAt).addAction(0, "Arrêter", pi(ACTION_STOP_REC, 3))
        else b.setContentTitle("Pastille Vigilis active")
            .setContentText("Toucher : capture · Maintenir : palette")
        return b.addAction(0, "Fermer la pastille", pi(ACTION_STOP, 4)).build()
    }
}

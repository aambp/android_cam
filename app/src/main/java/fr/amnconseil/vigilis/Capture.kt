package fr.amnconseil.vigilis

import fr.amnconseil.vigilis.OverlayService.Companion.NAVY
import fr.amnconseil.vigilis.OverlayService.Companion.TEAL
import fr.amnconseil.vigilis.OverlayService.Companion.RED
import fr.amnconseil.vigilis.OverlayService.Companion.PILL
import fr.amnconseil.vigilis.OverlayService.Companion.PILL_HOVER
import fr.amnconseil.vigilis.OverlayService.PItem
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

// Captures d'écran : prise instantanée, capture longue, aperçu flottant.

internal fun OverlayService.readMetrics() {
    val m = DisplayMetrics()
    @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
    w = m.widthPixels; h = m.heightPixels; dpi = m.densityDpi
}

internal fun OverlayService.newReader(): ImageReader =
    ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3).apply {
        setOnImageAvailableListener({ r -> onFrame(r) }, bg)
    }
/*
internal fun OverlayService.onFrame(r: ImageReader) {
    val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
    held?.close(); held = img
    val cb = armed
    if (cb != null) { armed = null; held = null; cb(img) }
}
*/
//aam
internal fun OverlayService.onFrame(r: ImageReader) {
    val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
    held?.close(); held = img
    val cb = armed
    if (cb != null) { armed = null; held = null; cb(img); return }
    watchSecure(img)
}
/** Mode discret : hors capture, l'écran n'est pas diffusé (les applis ne voient pas d'enregistrement). */
internal fun OverlayService.idleSurface() {
    if (encoder == null) display?.surface = if (Prefs.stealth) null else reader?.surface
}

/** Masque les vues, attend que l'écran sans elles soit composé, puis rend un Bitmap (thread bg). */
internal fun OverlayService.grab(hide: List<View?>, done0: (Bitmap?) -> Unit) {
    val stealth = Prefs.stealth && encoder == null
    val done: (Bitmap?) -> Unit = { b ->
        if (stealth) main.post {
            idleSurface()
            if (Prefs.stealthMax && encoder == null && longShots == null) main.postDelayed({ releaseProjection() }, 300)
        }
        done0(b)
    }
    if (stealth) { bg.post { held?.close(); held = null }; display?.surface = reader?.surface }
    val wait = if (stealth) 350L else 60L
    hide.forEach { it?.alpha = 0f }
    val ch = Choreographer.getInstance()
    ch.postFrameCallback { ch.postFrameCallback {
        bg.post {
            val cb: (Image?) -> Unit = { img ->
                if (stealth) display?.surface = null      // coupe la diffusion dès l'image reçue
                done(img?.let { toBitmap(it) })
            }
            armed = cb
            bg.postDelayed({
                if (armed === cb) { armed = null; val i = held; held = null; cb(i) }
            }, wait)
        }
    } }
}

internal fun OverlayService.toBitmap(img: Image): Bitmap? = try {
    val p = img.planes[0]
    val rowPx = p.rowStride / p.pixelStride
    val full = Bitmap.createBitmap(rowPx, img.height, Bitmap.Config.ARGB_8888)
    full.copyPixelsFromBuffer(p.buffer)
    if (rowPx != img.width) Bitmap.createBitmap(full, 0, 0, img.width, img.height).also { full.recycle() } else full
} catch (e: Exception) { null } finally { img.close() }

internal fun OverlayService.screenshot() {
    if (projection == null) { withProjection { screenshot() }; return }
    if (capturing || reader == null || longShots != null) return
    if (encoder != null) { toast("Capture impossible pendant l'enregistrement de l'écran"); return }
    capturing = true
    Haptics.tick(this)
    hidePalette(); removePreview()
    grab(listOf(bubble, camWin)) { bmp ->
        main.post { restoreViews(); if (bmp != null) pulse() }
        if (bmp == null) { toast("Capture indisponible, réessayez"); return@grab }
        if (SecurePrefs.warn(this) && isBlank(bmp)) toast("Écran protégé : capture probablement noire")
        deliver(bmp)
    }
}

internal fun OverlayService.restoreViews() {
    bubble.alpha = 1f; camWin?.alpha = 1f; longBar?.alpha = 1f
    capturing = false; scheduleFade()
}

/** Thread bg : aperçu en attente (rien n'est enregistré tant que l'aperçu est affiché), ou enregistrement direct. */
internal fun OverlayService.deliver(bmp: Bitmap) {
    if (!Prefs.preview) { if (Media.saveImage(this, bmp) == null) toast("Échec de l'enregistrement"); return }
    val key = PendingStore.put(bmp)
    main.post { showPreview(bmp, key) }
}

internal fun OverlayService.commitPending(key: String) {
    val b = PendingStore.take(key) ?: return
    bg.post { if (Media.saveImage(this, b) == null) toast("Échec de l'enregistrement") }
}

internal fun OverlayService.saveImage(bmp: Bitmap): Uri? {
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

internal fun OverlayService.stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.FRANCE).format(Date())

internal fun OverlayService.startLong() {
    if (projection == null) { withProjection { startLong() }; return }
    if (encoder != null || longShots != null) return
    hidePalette(); removePreview()
    longShots = mutableListOf()
    bubble.visibility = View.INVISIBLE
    showLongBar()
    addLong()
}

internal fun OverlayService.addLong() {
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

internal fun OverlayService.finishLong(cancel: Boolean) {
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

internal fun OverlayService.showLongBar() {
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

internal fun OverlayService.updateLongBar() { longCount?.text = "${longShots?.size ?: 0} img" }

internal fun OverlayService.showPreview(bmp: Bitmap, key: String) {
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
            if (b != null) bg.post { Media.saveImage(this@showPreview, b)?.let { u -> main.post { share(u) } } }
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
internal fun OverlayService.removePreview() {
    preview?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; preview = null
    previewKey?.let { previewKey = null; commitPending(it) }
}

internal fun OverlayService.edit(key: String) {
    if (!Prefs.editor) { commitPending(key); return }
    try {
        startActivity(Intent(this, EditorActivity::class.java).putExtra(EditorActivity.EXTRA_PENDING, key)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) { commitPending(key); toast("Éditeur indisponible : capture enregistrée") }
}

internal fun OverlayService.share(uri: Uri) {
    try {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}

//aam
private const val WATCH_EVERY = 20
private const val BLACK_MEAN_MAX = 6.0
private const val BLACK_VAR_MAX = 10.0

/** Vrai si la bande centrale est uniformément noire : signature d'une couche protégée. */
internal fun isSecureBlack(img: Image): Boolean {
    val p = img.planes[0] ?: return false
    val buf = p.buffer
    val rowStride = p.rowStride
    val px = p.pixelStride.coerceAtLeast(1)
    val x0 = img.width / 6; val x1 = img.width * 5 / 6
    val y0 = img.height / 5; val y1 = img.height * 4 / 5
    var sum = 0L; var sumSq = 0L; var n = 0
    var y = y0
    while (y < y1) {
        val row = y * rowStride
        var x = x0
        while (x < x1) {
            val i = row + x * px
            if (i + 2 < buf.limit()) {
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                val l = (r * 77 + g * 151 + b * 28) shr 8
                sum += l; sumSq += (l * l).toLong(); n++
            }
            x += 20
        }
        y += 20
    }
    if (n < 128) return false
    val mean = sum.toDouble() / n
    val variance = sumSq.toDouble() / n - mean * mean
    return mean <= BLACK_MEAN_MAX && variance <= BLACK_VAR_MAX
}

internal fun OverlayService.watchSecure(img: Image) {
    if (!SecurePrefs.warn(this)) return
    if (++frameTick % WATCH_EVERY != 0) return
    if (isSecureBlack(img)) blackHits++ else blackHits = (blackHits - 1).coerceAtLeast(0)
    val blocked = blackHits >= 3
    if (blocked == secureBlocked) return
    secureBlocked = blocked
    main.post { if (blocked) showSecureHint() else hideSecureHint() }
}

internal fun OverlayService.showSecureHint() {
    val now = SystemClock.elapsedRealtime()
    if (secureHint != null || now - lastHintAt < 25_000) return
    lastHintAt = now
    val tv = TextView(this).apply {
        text = if (Root.cachedTrue) "Contenu protégé : module actif ?" else "Contenu protégé — activez le module root"
        setTextColor(Color.WHITE); textSize = 12f; setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(NAVY) }
        setOnClickListener { openSecureSettings() }
    }
    val l = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(48)
    }
    runCatching { wm.addView(tv, l); secureHint = tv }
    main.postDelayed({ hideSecureHint() }, 4000)
}

internal fun OverlayService.hideSecureHint() {
    secureHint?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
    secureHint = null
}

internal fun isBlank(b: Bitmap): Boolean {
    val stepX = (b.width / 24).coerceAtLeast(1); val stepY = (b.height / 24).coerceAtLeast(1)
    var sum = 0L; var n = 0
    var y = b.height / 5
    while (y < b.height * 4 / 5) {
        var x = b.width / 6
        while (x < b.width * 5 / 6) {
            val c = b.getPixel(x, y)
            sum += (((c shr 16 and 0xFF) * 77 + (c shr 8 and 0xFF) * 151 + (c and 0xFF) * 28) shr 8).toLong()
            n++; x += stepX
        }
        y += stepY
    }
    return n > 0 && sum / n <= BLACK_MEAN_MAX.toLong()
}

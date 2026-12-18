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

// Enregistrement de l'écran (pause, compte à rebours) et vignette caméra frontale.

internal fun OverlayService.startRecWithCountdown() {
    hidePalette()
    if (projection == null) { withProjection { startRecWithCountdown() }; return }
    if (encoder != null || AppState.overlay.value.countdown > 0) return
    if (!Prefs.countdown) { startRec(); return }
    var n = 3
    wake(); bubbleBg.setColor(TEAL); icon.visibility = View.GONE; label.visibility = View.VISIBLE
    val tick = object : Runnable {
        override fun run() {
            if (n == 0) { AppState.overlay.value = AppState.overlay.value.copy(countdown = 0); startRec(); return }
            label.text = n.toString(); pulse(); Haptics.tick(this@startRecWithCountdown)
            AppState.overlay.value = AppState.overlay.value.copy(countdown = n)
            n--; main.postDelayed(this, 1000)
        }
    }
    tick.run()
}

internal fun OverlayService.startRec() {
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
        val enc = ScreenEncoder(rw, rh, fps, bitrate, recPfd!!.fileDescriptor, projection, internalAllowed, micAllowed,
            onFatal = { main.post { if (encoder != null) { toast("Enregistrement interrompu"); stopRec() } } })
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

internal fun OverlayService.togglePause() {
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

internal fun OverlayService.stopRec() {
    hidePalette()
    main.removeCallbacks(timer)
    val enc = encoder
    encoder = null
    if (display != null) { display?.resize(w, h, dpi); idleSurface() }
    hideCamWin()
    AppState.overlay.value = OverlayState(active = true)
    setIdleLook(); Haptics.tick(this, true); pulse(); scheduleFade()
    updateNotification()
    if (enc == null) return   // UI déjà nettoyée, rien à finaliser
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
    if (Prefs.stealth) main.postDelayed({ if (encoder == null) releaseProjection() }, 500)
}

internal fun OverlayService.showCamWin() {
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

internal fun OverlayService.hideCamWin() {
    camPreview?.let { p -> try { ProcessCameraProvider.getInstance(this).get().unbind(p) } catch (_: Exception) {} }
    camPreview = null
    camWin?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; camWin = null
}

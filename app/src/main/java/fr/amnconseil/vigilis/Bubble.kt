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

// Pastille flottante : gestes, languette de bord, palette d'actions.

internal fun OverlayService.setIdleLook() {
    bubbleBg.setColor(NAVY); icon.visibility = View.VISIBLE; label.visibility = View.GONE
}

internal fun OverlayService.scheduleFade() {
    main.removeCallbacks(fade)
    if (Prefs.bubbleFade || (Prefs.edgeHandle && Prefs.autoPark)) main.postDelayed(fade, if (Prefs.autoPark) 5000 else 3000)
}

internal fun OverlayService.wake() { main.removeCallbacks(fade); if (!capturing) { bubble.animate().cancel(); bubble.alpha = 1f } }

internal fun OverlayService.showBubble() {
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
        PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = if (Prefs.edgeLeft) dp(4) else w - size - dp(4); y = h / 2 - size / 2 }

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

internal fun OverlayService.onTap() {
    val st = AppState.overlay.value
    when {
        palette != null -> hidePalette()
        st.countdown > 0 -> {}
        encoder != null && st.paused -> togglePause()
        encoder != null -> stopRec()
        else -> screenshot()
    }
}

internal fun OverlayService.snapToEdge() {
    readMetrics()
    val target = if (Prefs.edgeLeft) dp(4) else w - size - dp(4)
    lp.y = lp.y.coerceIn(0, h - size)
    ValueAnimator.ofInt(lp.x, target).apply {
        duration = 180
        addUpdateListener { lp.x = it.animatedValue as Int; try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {} }
    }.start()
}

internal fun OverlayService.pulse() {
    bubble.animate().scaleX(1.25f).scaleY(1.25f).setDuration(90).withEndAction {
        bubble.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
    }.start()
}

internal fun OverlayService.park(silent: Boolean = false) {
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

internal fun OverlayService.removeHandle() { handle?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }; handle = null }

/** Fait apparaître la pastille sous le doigt (glissé depuis la languette). */
internal fun OverlayService.showBubbleAt(rawY: Float) {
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
internal fun OverlayService.flyToSide(right: Boolean) {
    readMetrics()
    val target = if (right) w - size - dp(4) else dp(4)
    lp.y = lp.y.coerceIn(0, h - size)
    ValueAnimator.ofInt(lp.x, target).apply {
        duration = 220
        addUpdateListener { lp.x = it.animatedValue as Int; try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {} }
    }.start()
}

internal fun OverlayService.unpark() {
    if (!parked) return
    parked = false
    removeHandle()
    readMetrics()
    lp.x = if (Prefs.edgeLeft) dp(4) else w - size - dp(4)
    lp.y = lp.y.coerceIn(0, h - size)
    bubble.alpha = 1f; bubble.visibility = View.VISIBLE
    try { wm.updateViewLayout(bubble, lp) } catch (_: Exception) {}
    bubble.translationX = (if (Prefs.edgeLeft) -size else size).toFloat()
    bubble.animate().translationX(0f).setDuration(160).start()
    shownAt = System.currentTimeMillis()
    wake(); Haptics.tick(this); scheduleFade()
}

internal fun OverlayService.showPalette() {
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

internal fun OverlayService.hover(x: Float, y: Float) {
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

internal fun OverlayService.hidePalette() {
    palette?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
    palette = null; paletteRows = emptyList(); hovered = null
}

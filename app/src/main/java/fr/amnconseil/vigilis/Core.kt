package fr.amnconseil.vigilis

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.VibrationEffect
import android.os.Vibrator
import kotlinx.coroutines.flow.MutableStateFlow

class VigilisApp : Application() {
    override fun onCreate() { super.onCreate(); Prefs.init(this) }
}

data class CamState(val recording: Boolean = false, val startedAt: Long = 0, val torch: Boolean = false)
data class OverlayState(val active: Boolean = false, val screenRec: Boolean = false, val startedAt: Long = 0, val countdown: Int = 0,
    val paused: Boolean = false, val pausedAt: Long = 0) {
    fun elapsed(now: Long) = (if (paused) pausedAt else now) - startedAt
}

object AppState {
    val cam = MutableStateFlow(CamState())
    val overlay = MutableStateFlow(OverlayState())
    val mediaChanged = MutableStateFlow(0)
    val pendingAction = MutableStateFlow<String?>(null)
    fun notifyMedia() { mediaChanged.value = mediaChanged.value + 1 }
}

object Prefs {
    private lateinit var sp: SharedPreferences
    fun init(c: Context) { if (!::sp.isInitialized) sp = c.applicationContext.getSharedPreferences("vigilis", Context.MODE_PRIVATE) }
    private fun b(k: String, d: Boolean) = sp.getBoolean(k, d)
    private fun sb(k: String, v: Boolean) = sp.edit().putBoolean(k, v).apply()
    private fun i(k: String, d: Int) = sp.getInt(k, d)
    private fun si(k: String, v: Int) = sp.edit().putInt(k, v).apply()

    var front: Boolean get() = b("front", false); set(v) = sb("front", v)
    var camAudio: Boolean get() = b("camAudio", true); set(v) = sb("camAudio", v)
    var camQuality: String get() = sp.getString("camQuality", "FHD") ?: "FHD"; set(v) = sp.edit().putString("camQuality", v).apply()
    var screenScale: Int get() = i("screenScale", 100); set(v) = si("screenScale", v)
    var screenFps: Int get() = i("screenFps", 30); set(v) = si("screenFps", v)
    var screenMic: Boolean get() = b("screenMic", false); set(v) = sb("screenMic", v)
    var countdown: Boolean get() = b("countdown", true); set(v) = sb("countdown", v)
    var haptic: Boolean get() = b("haptic", true); set(v) = sb("haptic", v)
    var preview: Boolean get() = b("preview", true); set(v) = sb("preview", v)
    var captureDelay: Int get() = i("captureDelay", 3); set(v) = si("captureDelay", v)
    var segmentMin: Int get() = i("segmentMin", 0); set(v) = si("segmentMin", v)
    var bubbleSize: Int get() = i("bubbleSize", 56); set(v) = si("bubbleSize", v)
    var bubbleFade: Boolean get() = b("bubbleFade", true); set(v) = sb("bubbleFade", v)
    var bubbleAuto: Boolean get() = b("bubbleAuto", true); set(v) = sb("bubbleAuto", v)
    var bubbleBoot: Boolean get() = b("bubbleBoot", false); set(v) = sb("bubbleBoot", v)
    var parkOnStart: Boolean get() = b("parkOnStart", true); set(v) = sb("parkOnStart", v)
    var autoPark: Boolean get() = b("autoPark", true); set(v) = sb("autoPark", v)
    var edgeLeft: Boolean get() = b("edgeLeft2", false); set(v) = sb("edgeLeft2", v)
    var alwaysFull: Boolean get() = b("alwaysFull", false); set(v) = sb("alwaysFull", v)
    var handleVisible: Boolean get() = b("handleVisible", false); set(v) = sb("handleVisible", v)
    var stealthMax: Boolean get() = b("stealthMax", false); set(v) = sb("stealthMax", v)
    var stealth: Boolean get() = b("stealth", true); set(v) = sb("stealth", v)
    var perAppDiscreet: Boolean get() = b("perApp", false); set(v) = sb("perApp", v)
    private val defaultKeys = setOf("tiktok", "snapchat")
    var discreetKeys: Set<String> get() = sp.getStringSet("discreetKeys", defaultKeys) ?: defaultKeys
        set(v) = sp.edit().putStringSet("discreetKeys", v).apply()
    fun discreetPkgs(): Set<String> = discreetKeys.flatMap { AppWatch.PKGS[it] ?: emptyList() }.toSet()
    var edgeHandle: Boolean get() = b("edgeHandle", true); set(v) = sb("edgeHandle", v)
    var longShot: Boolean get() = b("longShot", true); set(v) = sb("longShot", v)
    var editor: Boolean get() = b("editor", true); set(v) = sb("editor", v)
    var internalAudio: Boolean get() = b("internalAudio", false); set(v) = sb("internalAudio", v)
    var camOverlay: Boolean get() = b("camOverlay", false); set(v) = sb("camOverlay", v)
    var tiles: Boolean get() = b("tiles", true); set(v) = sb("tiles", v)
    var chargerStart: Boolean get() = b("chargerStart", false); set(v) = sb("chargerStart", v)
    var chargerStop: Boolean get() = b("chargerStop", true); set(v) = sb("chargerStop", v)
    var schedOn: Boolean get() = b("schedOn", false); set(v) = sb("schedOn", v)
    var schedHour: Int get() = i("schedHour", 8); set(v) = si("schedHour", v)
    var schedMin: Int get() = i("schedMin", 0); set(v) = si("schedMin", v)
    var schedDuration: Int get() = i("schedDuration", 30); set(v) = si("schedDuration", v)
}

object Haptics {
    fun tick(c: Context, heavy: Boolean = false) {
        if (!Prefs.haptic) return
        try {
            @Suppress("DEPRECATION")
            val v = c.getSystemService(Vibrator::class.java) ?: return
            v.vibrate(VibrationEffect.createPredefined(if (heavy) VibrationEffect.EFFECT_HEAVY_CLICK else VibrationEffect.EFFECT_CLICK))
        } catch (_: Exception) {}
    }
}

fun fmtDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

fun freeBytes(): Long = try { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes } catch (_: Exception) { 0L }

/** Captures en attente (non encore enregistrées) : l'aperçu ou l'éditeur décide. */
object PendingStore {
    private val map = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()
    fun put(b: android.graphics.Bitmap): String { val k = java.util.UUID.randomUUID().toString(); map[k] = b; return k }
    fun get(k: String) = map[k]
    fun take(k: String) = map.remove(k)
}

object Media {
    fun stamp(): String = java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS", java.util.Locale.FRANCE).format(java.util.Date())
    fun saveImage(c: android.content.Context, bmp: android.graphics.Bitmap, suffix: String = ""): android.net.Uri? {
        val cr = c.contentResolver
        val v = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "Vigilis_${stamp()}$suffix.png")
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vigilis")
            put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = cr.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        return try {
            cr.openOutputStream(uri)?.use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            cr.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            AppState.notifyMedia(); uri
        } catch (e: Exception) { cr.delete(uri, null, null); null }
    }
}

fun startBubble(c: android.content.Context) {
    if (!android.provider.Settings.canDrawOverlays(c) || AppState.overlay.value.active) return
    try { androidx.core.content.ContextCompat.startForegroundService(c, android.content.Intent(c, OverlayService::class.java)) } catch (_: Exception) {}
}

object AppWatch {
    val PKGS = mapOf(
        "tiktok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
        "instagram" to listOf("com.instagram.android"),
        "snapchat" to listOf("com.snapchat.android"),
        "x" to listOf("com.twitter.android", "com.x.android")
    )
    private var cachedPkg: String? = null
    private var cachedAt = 0L

    fun hasPermission(c: android.content.Context): Boolean = try {
        val ops = c.getSystemService(android.app.AppOpsManager::class.java)
        val mode = if (android.os.Build.VERSION.SDK_INT >= 29)
            ops.unsafeCheckOpNoThrow("android:get_usage_stats", android.os.Process.myUid(), c.packageName)
        else @Suppress("DEPRECATION") ops.checkOpNoThrow("android:get_usage_stats", android.os.Process.myUid(), c.packageName)
        mode == android.app.AppOpsManager.MODE_ALLOWED
    } catch (e: Exception) { false }

    fun current(c: android.content.Context): String? {
        val now = System.currentTimeMillis()
        if (now - cachedAt < 800) return cachedPkg
        cachedAt = now
        cachedPkg = try {
            val usm = c.getSystemService(android.content.Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val ev = usm.queryEvents(now - 10_000, now)
            var pkg: String? = null
            val e = android.app.usage.UsageEvents.Event()
            while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) pkg = e.packageName }
            pkg
        } catch (e: Exception) { null }
        return cachedPkg
    }

    fun openSettings(c: android.content.Context) = try {
        c.startActivity(android.content.Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}

package fr.amnconseil.vigilis

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

val Navy = Color(0xFF15254A)
val NavyDark = Color(0xFF0D1830)
val CardC = Color(0xFF1B3166)
val Accent = Color(0xFF2AA39C)
val RecRed = Color(0xFFE53935)
val Muted = Color(0xFF9FB0CC)

@Composable
fun VigilisTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        primary = Accent, onPrimary = Color.White, secondary = Accent,
        background = NavyDark, surface = NavyDark, onSurface = Color.White, onBackground = Color.White,
        surfaceVariant = CardC, onSurfaceVariant = Muted, secondaryContainer = Accent.copy(alpha = .25f),
        onSecondaryContainer = Color.White, surfaceContainer = Navy, outline = Color(0xFF2A4A86)
    ), content = content
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        enableEdgeToEdge()
        Tiles.enable(this, Prefs.tiles); Scheduler.apply(this)
        handleShortcut(intent)
        setContent { VigilisTheme { VigilisApp(this) } }
        Updater.check(this)
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.bubbleAuto) startBubble(this)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShortcut(intent) }

    private fun handleShortcut(i: Intent?) {
        when (i?.action) { "fr.amnconseil.vigilis.CAM", "fr.amnconseil.vigilis.BUBBLE" -> AppState.pendingAction.value = i.action }
    }
}

fun Context.has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
fun Context.toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

@Composable
fun rememberNow(): Long {
    var n by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { n = System.currentTimeMillis(); delay(500) } }
    return n
}

@Composable
fun OnResume(block: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    val cb by rememberUpdatedState(block)
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) cb() }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
}

@Composable
fun VigilisApp(act: ComponentActivity) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        containerColor = NavyDark,
        bottomBar = {
            NavigationBar(containerColor = Navy) {
                listOf(Triple("Accueil", Icons.Filled.Videocam, 0), Triple("Galerie", Icons.Filled.PhotoLibrary, 1),
                    Triple("Réglages", Icons.Filled.Tune, 2)).forEach { (t, ic, i) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(ic, t) }, label = { Text(t) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Color.White, indicatorColor = Accent,
                            unselectedIconColor = Muted, unselectedTextColor = Muted, selectedTextColor = Color.White))
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            Crossfade(tab, label = "tab") { t ->
                when (t) { 0 -> HomeScreen(act); 1 -> GalleryScreen(act); else -> SettingsScreen(act) }
            }
        }
    }
}

// ---------------- Accueil ----------------

@Composable
fun HomeScreen(act: ComponentActivity) {
    val ctx = LocalContext.current
    val cam by AppState.cam.collectAsState()
    val ov by AppState.overlay.collectAsState()
    val now = rememberNow()
    var front by remember { mutableStateOf(Prefs.front) }
    var audio by remember { mutableStateOf(Prefs.camAudio) }
    var quality by remember { mutableStateOf(Prefs.camQuality) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    OnResume { overlayAllowed = Settings.canDrawOverlays(ctx) }

    val camPerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.CAMERA] == true) RecordingService.start(ctx) else ctx.toast("Permission caméra requise")
    }
    val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null)
            ContextCompat.startForegroundService(ctx, Intent(ctx, OverlayService::class.java)
                .putExtra(OverlayService.EXTRA_CODE, r.resultCode).putExtra(OverlayService.EXTRA_DATA, r.data))
    }
    val bubblePerms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startBubble(ctx) }

    fun startCam() {
        val need = mutableListOf(Manifest.permission.CAMERA)
        if (audio) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { !ctx.has(it) }
        if (missing.isEmpty()) RecordingService.start(ctx) else camPerms.launch(missing.toTypedArray())
    }

    fun toggleBubble(on: Boolean) {
        Prefs.bubbleAuto = on
        if (!on) { ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_STOP)); return }
        if (!Settings.canDrawOverlays(ctx)) {
            ctx.toast("Autorisez « Afficher par-dessus les autres applis »")
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))); return
        }
        val need = mutableListOf<String>()
        if (Prefs.screenMic || Prefs.internalAudio) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { !ctx.has(it) }
        if (missing.isEmpty()) startBubble(ctx) else bubblePerms.launch(missing.toTypedArray())
    }

    val pending by AppState.pendingAction.collectAsState()
    LaunchedEffect(pending) {
        when (pending) {
            "fr.amnconseil.vigilis.CAM" -> if (!AppState.cam.value.recording) startCam()
            "fr.amnconseil.vigilis.BUBBLE" -> if (!AppState.overlay.value.active) toggleBubble(true)
        }
        AppState.pendingAction.value = null
    }
    val free = remember(cam.recording, now / 30000) { freeBytes() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(16.dp))
        Header()
        Spacer(Modifier.height(14.dp))
        StorageBar(free)
        Spacer(Modifier.height(14.dp))

        // Carte caméra
        GlassCard {
            Text("Caméra en arrière-plan", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Text("Continue de filmer écran verrouillé", color = Muted, fontSize = 13.sp)
            Spacer(Modifier.height(20.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                RecordButton(cam.recording) { if (cam.recording) RecordingService.stop(ctx) else startCam() }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                if (cam.recording) fmtDuration(now - cam.startedAt) else "Prêt",
                Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                fontSize = if (cam.recording) 28.sp else 16.sp, fontWeight = FontWeight.Bold,
                color = if (cam.recording) Color.White else Muted
            )
            AnimatedVisibility(cam.recording) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.Center) {
                    FilledTonalButton(onClick = { RecordingService.torch(ctx) }) {
                        Icon(if (cam.torch) Icons.Filled.FlashlightOff else Icons.Filled.FlashlightOn, null)
                        Spacer(Modifier.width(8.dp)); Text(if (cam.torch) "Éteindre la lampe" else "Lampe")
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                Chip("Arrière", !front, !cam.recording, Icons.Filled.PhotoCamera) { front = false; Prefs.front = false }
                Chip("Frontale", front, !cam.recording, Icons.Filled.CameraFront) { front = true; Prefs.front = true }
                Chip(if (audio) "Son" else "Muet", audio, !cam.recording, if (audio) Icons.Filled.Mic else Icons.Filled.MicOff) {
                    audio = !audio; Prefs.camAudio = audio
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("HD", "FHD", "UHD").forEach { q ->
                    Chip(q, quality == q, !cam.recording, null) { quality = q; Prefs.camQuality = q }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // Carte pastille
        GlassCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(CircleShape).background(Navy).border(2.dp, Accent, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Screenshot, null, tint = Color.White)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Pastille flottante", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                    Text(if (ov.active) "Active" else "Capture et enregistrement d'écran", color = Muted, fontSize = 13.sp)
                }
                Switch(checked = ov.active, onCheckedChange = { toggleBubble(it) },
                    colors = SwitchDefaults.colors(checkedTrackColor = Accent))
            }
            AnimatedVisibility(ov.screenRec) {
                Row(Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(14.dp)).background(RecRed.copy(alpha = .18f))
                    .padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    BlinkDot()
                    Spacer(Modifier.width(10.dp))
                    Text(if (ov.paused) "Écran en pause : ${fmtDuration(ov.elapsed(now))}" else "Écran : ${fmtDuration(ov.elapsed(now))}", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = { ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_STOP_REC)) }) {
                        Text("Arrêter", color = Color.White)
                    }
                }
            }
            if (!overlayAllowed) {
                Spacer(Modifier.height(10.dp))
                Text("Autorisation « par-dessus les autres applis » requise", color = Accent, fontSize = 12.sp)
            }
            Spacer(Modifier.height(14.dp))
            Tip(Icons.Filled.SwipeRight, "Glisser depuis le bord", "faire apparaître la pastille")
            Tip(Icons.Filled.TouchApp, "Toucher", "capture instantanée")
            Tip(Icons.Filled.PanTool, "Maintenir", "palette : capture, écran, caméra")
            Tip(Icons.Filled.OpenWith, "Glisser", "déplacer la pastille")
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun StorageBar(free: Long) {
    val gb = free / 1_073_741_824.0
    val hours = free / (2_000_000.0 * 3600)   // ~16 Mb/s en FHD
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Navy).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.SdStorage, null, tint = if (gb < 2) RecRed else Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text("%.1f Go libres".format(gb), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        Text("≈ %.1f h de vidéo FHD".format(hours), color = Muted, fontSize = 13.sp)
    }
}

@Composable
fun Header() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(46.dp).clip(RoundedCornerShape(14.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF22407F), Color(0xFF2AA39C)))), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Camera, null, tint = Color.White)
        }
        Spacer(Modifier.width(12.dp))
        Column {
            Text("Vigilis", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("AMN Conseil · v${BuildConfig.VERSION_NAME}", color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
fun GlassCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(CardC)
        .border(1.dp, Color.White.copy(alpha = .06f), RoundedCornerShape(24.dp)).padding(20.dp), content = content)
}

@Composable
fun RecordButton(rec: Boolean, onClick: () -> Unit) {
    val inf = rememberInfiniteTransition(label = "pulse")
    val halo by inf.animateFloat(1f, 1.18f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "halo")
    val color by animateColorAsState(if (rec) RecRed else Accent, label = "c")
    Box(contentAlignment = Alignment.Center) {
        Box(Modifier.size(150.dp).scale(if (rec) halo else 1f).clip(CircleShape).background(color.copy(alpha = .18f)))
        Box(Modifier.size(118.dp).clip(CircleShape).background(color).clickable(onClick = onClick),
            contentAlignment = Alignment.Center) {
            Icon(if (rec) Icons.Filled.Stop else Icons.Filled.FiberManualRecord, null, tint = Color.White, modifier = Modifier.size(52.dp))
        }
    }
}

@Composable
fun BlinkDot() {
    val inf = rememberInfiniteTransition(label = "blink")
    val a by inf.animateFloat(1f, .2f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "a")
    Box(Modifier.size(10.dp).clip(CircleShape).background(RecRed.copy(alpha = a)))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Chip(text: String, selected: Boolean, enabled: Boolean, icon: ImageVector?, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, enabled = enabled, label = { Text(text) },
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(18.dp)) } },
        shape = RoundedCornerShape(12.dp),
        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Accent, selectedLabelColor = Color.White,
            selectedLeadingIconColor = Color.White, labelColor = Muted, iconColor = Muted))
}

@Composable
fun Tip(icon: ImageVector, bold: String, rest: String) {
    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(bold, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Text(" · $rest", color = Muted, fontSize = 14.sp)
    }
}

// ---------------- Galerie ----------------

data class MediaItem(val uri: Uri, val name: String, val video: Boolean, val date: Long, val duration: Long)

fun loadMedia(c: Context): List<MediaItem> {
    val out = mutableListOf<MediaItem>()
    fun q(base: Uri, video: Boolean) {
        val proj = if (video) arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED, MediaStore.Video.Media.DURATION)
        else arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_ADDED)
        try {
            c.contentResolver.query(base, proj, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("Vigilis%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cur ->
                while (cur.moveToNext()) {
                    out += MediaItem(ContentUris.withAppendedId(base, cur.getLong(0)), cur.getString(1) ?: "",
                        video, cur.getLong(2), if (video) cur.getLong(3) else 0)
                }
            }
        } catch (_: Exception) {}
    }
    q(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false)
    q(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
    return out.sortedByDescending { it.date }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(act: ComponentActivity) {
    val ctx = LocalContext.current
    val changed by AppState.mediaChanged.collectAsState()
    var reload by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<MediaItem>?>(null) }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var menuFor by remember { mutableStateOf<MediaItem?>(null) }

    val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { reload++ }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { reload++ }
    LaunchedEffect(Unit) { if (perms.any { !ctx.has(it) }) permLauncher.launch(perms) }
    LaunchedEffect(changed, reload) { items = withContext(Dispatchers.IO) { loadMedia(ctx) } }
    OnResume { reload++ }

    fun delete(m: MediaItem) {
        try {
            if (ctx.contentResolver.delete(m.uri, null, null) > 0) { reload++; return }
        } catch (_: SecurityException) {}
        val pi = MediaStore.createDeleteRequest(ctx.contentResolver, listOf(m.uri))
        deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(16.dp))
        Text("Galerie", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("Tout", filter == 0, true, null) { filter = 0 }
            Chip("Captures", filter == 1, true, Icons.Filled.Image) { filter = 1 }
            Chip("Vidéos", filter == 2, true, Icons.Filled.Movie) { filter = 2 }
        }
        Spacer(Modifier.height(12.dp))
        val list = items?.filter { when (filter) { 1 -> !it.video; 2 -> it.video; else -> true } }
        when {
            list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
            list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.PhotoLibrary, null, tint = Muted, modifier = Modifier.size(56.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("Aucune capture ni vidéo pour l'instant", color = Muted)
                }
            }
            else -> LazyVerticalGrid(GridCells.Fixed(3), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
                items(list, key = { it.uri.toString() }) { m ->
                    Box {
                        Thumb(m, Modifier.combinedClickable(onClick = { openMedia(ctx, m) }, onLongClick = { menuFor = m }))
                        DropdownMenu(expanded = menuFor == m, onDismissRequest = { menuFor = null }) {
                            DropdownMenuItem(text = { Text(if (m.video) "Lire" else "Modifier") },
                                leadingIcon = { Icon(if (m.video) Icons.Filled.PlayArrow else Icons.Filled.Edit, null) },
                                onClick = { menuFor = null; openMedia(ctx, m) })
                            if (!m.video) DropdownMenuItem(text = { Text("Afficher") }, leadingIcon = { Icon(Icons.Filled.OpenInNew, null) },
                                onClick = { menuFor = null; try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(m.uri, "image/*")
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } catch (_: Exception) {} })
                            DropdownMenuItem(text = { Text("Partager") }, leadingIcon = { Icon(Icons.Filled.Share, null) },
                                onClick = { menuFor = null; shareMedia(ctx, m) })
                            DropdownMenuItem(text = { Text("Supprimer") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                onClick = { menuFor = null; delete(m) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun Thumb(m: MediaItem, modifier: Modifier) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, m.uri) {
        value = withContext(Dispatchers.IO) {
            try { ctx.contentResolver.loadThumbnail(m.uri, Size(360, 360), null) } catch (_: Exception) { null }
        }
    }
    Box(modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(CardC)) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (m.video) {
            Row(Modifier.align(Alignment.BottomStart).padding(6.dp).clip(RoundedCornerShape(8.dp))
                .background(Color.Black.copy(alpha = .55f)).padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(if (m.name.contains("ecran")) Icons.Filled.Smartphone else Icons.Filled.Videocam, null,
                    tint = Color.White, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text(fmtDuration(m.duration), fontSize = 11.sp, color = Color.White)
            }
        }
    }
}

fun openMedia(c: Context, m: MediaItem) = try {
    if (!m.video && Prefs.editor) c.startActivity(Intent(c, EditorActivity::class.java).setData(m.uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    else c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(m.uri, if (m.video) "video/mp4" else "image/*")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
} catch (_: Exception) { c.toast("Aucune appli pour ouvrir ce fichier") }

fun shareMedia(c: Context, m: MediaItem) = c.startActivity(Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType(if (m.video) "video/mp4" else "image/*").putExtra(Intent.EXTRA_STREAM, m.uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager"))

// ---------------- Réglages ----------------

@Composable
fun SettingsScreen(act: ComponentActivity) {
    val ctx = LocalContext.current
    var quality by remember { mutableStateOf(Prefs.camQuality) }
    var camAudio by remember { mutableStateOf(Prefs.camAudio) }
    var front by remember { mutableStateOf(Prefs.front) }
    var scale by remember { mutableIntStateOf(Prefs.screenScale) }
    var fps by remember { mutableIntStateOf(Prefs.screenFps) }
    var mic by remember { mutableStateOf(Prefs.screenMic) }
    var countdown by remember { mutableStateOf(Prefs.countdown) }
    var haptic by remember { mutableStateOf(Prefs.haptic) }
    var preview by remember { mutableStateOf(Prefs.preview) }
    var segment by remember { mutableIntStateOf(Prefs.segmentMin) }
    var bsize by remember { mutableIntStateOf(Prefs.bubbleSize) }
    var bfade by remember { mutableStateOf(Prefs.bubbleFade) }
    val pm = ctx.getSystemService(PowerManager::class.java)
    var batteryOk by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    OnResume { batteryOk = pm.isIgnoringBatteryOptimizations(ctx.packageName) }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        mic = ok; Prefs.screenMic = ok
        if (ok) ctx.toast("Relancez la pastille pour activer le micro")
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(16.dp))
        Text("Réglages", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        Section("Caméra")
        GlassCard {
            ChoiceRow("Caméra par défaut", listOf("Arrière", "Frontale"), if (front) 1 else 0) { front = it == 1; Prefs.front = front }
            ChoiceRow("Qualité vidéo", listOf("HD", "FHD", "UHD"), listOf("HD", "FHD", "UHD").indexOf(quality)) {
                quality = listOf("HD", "FHD", "UHD")[it]; Prefs.camQuality = quality
            }
            SwitchRow("Enregistrer le son", "Micro pendant l'enregistrement caméra", camAudio) { camAudio = it; Prefs.camAudio = it }
            ChoiceRow("Découper les longues vidéos", listOf("Non", "10 min", "30 min", "60 min"), listOf(0, 10, 30, 60).indexOf(segment)) {
                segment = listOf(0, 10, 30, 60)[it]; Prefs.segmentMin = segment
            }
        }

        Section("Enregistrement de l'écran")
        GlassCard {
            ChoiceRow("Résolution", listOf("100 %", "75 %", "50 %"), listOf(100, 75, 50).indexOf(scale)) {
                scale = listOf(100, 75, 50)[it]; Prefs.screenScale = scale
            }
            ChoiceRow("Images/seconde", listOf("30", "60"), if (fps == 60) 1 else 0) { fps = if (it == 1) 60 else 30; Prefs.screenFps = fps }
            SwitchRow("Son du micro", "Enregistre votre voix avec l'écran", mic) {
                if (it && !ctx.has(Manifest.permission.RECORD_AUDIO)) micPerm.launch(Manifest.permission.RECORD_AUDIO)
                else { mic = it; Prefs.screenMic = it; ctx.toast("Relancez la pastille pour appliquer") }
            }
            SwitchRow("Compte à rebours", "3 secondes avant de démarrer", countdown) { countdown = it; Prefs.countdown = it }
        }

        Section("Pastille")
        GlassCard {
            ChoiceRow("Taille", listOf("Petite", "Moyenne", "Grande"), listOf(46, 56, 68).indexOf(bsize).coerceAtLeast(0)) {
                bsize = listOf(46, 56, 68)[it]; Prefs.bubbleSize = bsize; ctx.toast("Relancez la pastille pour appliquer")
            }
            SwitchRow("Pastille discrète", "Devient transparente après 3 s d'inactivité", bfade) { bfade = it; Prefs.bubbleFade = it }
            SwitchRow("Vibrations", "Retour haptique au toucher", haptic) { haptic = it; Prefs.haptic = it }
            SwitchRow("Aperçu après capture", "Miniature cliquable 3 s", preview) { preview = it; Prefs.preview = it }
        }

        Section("Fonctions")
        GlassCard {
            var longShot by remember { mutableStateOf(Prefs.longShot) }
            var editor by remember { mutableStateOf(Prefs.editor) }
            var edge by remember { mutableStateOf(Prefs.edgeHandle) }
            var internal by remember { mutableStateOf(Prefs.internalAudio) }
            var camOv by remember { mutableStateOf(Prefs.camOverlay) }
            var tiles by remember { mutableStateOf(Prefs.tiles) }
            var charger by remember { mutableStateOf(Prefs.chargerStart) }
            var chargerStop by remember { mutableStateOf(Prefs.chargerStop) }
            var sched by remember { mutableStateOf(Prefs.schedOn) }
            var hour by remember { mutableIntStateOf(Prefs.schedHour) }
            var min by remember { mutableIntStateOf(Prefs.schedMin) }
            var dur by remember { mutableIntStateOf(Prefs.schedDuration) }
            val audioPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                internal = ok; Prefs.internalAudio = ok; if (ok) ctx.toast("Relancez la pastille pour appliquer")
            }
            val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
                camOv = ok; Prefs.camOverlay = ok; if (ok) ctx.toast("Relancez la pastille pour appliquer")
            }
            var stealth by remember { mutableStateOf(Prefs.stealth) }
            CheckRow("Mode discret", "Les applis (TikTok…) ne détectent pas d'enregistrement quand la pastille est au repos", stealth) {
                stealth = it; Prefs.stealth = it; ctx.toast("Relancez la pastille pour appliquer")
            }
            CheckRow("Capture longue", "Palette : assemble plusieurs écrans en défilant", longShot) { longShot = it; Prefs.longShot = it }
            CheckRow("Éditeur de capture", "Toucher l'aperçu : rogner, annoter, flouter", editor) { editor = it; Prefs.editor = it }
            var auto by remember { mutableStateOf(Prefs.bubbleAuto) }
            var boot by remember { mutableStateOf(Prefs.bubbleBoot) }
            var parkStart by remember { mutableStateOf(Prefs.parkOnStart) }
            var autoPark by remember { mutableStateOf(Prefs.autoPark) }
            var edgeLeft by remember { mutableStateOf(Prefs.edgeLeft) }
            var handleVis by remember { mutableStateOf(Prefs.handleVisible) }
            CheckRow("Pastille toujours active", "Démarre à l'ouverture de Vigilis", auto) { auto = it; Prefs.bubbleAuto = it; if (it) startBubble(ctx) }
            CheckRow("Démarrer avec le téléphone", "Pastille prête dès l'allumage", boot) { boot = it; Prefs.bubbleBoot = it }
            CheckRow("Languette de bord", "Pastille rangée, glissez depuis le bord pour la rappeler", edge) { edge = it; Prefs.edgeHandle = it }
            if (edge) {
                CheckRow("Rangée au démarrage", "Invisible au lancement, au milieu du bord", parkStart) { parkStart = it; Prefs.parkOnStart = it }
                CheckRow("Se range toute seule", "Après 5 s sans utilisation", autoPark) { autoPark = it; Prefs.autoPark = it }
                CheckRow("Languette visible", "Fin trait coloré sur le bord (sinon invisible)", handleVis) { handleVis = it; Prefs.handleVisible = it }
                ChoiceRow("Bord", listOf("Gauche", "Droite"), if (edgeLeft) 0 else 1) { edgeLeft = it == 0; Prefs.edgeLeft = edgeLeft }
            }
            CheckRow("Son interne", "Son des vidéos et jeux dans l'enregistrement d'écran", internal) {
                if (it && !ctx.has(Manifest.permission.RECORD_AUDIO)) audioPerm.launch(Manifest.permission.RECORD_AUDIO)
                else { internal = it; Prefs.internalAudio = it; ctx.toast("Relancez la pastille pour appliquer") }
            }
            CheckRow("Vignette caméra", "Votre visage en incrustation pendant l'enregistrement d'écran", camOv) {
                if (it && !ctx.has(Manifest.permission.CAMERA)) camPerm.launch(Manifest.permission.CAMERA)
                else { camOv = it; Prefs.camOverlay = it; ctx.toast("Relancez la pastille pour appliquer") }
            }
            CheckRow("Tuiles Réglages rapides", "Caméra et pastille depuis le volet de notifications", tiles) {
                tiles = it; Prefs.tiles = it; Tiles.enable(ctx, it)
            }
            CheckRow("Filmer au branchement du chargeur", "Nécessite la pastille active", charger) { charger = it; Prefs.chargerStart = it }
            if (charger) CheckRow("Arrêter au débranchement", "Coupe la caméra quand le chargeur est retiré", chargerStop) {
                chargerStop = it; Prefs.chargerStop = it
            }
            CheckRow("Démarrage programmé", "Chaque jour à %02d:%02d pendant %d min (pastille active)".format(hour, min, dur), sched) {
                sched = it; Prefs.schedOn = it; Scheduler.apply(ctx)
            }
            if (sched) {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalButton(onClick = {
                        android.app.TimePickerDialog(ctx, { _, hh, mm ->
                            hour = hh; min = mm; Prefs.schedHour = hh; Prefs.schedMin = mm; Scheduler.apply(ctx)
                        }, hour, min, true).show()
                    }) { Icon(Icons.Filled.Schedule, null); Spacer(Modifier.width(8.dp)); Text("%02d:%02d".format(hour, min)) }
                }
                ChoiceRow("Durée", listOf("15 min", "30 min", "1 h", "2 h"), listOf(15, 30, 60, 120).indexOf(dur).coerceAtLeast(0)) {
                    dur = listOf(15, 30, 60, 120)[it]; Prefs.schedDuration = dur
                }
            }
            ActionRow(Icons.Filled.TouchApp, "Afficher les appuis à l'écran",
                "Android le réserve aux Options pour les développeurs : activez « Afficher les appuis »") {
                try { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                catch (_: Exception) { ctx.toast("Activez d'abord les Options pour les développeurs") }
            }
        }

        Section("Système")
        GlassCard {
            ActionRow(Icons.Filled.BatteryChargingFull, "Optimisation batterie",
                if (batteryOk) "Désactivée : enregistrements longs fiables" else "Active : Android peut couper les longs enregistrements") {
                try {
                    ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                } catch (_: Exception) { ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
            ActionRow(Icons.Filled.SystemUpdate, "Vérifier les mises à jour", "Version ${BuildConfig.VERSION_NAME}") {
                Updater.check(act, manual = true)
            }
            ActionRow(Icons.Filled.Settings, "Autorisations de l'appli", "Caméra, micro, notifications, superposition") {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            }
        }
        Spacer(Modifier.height(24.dp))
        Text("Vigilis · AMN Conseil", Modifier.fillMaxWidth(), textAlign = TextAlign.Center, color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun Section(t: String) {
    Text(t.uppercase(), color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 8.dp))
}

@Composable
fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, color = Muted, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange, colors = SwitchDefaults.colors(checkedTrackColor = Accent))
    }
}

@Composable
fun CheckRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange,
            colors = CheckboxDefaults.colors(checkedColor = Accent, uncheckedColor = Muted, checkmarkColor = Color.White))
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, color = Muted, fontSize = 12.sp)
        }
    }
}

@Composable
fun ChoiceRow(title: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Column(Modifier.padding(vertical = 8.dp)) {
        Text(title, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Navy).padding(4.dp)) {
            options.forEachIndexed { i, o ->
                val sel = i == selected
                val bg by animateColorAsState(if (sel) Accent else Color.Transparent, label = "seg")
                Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(bg).clickable { onSelect(i) }
                    .padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    Text(o, color = if (sel) Color.White else Muted, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
fun ActionRow(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(sub, color = Muted, fontSize = 12.sp)
        }
        Icon(Icons.Filled.ChevronRight, null, tint = Muted)
    }
}

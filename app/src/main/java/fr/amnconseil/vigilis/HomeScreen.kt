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
                    TextButton(onClick = { ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_PAUSE)) }) {
                        Text(if (ov.paused) "Reprendre" else "Pause", color = Accent)
                    }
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

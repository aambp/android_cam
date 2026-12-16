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
            var stealthMax by remember { mutableStateOf(Prefs.stealthMax) }
            if (stealth) CheckRow("Discrétion maximale", "Coupe totalement la capture après chaque prise (Android redemande l'autorisation)", stealthMax) {
                stealthMax = it; Prefs.stealthMax = it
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
            var full by remember { mutableStateOf(Prefs.alwaysFull) }
            CheckRow("Pastille toujours visible en entier", "Ne se range jamais à moitié dans le bord", full) {
                full = it; Prefs.alwaysFull = it; ctx.toast("Relancez la pastille pour appliquer")
            }
            if (!full) CheckRow("Demi-pastille au bord", "Rangée, seule sa moitié dépasse ; touchez-la pour la sortir", edge) { edge = it; Prefs.edgeHandle = it }
            if (edge && !full) {
                CheckRow("Rangée au démarrage", "À moitié dans le bord au lancement", parkStart) { parkStart = it; Prefs.parkOnStart = it }
                CheckRow("Se range toute seule", "Après 5 s sans utilisation", autoPark) { autoPark = it; Prefs.autoPark = it }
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
Section("Capture sécurisée")
        GlassCard {
            var secureDisplay by remember { mutableStateOf(SecurePrefs.display(ctx)) }
            var secureWarn by remember { mutableStateOf(SecurePrefs.warn(ctx)) }
            var root by remember { mutableStateOf(Root.cachedTrue) }
            var module by remember { mutableStateOf(Root.moduleInstalled(ctx)) }
            LaunchedEffect(Unit) { Root.check { root = it } }

            SwitchRow("Affichage sécurisé (expérimental)",
                "Marque le display virtuel comme de confiance. Capte certains contenus protégés, reste noir sur le DRM. Relance la capture (arrête un enregistrement en cours).",
                secureDisplay) {
                secureDisplay = it; SecurePrefs.setDisplay(ctx, it)
                ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_RELEASE))
            }
            SwitchRow("Détecter le contenu protégé",
                "Affiche un avertissement quand l'écran capturé est noir", secureWarn) {
                secureWarn = it; SecurePrefs.setWarn(ctx, it)
            }
            ActionRow(
                if (module) Icons.Filled.LockOpen else Icons.Filled.Lock,
                if (module) "Ouvrir Enable Screenshot" else "Installer Enable Screenshot",
                when {
                    !root -> "Pas de root : la capture restera noire sur les applis protégées"
                    module -> "Module installé — vérifiez qu'il est scopé sur Instagram et actif"
                    else -> "Root détecté — installez le module, puis scopez l'appli cible"
                }
            ) { Root.open(ctx) }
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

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

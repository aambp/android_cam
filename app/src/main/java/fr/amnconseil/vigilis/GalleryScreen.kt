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

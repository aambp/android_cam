package fr.amnconseil.vigilis

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

class EditorActivity : ComponentActivity() {
    companion object { const val EXTRA_PENDING = "pending" }
    private var pendingKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        enableEdgeToEdge()
        pendingKey = intent.getStringExtra(EXTRA_PENDING)
        val uri = intent.data
        if (uri == null && (pendingKey == null || PendingStore.get(pendingKey!!) == null)) { finish(); return }
        setContent { VigilisTheme { EditorScreen(uri) } }
    }

    /** Sécurité : si l'éditeur se ferme sans décision, la capture d'origine est conservée. */
    override fun onDestroy() {
        if (isFinishing) pendingKey?.let { k -> PendingStore.take(k)?.let { b -> Thread { Media.saveImage(applicationContext, b) }.start() } }
        super.onDestroy()
    }

    private fun keepOriginal() { pendingKey?.let { k -> PendingStore.take(k)?.let { b -> Thread { Media.saveImage(applicationContext, b) }.start() } }; pendingKey = null; toast("Capture enregistrée"); finish() }
    private fun discard() { pendingKey?.let { PendingStore.take(it) }; pendingKey = null; toast("Capture supprimée"); finish() }

    private fun loadAny(uri: Uri?): Bitmap? =
        pendingKey?.let { PendingStore.get(it)?.copy(Bitmap.Config.ARGB_8888, true) } ?: uri?.let { load(it) }

    private fun load(uri: Uri): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE; d.isMutableRequired = true
        }
    } catch (e: Exception) { null }

    private fun save(uri: Uri?, b: Bitmap, copy: Boolean): Uri? {
        if (pendingKey != null || uri == null) {
            val out = Media.saveImage(this, b)
            if (out != null) { pendingKey?.let { PendingStore.take(it) }; pendingKey = null }
            return out
        }
        if (!copy) try {
            contentResolver.openOutputStream(uri, "wt")?.use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            return uri
        } catch (_: Exception) {}
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Vigilis_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.FRANCE).format(Date()) + "_edit.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vigilis")
        }
        val nu = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        contentResolver.openOutputStream(nu)?.use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return nu
    }

    @Composable
    fun EditorScreen(uri: Uri?) {
        val pending = pendingKey != null
        val scope = rememberCoroutineScope()
        var canvas by remember { mutableStateOf<EditCanvas?>(null) }
        var tool by remember { mutableStateOf(Tool.CROP) }
        var color by remember { mutableStateOf(Color(0xFFE53935)) }
        var tick by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf(false) }
        var confirmExit by remember { mutableStateOf(false) }

        LaunchedEffect(canvas) {
            val c = canvas ?: return@LaunchedEffect
            val b = withContext(Dispatchers.IO) { loadAny(uri) }
            if (b == null) { toast("Image illisible"); finish() } else c.bmp = b
        }

        fun doSave(copy: Boolean, thenShare: Boolean = false) {
            val c = canvas ?: return; val b = c.bmp ?: return
            if (c.cropChanged) c.applyCrop()
            busy = true
            scope.launch {
                val out = withContext(Dispatchers.IO) { save(uri, c.bmp ?: b, copy) }
                busy = false
                AppState.notifyMedia()
                if (out == null) { toast("Échec de l'enregistrement"); return@launch }
                if (thenShare) startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png")
                    .putExtra(Intent.EXTRA_STREAM, out).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager"))
                else toast(if (pending) "Capture enregistrée" else if (copy) "Copie enregistrée" else "Capture modifiée")
                finish()
            }
        }

        val dirty = remember(tick) { canvas?.dirty == true || canvas?.cropChanged == true }

        Column(Modifier.fillMaxSize().background(Color.Black).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { if (pending || dirty) confirmExit = true else finish() }) { Icon(Icons.Filled.Close, "Fermer", tint = Color.White) }
                IconButton(onClick = { canvas?.undo(); tick++ }, enabled = remember(tick) { canvas?.canUndo == true }) {
                    Icon(Icons.Filled.Undo, "Annuler", tint = if (canvas?.canUndo == true) Color.White else Color.Gray)
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { doSave(copy = true, thenShare = true) }) { Icon(Icons.Filled.Share, "Partager", tint = Color.White) }
                if (!pending) TextButton(onClick = { doSave(copy = true) }, enabled = dirty && !busy) { Text("Copie", color = if (dirty) Color.White else Color.Gray) }
                Button(onClick = { doSave(copy = false) }, enabled = (pending || dirty) && !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Accent)) { Text("Enregistrer") }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(factory = { ctx -> EditCanvas(ctx).also { v -> v.onChange = { tick++ }; canvas = v } },
                    modifier = Modifier.fillMaxSize(), update = { v -> v.tool = tool; v.color = color.toArgb() })
                if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Accent)
            }
            if (tool == Tool.CROP && remember(tick) { canvas?.cropChanged == true }) {
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.Center) {
                    Button(onClick = { canvas?.applyCrop(); tick++ }, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(6.dp)); Text("Valider le rognage")
                    }
                }
            }
            if (tool != Tool.CROP && tool != Tool.BLUR) {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.Center) {
                    listOf(Color(0xFFE53935), Color(0xFFFFD600), Color(0xFF2AA39C), Color(0xFF22407F), Color.White, Color.Black).forEach { c ->
                        Box(Modifier.padding(horizontal = 6.dp).size(30.dp).clip(CircleShape).background(c)
                            .border(if (c == color) 3.dp else 1.dp, if (c == color) Color.White else Color.Gray, CircleShape)
                            .clickable { color = c })
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).background(Navy).padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ToolBtn(Icons.Filled.Crop, "Rogner", tool == Tool.CROP) { tool = Tool.CROP }
                ToolBtn(Icons.Filled.Edit, "Stylo", tool == Tool.PEN) { tool = Tool.PEN }
                ToolBtn(Icons.Filled.BorderColor, "Surligner", tool == Tool.HIGHLIGHT) { tool = Tool.HIGHLIGHT }
                ToolBtn(Icons.Filled.ArrowOutward, "Flèche", tool == Tool.ARROW) { tool = Tool.ARROW }
                ToolBtn(Icons.Filled.CropSquare, "Cadre", tool == Tool.RECT) { tool = Tool.RECT }
                ToolBtn(Icons.Filled.BlurOn, "Flouter", tool == Tool.BLUR) { tool = Tool.BLUR }
            }
        }
        androidx.activity.compose.BackHandler(enabled = pending || dirty) { confirmExit = true }
        if (confirmExit && pending) AlertDialog(onDismissRequest = { confirmExit = false },
            title = { Text("Que faire de cette capture ?") },
            text = { Text(if (dirty) "Vos retouches ne sont pas enregistrées." else "Elle n'est pas encore enregistrée.") },
            confirmButton = {
                Row {
                    TextButton(onClick = { discard() }) { Text("Supprimer", color = RecRed) }
                    TextButton(onClick = { keepOriginal() }) { Text("Garder l'originale") }
                    if (dirty) TextButton(onClick = { confirmExit = false; doSave(copy = false) }) { Text("Enregistrer") }
                }
            },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Continuer") } })
        else if (confirmExit) AlertDialog(onDismissRequest = { confirmExit = false },
            title = { Text("Abandonner les modifications ?") },
            text = { Text("La capture d'origine reste inchangée.") },
            confirmButton = { TextButton(onClick = { finish() }) { Text("Abandonner") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Continuer") } })
    }

    @Composable
    fun ToolBtn(icon: ImageVector, label: String, sel: Boolean, onClick: () -> Unit) {
        Column(Modifier.clip(RoundedCornerShape(12.dp)).background(if (sel) Accent else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, label, tint = Color.White)
            Text(label, color = Color.White, fontSize = 11.sp)
        }
    }
}

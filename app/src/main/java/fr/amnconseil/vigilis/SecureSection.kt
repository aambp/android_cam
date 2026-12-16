package fr.amnconseil.vigilis

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun SecureSection() {
    val ctx = LocalContext.current
    var display by remember { mutableStateOf(SecurePrefs.display(ctx)) }
    var warn by remember { mutableStateOf(SecurePrefs.warn(ctx)) }
    var root by remember { mutableStateOf(Root.cachedTrue) }
    var module by remember { mutableStateOf(Root.moduleInstalled(ctx)) }
    val rec = AppState.cam.value.recording

    DisposableEffect(Unit) { Root.check { root = it }; onDispose {} }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Capture sécurisée", fontWeight = FontWeight.Bold, fontSize = 14.sp)
        Text(
            if (root) "Root détecté" + if (module) " · module installé" else "Root détecté · module absent"
            else "Pas de root : la capture restera noire sur les applis protégées",
            fontSize = 12.sp,
            modifier = Modifier.padding(vertical = 4.dp)
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Affichage sécurisé (expérimental)", Modifier.weight(1f), fontSize = 13.sp)
            Switch(checked = display, enabled = !rec, onCheckedChange = {
                display = it; SecurePrefs.setDisplay(ctx, it)
                ctx.startService(Intent(ctx, OverlayService::class.java).setAction(OverlayService.ACTION_RELEASE))
            })
        }
        Text("Marque le display virtuel comme de confiance. Capte certains contenus protégés, reste noir sur le DRM. Relance la capture.",
            fontSize = 11.sp, modifier = Modifier.padding(bottom = 6.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Détecter le contenu protégé", Modifier.weight(1f), fontSize = 13.sp)
            Switch(checked = warn, onCheckedChange = { warn = it; SecurePrefs.setWarn(ctx, it) })
        }
        Text("Affiche un avertissement quand l'écran capturé est noir.", fontSize = 11.sp)
        TextButton(onClick = { Root.open(ctx) }, contentPadding = PaddingValues(0.dp)) {
            Text(if (module) "Ouvrir Enable Screenshot" else "Installer Enable Screenshot", fontSize = 13.sp)
        }
    }
}

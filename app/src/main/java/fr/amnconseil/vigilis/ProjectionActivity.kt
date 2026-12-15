package fr.amnconseil.vigilis

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/** Écran transparent qui demande l'autorisation de capture d'Android puis la transmet à la pastille. */
class ProjectionActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val i = Intent(this, OverlayService::class.java)
        if (r.resultCode == Activity.RESULT_OK && r.data != null)
            i.setAction(OverlayService.ACTION_PROJECTION).putExtra(OverlayService.EXTRA_CODE, r.resultCode).putExtra(OverlayService.EXTRA_DATA, r.data)
        else i.setAction(OverlayService.ACTION_PROJECTION_DENIED)
        try { startService(i) } catch (_: Exception) {}
        finish(); overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            // Toujours « tout l'écran » : en mode « une seule appli », Android signale l'enregistrement à l'appli filmée (TikTok, X…)
            val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else mpm.createScreenCaptureIntent()
            launcher.launch(i)
        }
    }
}

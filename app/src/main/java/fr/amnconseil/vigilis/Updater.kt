package fr.amnconseil.vigilis

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** version.json : {"versionCode":12,"versionName":"1.0.12","apkUrl":"https://…/Vigilis.apk","notes":"…"} */
object Updater {
    fun check(a: Activity, manual: Boolean = false) = Thread {
        try {
            val j = JSONObject(get(BuildConfig.UPDATE_URL))
            val code = j.getInt("versionCode")
            a.runOnUiThread {
                if (code > BuildConfig.VERSION_CODE) AlertDialog.Builder(a)
                    .setTitle("Mise à jour ${j.optString("versionName")} disponible")
                    .setMessage(j.optString("notes", "Nouvelle version de Vigilis."))
                    .setPositiveButton("Installer") { _, _ -> download(a, j.getString("apkUrl")) }
                    .setNegativeButton("Plus tard", null).show()
                else if (manual) Toast.makeText(a, "Vigilis est à jour", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            if (manual) a.runOnUiThread { Toast.makeText(a, "Vérification impossible", Toast.LENGTH_SHORT).show() }
        }
    }.start()

    private fun get(u: String): String {
        var url = URL(u)
        repeat(5) {
            val c = (url.openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = 10000 }
            if (c.responseCode in 300..399) { url = URL(url, c.getHeaderField("Location")); c.disconnect() }
            else return c.inputStream.bufferedReader().use { it.readText() }
        }
        error("redirects")
    }

    private fun download(a: Activity, apkUrl: String) {
        if (Build.VERSION.SDK_INT >= 26 && !a.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(a, "Autorisez l'installation depuis Vigilis puis relancez", Toast.LENGTH_LONG).show()
            a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
            return
        }
        Toast.makeText(a, "Téléchargement…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val dir = File(a.getExternalFilesDir(null), "updates").apply { mkdirs() }
                val f = File(dir, "Vigilis.apk")
                var url = URL(apkUrl)
                var c: HttpURLConnection
                while (true) {
                    c = (url.openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false }
                    if (c.responseCode in 300..399) { url = URL(url, c.getHeaderField("Location")); c.disconnect() } else break
                }
                c.inputStream.use { i -> f.outputStream().use { i.copyTo(it) } }
                val uri = FileProvider.getUriForFile(a, "${a.packageName}.files", f)
                a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                a.runOnUiThread { Toast.makeText(a, "Échec du téléchargement", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }
}

package fr.amnconseil.vigilis

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import java.util.concurrent.TimeUnit

/** Réglages de la capture sécurisée, stockés à part de Prefs.kt. */
object SecurePrefs {
    @Volatile private var sp: SharedPreferences? = null

    private fun of(c: Context): SharedPreferences = sp
        ?: c.applicationContext.getSharedPreferences("vigilis_secure", Context.MODE_PRIVATE).also { sp = it }

    fun display(c: Context) = of(c).getBoolean("display", false)
    fun setDisplay(c: Context, v: Boolean) = of(c).edit().putBoolean("display", v).apply()

    fun warn(c: Context) = of(c).getBoolean("warn", true)
    fun setWarn(c: Context, v: Boolean) = of(c).edit().putBoolean("warn", v).apply()
}

/** Détection de root et accès au module Enable Screenshot. */
object Root {
    const val MODULE_PKG = "io.github.lsposed.disableflagsecure"

    @Volatile private var cached: Boolean? = null
    val cachedTrue: Boolean get() = cached == true

    /** Vérifie `su` hors du thread principal, puis rappelle le résultat. */
    fun check(cb: (Boolean) -> Unit) {
        cached?.let { cb(it); return }
        Thread {
            val ok = runCatching {
                val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor(3, TimeUnit.SECONDS)
                out.contains("uid=0")
            }.getOrDefault(false)
            cached = ok
            cb(ok)
        }.apply { isDaemon = true }.start()
    }

    fun moduleInstalled(c: Context): Boolean = runCatching {
        c.packageManager.getPackageInfo(MODULE_PKG, 0); true
    }.getOrDefault(false)

    fun open(c: Context) {
        val i = if (moduleInstalled(c))
            Intent("android.intent.action.MAIN")
                .addCategory("de.robv.android.xposed.category.MODULE_SETTINGS")
                .setPackage(MODULE_PKG)
        else Intent(Intent.ACTION_VIEW, Uri.parse("https://modules.lsposed.org/module/$MODULE_PKG"))
        runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

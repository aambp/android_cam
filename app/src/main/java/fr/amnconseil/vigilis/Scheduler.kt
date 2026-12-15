package fr.amnconseil.vigilis

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/** Démarrage programmé de la caméra (quotidien) + arrêt après la durée choisie. */
object Scheduler {
    const val START = "fr.amnconseil.vigilis.SCHED_START"
    const val STOP = "fr.amnconseil.vigilis.SCHED_STOP"

    private fun pi(c: Context, action: String) = PendingIntent.getBroadcast(c, action.hashCode(),
        Intent(c, AlarmReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun set(c: Context, at: Long, action: String) {
        val am = c.getSystemService(AlarmManager::class.java)
        val p = pi(c, action)
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, p)
    }

    fun apply(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        am.cancel(pi(c, START))
        if (!Prefs.schedOn) return
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, Prefs.schedHour); set(Calendar.MINUTE, Prefs.schedMin); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 5000) add(Calendar.DAY_OF_YEAR, 1)
        }
        set(c, cal.timeInMillis, START)
    }

    fun scheduleStop(c: Context) = set(c, System.currentTimeMillis() + Prefs.schedDuration * 60_000L, STOP)
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Prefs.init(c)
        when (i.action) {
            Scheduler.START -> {
                if (!AppState.cam.value.recording) RecordingService.start(c)
                Scheduler.scheduleStop(c)
                Scheduler.apply(c)
            }
            Scheduler.STOP -> RecordingService.stop(c)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Scheduler.apply(c)
                if (Prefs.bubbleBoot && Prefs.bubbleAuto) startBubble(c)
            }
        }
    }
}

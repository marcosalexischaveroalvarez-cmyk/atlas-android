package mx.atlas.app

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Recordatorios por hora que suenan aunque la app esté cerrada. */
object Reminders {
    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<ReminderWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("atlas-recordatorios", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Pide al servidor los próximos recordatorios y los programa a su hora. */
    suspend fun sync(ctx: Context) {
        if (Prefs.token.isBlank()) return
        val now = System.currentTimeMillis()
        val am = ctx.getSystemService(AlarmManager::class.java)
        for (r in Api.upcomingReminders()) {
            val at = runCatching { Instant.parse(r.second.replace(Regex("\\+00:00$"), "Z")).toEpochMilli() }.getOrNull() ?: continue
            val intent = Intent(ctx, ReminderReceiver::class.java).putExtra("id", r.first).putExtra("text", r.third)
            val pi = PendingIntent.getBroadcast(ctx, r.first.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (at <= now) ctx.sendBroadcast(intent.setPackage(ctx.packageName))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}

class ReminderWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { Reminders.sync(applicationContext) }
        runCatching { Geo.sync(applicationContext) }
        runCatching { Api.dailyIfDue() }.getOrNull()?.let { summary ->
            val ctx = applicationContext
            val open = android.app.PendingIntent.getActivity(
                ctx, 4, android.content.Intent(ctx, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
            ctx.getSystemService(NotificationManager::class.java).notify(
                7777,
                NotificationCompat.Builder(ctx, AtlasApp.CH_ALERT)
                    .setSmallIcon(R.drawable.ic_stat_atlas)
                    .setContentTitle("Su resumen del día, señor")
                    .setContentText(summary.take(120))
                    .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
            AtlasState.add(Line(false, summary, note = "Resumen del día"))
        }
        return Result.success()
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val text = intent.getStringExtra("text") ?: return
        val shown = ctx.getSharedPreferences("atlas_avisados", Context.MODE_PRIVATE)
        if (shown.getBoolean(id, false)) return
        shown.edit().putBoolean(id, true).apply()

        val open = PendingIntent.getActivity(
            ctx, 3, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        ctx.getSystemService(NotificationManager::class.java).notify(
            id.hashCode(),
            NotificationCompat.Builder(ctx, AtlasApp.CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat_atlas)
                .setContentTitle("Recordatorio de Atlas")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
        val dicho = "Señor, le recuerdo: $text"
        AtlasState.add(Line(false, dicho, note = "Recordatorio"))
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                Speaker.init(ctx.applicationContext)
                runCatching { Api.markReminder(id, "avisado") }
                runCatching { Speaker.say(ctx.applicationContext, dicho) }
            } finally {
                pending.finish()
            }
        }
    }
}

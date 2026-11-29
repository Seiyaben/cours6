package fr.coursadaptes.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Prévient par une notification quand un nouveau cours arrive depuis Firebase.
 * Firebase gratuit ne peut pas « pousser » de message : le téléphone vérifie lui-même,
 * environ toutes les 15 minutes (Android peut retarder la vérification pour économiser la batterie).
 */
object NewLessons {
    private const val CHANNEL = "nouveaux-cours"
    private const val WORK = "verif-nouveaux-cours"
    private const val PREFS = "notifications"

    fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("actif", true)
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("actif", on).apply()
        schedule(ctx)
    }

    /** Lance (ou arrête) la vérification périodique selon les réglages. */
    fun schedule(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        val shared = SyncConfig.from(runCatching {
            JSONObject(java.io.File(ctx.filesDir, "sync/config.json").readText())
        }.getOrNull()) != null
        if (!shared || !enabled(ctx)) { wm.cancelUniqueWork(WORK); return }
        val req = PeriodicWorkRequestBuilder<CheckWorker>(15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Appelé après une synchronisation avec les cours qui viennent d'arriver. */
    fun notify(ctx: Context, lessons: List<JSONObject>) {
        if (lessons.isEmpty() || !enabled(ctx)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Nouveaux cours", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val open = PendingIntent.getActivity(ctx, 2,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val name = { o: JSONObject ->
            val t = o.optString("titre").ifBlank { "Nouveau cours" }
            val m = o.optString("matiere")
            if (m.isBlank()) t else "$t ($m)"
        }
        val title = if (lessons.size == 1) "Nouveau cours disponible" else "${lessons.size} nouveaux cours disponibles"
        val text = lessons.joinToString(", ") { name(it) }
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(3, n) }
    }

    class CheckWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
        override fun doWork(): Result {
            if (!enabled(applicationContext)) return Result.success()
            SyncedStore(applicationContext) {}.syncNow()
            return Result.success()
        }
    }
}

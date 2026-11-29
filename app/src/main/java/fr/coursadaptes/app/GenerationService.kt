package fr.coursadaptes.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Suit la génération en cours. Le résultat est écrit dans un fichier :
 * on le retrouve même si l'application a été fermée pendant la génération.
 */
object Generation {
    @Volatile var listener: ((id: String, ok: Boolean, json: String) -> Unit)? = null
    @Volatile var progress: ((id: String, chars: Int) -> Unit)? = null
    @Volatile var running = false
        private set

    private fun file(ctx: Context) = File(ctx.filesDir, "generation.json")
    private fun requestFile(ctx: Context) = File(ctx.filesDir, "generation-demande.json")

    /** Lance la génération dans le service au premier plan. */
    fun start(ctx: Context, id: String, payload: String) {
        requestFile(ctx).writeText(JSONObject().put("id", id).put("payload", JSONObject(payload)).toString())
        file(ctx).writeText(JSONObject().put("id", id).put("etat", "en_cours").toString())
        val intent = Intent(ctx, GenerationService::class.java)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent) else ctx.startService(intent)
    }

    internal fun markRunning(v: Boolean) { running = v }
    internal fun request(ctx: Context): JSONObject? = runCatching { JSONObject(requestFile(ctx).readText()) }.getOrNull()

    internal fun finish(ctx: Context, id: String, ok: Boolean, json: String) {
        file(ctx).writeText(JSONObject().put("id", id).put("etat", if (ok) "termine" else "erreur").put("resultat", JSONObject(json)).toString())
        requestFile(ctx).delete()
        listener?.invoke(id, ok, json)
    }

    /** État pour la page : en_cours, termine (avec le résultat) ou erreur. Null s'il n'y a rien. */
    fun state(ctx: Context): JSONObject? = runCatching { JSONObject(file(ctx).readText()) }.getOrNull()
        ?.also { if (it.optString("etat") == "en_cours" && !running) it.put("etat", "interrompu") }

    fun clear(ctx: Context) { file(ctx).delete() }
}

/**
 * Service au premier plan : la génération continue si on change d'application
 * ou si l'écran se verrouille. Une notification montre l'avancement.
 */
class GenerationService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val notif = build("Claude travaille…", "Tu peux changer d'application.", true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_RUNNING, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_RUNNING, notif)

        if (Generation.running) return START_NOT_STICKY
        val req = Generation.request(this)
        if (req == null) { stopSelf(); return START_NOT_STICKY }
        Generation.markRunning(true)

        val wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MesCours:generation")
            .apply { acquire(20 * 60 * 1000L) }

        thread(name = "generation") {
            val id = req.optString("id")
            // Textes de la notification selon le travail demandé : cours, correction de devoir ou tri de photos.
            val kind = req.optJSONObject("payload")?.optString("kind", "cours") ?: "cours"
            val running = when (kind) { "devoir" -> "Correction du devoir en cours…"; "nouveau-devoir" -> "Préparation du devoir en cours…"; "tri" -> "Claude range les photos…"; else -> "Création du cours en cours…" }
            val doneTitle = when (kind) { "devoir" -> "La correction est prête"; "nouveau-devoir" -> "Le devoir est prêt"; "tri" -> "Les photos sont rangées"; else -> "Le cours est prêt" }
            val doneText = when (kind) { "devoir" -> "Touche pour la lire."; "nouveau-devoir" -> "Touche pour le voir."; "tri" -> "Touche pour vérifier le regroupement."; else -> "Touche pour le relire et l'enregistrer." }
            val failTitle = when (kind) { "devoir" -> "La correction a échoué"; "nouveau-devoir" -> "La préparation du devoir a échoué"; "tri" -> "Le rangement des photos a échoué"; else -> "La création du cours a échoué" }
            notify(NOTIF_RUNNING, build(running, "Tu peux changer d'application.", true))
            try {
                val key = Secrets(this).apiKey ?: throw ClaudeError("no_key", "Pas de clé API")
                val p = req.getJSONObject("payload")
                val msgs = p.getJSONArray("messages")
                val turns = (0 until msgs.length()).map { i ->
                    val m = msgs.getJSONObject(i)
                    Turn(m.optString("role", "user"), m.optString("content", ""))
                }
                val imgs = p.optJSONArray("images") ?: JSONArray()
                val photos = (0 until imgs.length()).map { i ->
                    val o = imgs.getJSONObject(i)
                    Photo(o.optString("mediaType", "image/jpeg"), o.getString("data"))
                }
                // Plafond de coût : on estime la taille de l'entrée (environ 3 caractères par jeton, 1 600 jetons par photo).
                val maxEuros = p.optDouble("maxEuros", 0.30)
                val inputEstimate = turns.sumOf { it.text.length } / 3L + photos.size * 1600L
                val maxTokens = ClaudeService.maxTokensFor(maxEuros, inputEstimate)
                if (maxTokens < 4000) throw ClaudeError("budget", "Le plafond de coût est trop bas pour cette demande (environ ${"%.2f".format(ClaudeService.costEuros(inputEstimate, 4000))} € minimum).")

                var last = 0L
                val r = ClaudeService(key).generate(turns, photos, maxTokens) { n ->
                    val now = System.currentTimeMillis()
                    if (now - last > 1500) {
                        last = now
                        Generation.progress?.invoke(id, n)
                        notify(NOTIF_RUNNING, build(running, "$n caractères écrits", true))
                    }
                }
                val cost = ClaudeService.costEuros(r.inputTokens, r.outputTokens)
                val json = JSONObject().put("text", r.text).put("truncated", r.truncated)
                    .put("inputTokens", r.inputTokens).put("outputTokens", r.outputTokens).put("coutEuros", cost)
                Generation.finish(this, id, true, json.toString())
                notify(NOTIF_DONE, build(doneTitle, doneText, false))
            } catch (e: ClaudeError) {
                Generation.finish(this, id, false, JSONObject().put("code", e.code).put("message", e.message ?: "").toString())
                notify(NOTIF_DONE, build(failTitle, e.message ?: "Ouvre l'application pour voir le détail.", false))
            } catch (e: Exception) {
                val msg = e.javaClass.simpleName + (e.message?.let { " : $it" } ?: "")
                Generation.finish(this, id, false, JSONObject().put("code", "error").put("message", msg).toString())
                notify(NOTIF_DONE, build(failTitle, "Ouvre l'application pour voir le détail.", false))
            } finally {
                Generation.markRunning(false)
                runCatching { if (wake.isHeld) wake.release() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Création des cours", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun build(title: String, text: String, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setContentIntent(open)
            .build()
    }

    private fun notify(id: Int, n: Notification) {
        runCatching { getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    companion object {
        const val CHANNEL = "generation"
        const val NOTIF_RUNNING = 1
        const val NOTIF_DONE = 2
    }
}

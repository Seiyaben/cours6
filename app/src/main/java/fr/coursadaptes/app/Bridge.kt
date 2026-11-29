package fr.coursadaptes.app

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Pont entre la page (JavaScript) et Android. Exposé dans la page sous le nom « Android ».
 * Les appels longs (Claude, voix) répondent plus tard via window.__bridge.done(id, ok, valeur).
 */
class Bridge(
    private val activity: MainActivity,
    private val webView: WebView,
    private val store: SyncedStore,
    private val secrets: Secrets,
) {
    private val worker = Executors.newSingleThreadExecutor()
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    init {
        tts = TextToSpeech(activity) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setLanguage(Locale.FRANCE)
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { utteranceId?.let { done(it, true, "\"ok\"") } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { utteranceId?.let { done(it, false, err("error", "voix")) } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { utteranceId?.let { done(it, false, err("viewer_stopped", "arrêt")) } }
        })
    }

    fun shutdown() { tts?.shutdown(); worker.shutdownNow() }

    // ---------- Données ----------
    @JavascriptInterface fun dbList(collection: String): String = store.list(collection).toString()
    @JavascriptInterface fun dbGet(path: String): String = store.get(path)?.toString() ?: "null"
    @JavascriptInterface fun dbSet(path: String, json: String) = store.set(path, JSONObject(json))
    @JavascriptInterface fun dbAdd(collection: String, json: String): String = store.add(collection, JSONObject(json))
    @JavascriptInterface fun dbDelete(path: String) = store.delete(path)

    // ---------- Partage entre téléphones (Firebase) ----------
    @JavascriptInterface fun syncStatus(): String = store.status().toString()
    @JavascriptInterface
    fun syncConfigure(id: String, json: String) {
        worker.execute {
            try { done(id, true, store.configure(json).toString()) }
            catch (e: Exception) { done(id, false, err("sync", e.message ?: "Connexion impossible")) }
        }
    }
    @JavascriptInterface
    fun syncNow(id: String) {
        worker.execute { store.syncNow(); done(id, true, store.status().toString()) }
    }
    fun syncInBackground() { worker.execute { store.syncNow() } }
    fun notifyChanged() = js("window.__bridge&&window.__bridge.changed&&window.__bridge.changed()")

    // ---------- Clé API ----------
    @JavascriptInterface fun hasApiKey(): Boolean = secrets.apiKey != null
    @JavascriptInterface fun setApiKey(key: String) { secrets.apiKey = key.trim().ifBlank { null } }

    // ---------- Claude ----------
    @JavascriptInterface
    fun sample(id: String, payload: String) {
        worker.execute {
            try {
                val key = secrets.apiKey ?: throw ClaudeError("no_key", "Pas de clé API")
                val p = JSONObject(payload)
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
                var last = 0L
                val raw = ClaudeService(key).generate(turns, photos) { n ->
                    val now = System.currentTimeMillis()
                    if (now - last > 400) { last = now; js("window.__bridge&&window.__bridge.progress(${JSONObject.quote(id)},$n)") }
                }
                val truncated = raw.endsWith("\u0000TRUNCATED")
                val text = raw.removeSuffix("\u0000TRUNCATED")
                done(id, true, JSONObject().put("text", text).put("truncated", truncated).toString())
            } catch (e: ClaudeError) {
                done(id, false, err(e.code, e.message ?: ""))
            } catch (e: Exception) {
                done(id, false, err("error", e.javaClass.simpleName + (e.message?.let { " : $it" } ?: "")))
            }
        }
    }

    // ---------- Voix ----------
    @JavascriptInterface fun ttsAvailable(): Boolean = ttsReady
    @JavascriptInterface
    fun ttsSpeak(id: String, text: String, rate: Float) {
        val engine = tts
        if (engine == null || !ttsReady) { done(id, false, err("unavailable", "voix indisponible")); return }
        engine.setSpeechRate(rate.coerceIn(0.5f, 1.5f))
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
    }
    @JavascriptInterface fun ttsStop() { tts?.stop() }

    // ---------- Fichiers ----------
    @JavascriptInterface fun saveFile(name: String, text: String) { activity.runOnUiThread { activity.saveTextFile(name, text) } }

    // ---------- Outils ----------
    private fun err(code: String, message: String) = JSONObject().put("code", code).put("message", message).toString()
    private fun done(id: String, ok: Boolean, json: String) =
        js("window.__bridge&&window.__bridge.done(${JSONObject.quote(id)},$ok,${JSONObject.quote(json)})")
    private fun js(code: String) = webView.post { webView.evaluateJavascript(code, null) }
}

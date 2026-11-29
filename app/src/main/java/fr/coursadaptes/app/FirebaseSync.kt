package fr.coursadaptes.app

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Réglages du partage Firebase (projet, clé web, et compte parent facultatif). */
data class SyncConfig(val projectId: String, val webKey: String, val email: String, val password: String) {
    fun toJson(): JSONObject = JSONObject().put("projectId", projectId).put("webKey", webKey).put("email", email).put("password", password)
    companion object {
        fun from(o: JSONObject?): SyncConfig? = o?.let {
            val p = it.optString("projectId").trim(); val k = it.optString("webKey").trim()
            if (p.isEmpty() || k.isEmpty()) null else SyncConfig(p, k, it.optString("email").trim(), it.optString("password"))
        }
    }
}

class SyncError(message: String) : Exception(message)

/**
 * Accès à Firestore et Firebase Auth par leur API REST (pas besoin de google-services.json).
 * Chaque document est rangé comme { json: "<le document en texte>", createdAt: nombre },
 * car Firestore n'accepte pas les tableaux de tableaux utilisés par les cours.
 */
class FirebaseApi(private val cfg: SyncConfig, private val tokens: File) {
    private val http = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val base get() = "https://firestore.googleapis.com/v1/projects/${cfg.projectId}/databases/(default)/documents"

    val isParent: Boolean get() = cfg.email.isNotEmpty()

    // ---------- Connexion ----------
    private var idToken: String? = null
    private var expiresAt = 0L

    @Synchronized private fun token(): String {
        val now = System.currentTimeMillis()
        idToken?.let { if (now < expiresAt - 60_000) return it }
        val saved = runCatching { JSONObject(tokens.readText()) }.getOrNull()
        val sameAccount = saved?.optString("account") == accountKey()
        val refresh = if (sameAccount) saved?.optString("refreshToken")?.takeIf { it.isNotEmpty() } else null
        val res = if (refresh != null) {
            runCatching { post("https://securetoken.googleapis.com/v1/token?key=${cfg.webKey}",
                JSONObject().put("grant_type", "refresh_token").put("refresh_token", refresh)) }
                .map { JSONObject().put("idToken", it.getString("id_token")).put("refreshToken", it.getString("refresh_token")).put("expiresIn", it.optString("expires_in", "3600")) }
                .getOrElse { signIn() }
        } else signIn()
        idToken = res.getString("idToken")
        expiresAt = now + (res.optString("expiresIn", "3600").toLongOrNull() ?: 3600L) * 1000
        tokens.writeText(JSONObject().put("account", accountKey()).put("refreshToken", res.getString("refreshToken")).toString())
        return idToken!!
    }

    private fun accountKey() = cfg.projectId + "|" + cfg.email
    private fun signIn(): JSONObject =
        if (isParent) post("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=${cfg.webKey}",
            JSONObject().put("email", cfg.email).put("password", cfg.password).put("returnSecureToken", true))
        else post("https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${cfg.webKey}",
            JSONObject().put("returnSecureToken", true))

    // ---------- Documents ----------
    fun list(collection: String): List<Pair<String, JSONObject>> {
        val out = mutableListOf<Pair<String, JSONObject>>()
        var page: String? = null
        do {
            val url = "$base/$collection?pageSize=300" + (page?.let { "&pageToken=$it" } ?: "")
            val res = send(Request.Builder().url(url).get())
            val docs = res.optJSONArray("documents") ?: JSONArray()
            for (i in 0 until docs.length()) {
                val d = docs.getJSONObject(i)
                val id = d.getString("name").substringAfterLast("/")
                val raw = d.optJSONObject("fields")?.optJSONObject("json")?.optString("stringValue")
                raw?.let { runCatching { out += id to JSONObject(it) } }
            }
            page = res.optString("nextPageToken").takeIf { it.isNotEmpty() }
        } while (page != null)
        return out
    }

    fun get(path: String): JSONObject? = try {
        val d = send(Request.Builder().url("$base/$path").get())
        d.optJSONObject("fields")?.optJSONObject("json")?.optString("stringValue")?.let { JSONObject(it) }
    } catch (e: NotFound) { null }

    fun set(path: String, data: JSONObject) {
        val body = JSONObject().put("fields", JSONObject()
            .put("json", JSONObject().put("stringValue", data.toString()))
            .put("createdAt", JSONObject().put("integerValue", data.optLong("createdAt", System.currentTimeMillis()).toString())))
        send(Request.Builder().url("$base/$path").patch(body.toString().toRequestBody(jsonType)))
    }

    fun delete(path: String) { try { send(Request.Builder().url("$base/$path").delete()) } catch (_: NotFound) {} }

    /** Vérifie que la connexion marche (connexion + lecture des cours). */
    fun check(): String { token(); list("cours"); return if (isParent) "parent" else "lecture" }

    // ---------- HTTP ----------
    private class NotFound : Exception()

    private fun send(b: Request.Builder): JSONObject {
        val req = b.header("Authorization", "Bearer ${token()}").build()
        http.newCall(req).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (r.code == 404) throw NotFound()
            if (r.code == 401 || r.code == 403) {
                idToken = null
                throw SyncError(if (isParent) "Accès refusé par Firebase. Vérifie les règles et l'adresse e-mail du parent."
                                else "Accès refusé par Firebase. Vérifie que la connexion anonyme est activée.")
            }
            if (!r.isSuccessful) throw SyncError("Firebase a répondu ${r.code}")
            return if (txt.isBlank()) JSONObject() else JSONObject(txt)
        }
    }

    private fun post(url: String, body: JSONObject): JSONObject {
        val req = Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).build()
        http.newCall(req).execute().use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(txt).getJSONObject("error").getString("message") }.getOrDefault("code ${r.code}")
                throw SyncError(when {
                    msg.contains("INVALID_LOGIN_CREDENTIALS") || msg.contains("INVALID_PASSWORD") || msg.contains("EMAIL_NOT_FOUND") -> "E-mail ou mot de passe du compte parent incorrect."
                    msg.contains("ADMIN_ONLY_OPERATION") || msg.contains("OPERATION_NOT_ALLOWED") -> "Active la connexion anonyme et la connexion par e-mail dans Firebase Authentication."
                    msg.contains("API key not valid") || msg.contains("API_KEY_INVALID") -> "La clé web Firebase n'est pas valide."
                    else -> "Connexion Firebase impossible ($msg)."
                })
            }
            return JSONObject(txt)
        }
    }
}

/**
 * Stockage utilisé par l'application : tout est lu depuis le téléphone (rapide, marche hors ligne),
 * et les cours, retours et réglages de l'agent sont recopiés depuis et vers Firebase en arrière-plan.
 * Le mot de passe de l'Espace parent (config/admin) reste toujours sur le téléphone.
 */
class SyncedStore(private val context: Context, private val onChange: () -> Unit) : Store {
    companion object {
        /** Un seul verrou pour l'application et la vérification en arrière-plan. */
        val LOCK = Any()
    }
    private val local = LocalStore(context.filesDir)
    private val dir = File(context.filesDir, "sync").apply { mkdirs() }
    private val cfgFile = File(dir, "config.json")
    private val pendingFile = File(dir, "pending.json")
    private val tokensFile = File(dir, "tokens.json")
    private val seenFile = File(dir, "cours-vus.json")
    private var api: FirebaseApi? = null
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastSync: Long = 0L
        private set

    init { config()?.let { api = FirebaseApi(it, tokensFile) } }

    private fun shared(path: String) = path.startsWith("cours/") || path.startsWith("retours/") || path == "config/agent" || path.startsWith("profil/") || path.startsWith("devoirs/")
    fun config(): SyncConfig? = SyncConfig.from(runCatching { JSONObject(cfgFile.readText()) }.getOrNull())

    // ---------- Store ----------
    override fun list(collection: String) = local.list(collection)
    override fun get(path: String) = local.get(path)
    override fun set(path: String, data: JSONObject) { local.set(path, data); if (shared(path)) queue("set", path, data) }
    override fun add(collection: String, data: JSONObject): String {
        val id = local.add(collection, data)
        if (shared("$collection/$id")) queue("set", "$collection/$id", data)
        return id
    }
    override fun delete(path: String) { local.delete(path); if (shared(path)) queue("delete", path, null) }

    // ---------- Réglages ----------
    /** Enregistre la configuration et teste la connexion. Renvoie un état lisible. */
    fun configure(json: String): JSONObject {
        val cfg = SyncConfig.from(JSONObject(json))
        if (cfg == null) {
            cfgFile.delete(); tokensFile.delete(); api = null; lastError = null
            return status()
        }
        tokensFile.delete()
        val candidate = FirebaseApi(cfg, tokensFile)
        candidate.check()               // lève SyncError si la connexion échoue
        cfgFile.writeText(cfg.toJson().toString())
        api = candidate
        if (candidate.isParent) {
            // Premier branchement du téléphone du parent : on envoie les cours déjà présents sur ce téléphone.
            val rows = local.list("cours")
            for (i in 0 until rows.length()) {
                val r = rows.getJSONObject(i)
                queue("set", "cours/" + r.getString("id"), r.getJSONObject("data"))
            }
            local.get("config/agent")?.let { queue("set", "config/agent", it) }
        }
        syncNow()
        return status()
    }

    fun status(): JSONObject {
        val c = config()
        return JSONObject()
            .put("actif", c != null)
            .put("projectId", c?.projectId ?: "")
            .put("parent", c?.email?.isNotEmpty() == true)
            .put("email", c?.email ?: "")
            .put("derniereSynchro", lastSync)
            .put("erreur", lastError ?: "")
            .put("enAttente", pending().length())
    }

    // ---------- Synchronisation ----------
    private fun pending(): JSONArray = synchronized(LOCK) { runCatching { JSONArray(pendingFile.readText()) }.getOrDefault(JSONArray()) }
    private fun queue(op: String, path: String, data: JSONObject?) { synchronized(LOCK) {
        if (api == null) return
        val p = pending()
        p.put(JSONObject().put("op", op).put("path", path).put("data", data ?: JSONObject.NULL))
        pendingFile.writeText(p.toString())
    } }

    /** Envoie les changements en attente, puis recopie les données de Firebase sur le téléphone. */
    fun syncNow() { synchronized(LOCK) { syncLocked() } }

    private fun syncLocked() {
        val a = api ?: return
        try {
            // 1. Envoyer ce qui a été fait sur ce téléphone.
            val p = pending()
            val left = JSONArray()
            var failed = false
            var devoirsRefused = false
            for (i in 0 until p.length()) {
                val o = p.getJSONObject(i)
                if (failed) { left.put(o); continue }
                try {
                    if (o.getString("op") == "delete") a.delete(o.getString("path"))
                    else a.set(o.getString("path"), o.getJSONObject("data"))
                } catch (e: Exception) {
                    // Un lecteur (téléphone de l'enfant) ne peut pas modifier les cours : on abandonne ces changements-là.
                    if (e is SyncError && !a.isParent && !o.getString("path").startsWith("retours/")) continue
                    // Le prénom (profil/) demande les nouvelles règles Firebase : s'il est refusé, on n'insiste pas.
                    if (e is SyncError && o.getString("path").startsWith("profil/")) continue
                    // Devoir refusé (règles Firebase pas encore à jour) : on le garde en attente sans bloquer les cours.
                    if (e is SyncError && o.getString("path").startsWith("devoirs/")) {
                        if (a.isParent) { left.put(o); devoirsRefused = true }
                        continue
                    }
                    failed = true; left.put(o); lastError = e.message
                }
            }
            pendingFile.writeText(left.toString())
            if (failed) return

            // 2. Recopier les cours (et, pour le parent, les retours et les réglages).
            val remoteCours = a.list("cours")
            val before = local.list("cours").let { r -> (0 until r.length()).map { r.getJSONObject(it).getString("id") }.toSet() }
            mirror("cours", remoteCours)
            announceNew(remoteCours, before)
            // Les devoirs corrigés (ignorés si les règles Firebase ne les autorisent pas encore).
            runCatching { a.list("devoirs") }.getOrNull()?.let { mirror("devoirs", it) }
            // Le prénom de l'enfant, affiché sur l'accueil (ignoré si les règles Firebase ne l'autorisent pas encore).
            runCatching { a.get("profil/enfant") }.getOrNull()?.let { local.set("profil/enfant", it) }
            if (a.isParent) {
                mirror("retours", a.list("retours"))
                a.get("config/agent")?.let { local.set("config/agent", it) }
            }
            lastError = if (devoirsRefused) "les devoirs corrigés ne sont pas encore partagés : recolle les règles Firebase à jour (fichier firestore.rules)." else null
            lastSync = System.currentTimeMillis()
            onChange()
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * Repère les cours arrivés depuis la dernière synchronisation et prévient par une notification.
     * La toute première fois, on mémorise seulement les cours présents, sans notifier.
     */
    private fun announceNew(remote: List<Pair<String, JSONObject>>, alreadyHere: Set<String>) {
        val first = !seenFile.exists()
        val seen = runCatching { JSONArray(seenFile.readText()) }.getOrDefault(JSONArray())
            .let { arr -> (0 until arr.length()).map { arr.getString(it) }.toSet() }
        // Un cours créé sur ce téléphone était déjà là : pas de notification pour lui.
        val fresh = remote.filter { it.first !in seen && it.first !in alreadyHere }
        seenFile.writeText(JSONArray(remote.map { it.first }).toString())
        if (!first && fresh.isNotEmpty()) NewLessons.notify(context, fresh.map { it.second })
    }

    private fun mirror(collection: String, remote: List<Pair<String, JSONObject>>) {
        val keep = pending().let { p -> (0 until p.length()).map { p.getJSONObject(it).getString("path") }.toSet() }
        val remoteIds = remote.map { it.first }.toSet()
        val localRows = local.list(collection)
        for (i in 0 until localRows.length()) {
            val id = localRows.getJSONObject(i).getString("id")
            if (id !in remoteIds && "$collection/$id" !in keep) local.delete("$collection/$id")
        }
        remote.forEach { (id, data) -> local.set("$collection/$id", data) }
    }
}

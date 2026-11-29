package fr.coursadaptes.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Stockage des données de la page (cours, réglages, retours).
 * Chemins comme dans la page : "cours/abc" = document "abc" de la collection "cours".
 */
interface Store {
    fun list(collection: String): JSONArray      // [{id, data}]
    fun get(path: String): JSONObject?
    fun set(path: String, data: JSONObject)
    fun add(collection: String, data: JSONObject): String
    fun delete(path: String)
}

/** Stockage sur le téléphone : un fichier JSON par document, dans la mémoire privée de l'application. */
class LocalStore(root: File) : Store {
    private val base = File(root, "donnees").apply { mkdirs() }

    private fun safe(segment: String) = segment.replace(Regex("[^A-Za-z0-9_\\-.]"), "_")
    private fun dir(collection: String) = File(base, collection.split("/").joinToString(File.separator) { safe(it) })
    private fun file(path: String): File {
        val parts = path.split("/")
        require(parts.size >= 2 && parts.size % 2 == 0) { "Chemin de document invalide : $path" }
        return File(dir(parts.dropLast(1).joinToString("/")), safe(parts.last()) + ".json")
    }

    @Synchronized override fun list(collection: String): JSONArray {
        val out = JSONArray()
        dir(collection).listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach { f ->
            runCatching { out.put(JSONObject().put("id", f.name.removeSuffix(".json")).put("data", JSONObject(f.readText()))) }
        }
        return out
    }

    @Synchronized override fun get(path: String): JSONObject? =
        file(path).takeIf { it.exists() }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    @Synchronized override fun set(path: String, data: JSONObject) {
        val f = file(path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(data.toString())
        tmp.renameTo(f)
    }

    @Synchronized override fun add(collection: String, data: JSONObject): String {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        set("$collection/$id", data)
        return id
    }

    @Synchronized override fun delete(path: String) { file(path).delete() }
}

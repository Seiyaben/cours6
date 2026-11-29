package fr.coursadaptes.app

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Au tout premier lancement, ajoute le cours d'exemple « Le cycle de l'eau ». */
object Examples {
    fun seedIfNeeded(context: Context) {
        val flag = File(context.filesDir, "exemples-ajoutes")
        if (flag.exists()) return
        runCatching {
            val text = context.assets.open("exemple-cycle-eau.json").bufferedReader().use { it.readText() }
            LocalStore(context.filesDir).set("cours/exemple-cycle-eau", JSONObject(text))
        }
        flag.writeText("1")
    }
}

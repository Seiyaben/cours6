package fr.coursadaptes.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** La clé API Claude, chiffrée avec le Keystore Android. Jamais affichée, jamais dans le code. */
class Secrets(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "secrets",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var apiKey: String?
        get() = prefs.getString("api_key", null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().apply { if (value.isNullOrBlank()) remove("api_key") else putString("api_key", value) }.apply()
        }
}

package app.hermes.hands

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/** Webhook records hold a shared secret, so they use the same encrypted preferences as the client credentials. */
internal object WebhookStorage {
    fun encrypted(context: Context): SharedPreferences = EncryptedSharedPreferences.create(
        HandsEventEngine.PREFS_WEBHOOKS, MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC), context,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    /**
     * Moves webhooks saved in plain preferences (earlier builds) into [target], then wipes the plain copy so no secret is
     * left readable. Nothing is dropped here: a stored address that no longer passes [WebhookPolicy] is listed as blocked
     * and never receives an event. The plain copy is only cleared once the encrypted copy is committed.
     */
    fun migrateLegacy(context: Context, target: SharedPreferences) {
        val legacy = context.getSharedPreferences(HandsEventEngine.PREFS_WEBHOOKS_LEGACY, Context.MODE_PRIVATE)
        val rows = legacy.all.filterValues { it is String }
        if (rows.isEmpty()) return
        val editor = target.edit()
        rows.forEach { (id, raw) -> if (!target.contains(id)) editor.putString(id, raw as String) }
        if (editor.commit()) legacy.edit().clear().commit()
    }
}

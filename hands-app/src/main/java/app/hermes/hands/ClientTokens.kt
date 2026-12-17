package app.hermes.hands

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Only token digests are retained. Revocation invalidates every associated lease. */
class ClientTokens(context: Context) {
    data class Client(val id: String, val label: String)

    /** A new credential, plus the clients it replaced (same calling package). */
    data class Issued(val client: Client, val token: String, val replaced: List<Client>)

    private val registry = ClientRegistry(EncryptedSharedPreferences.create("hands.clients", MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
        context, EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM))
    val revision: StateFlow<Long> get() = registry.revision

    fun issue(label: String): Pair<Client, String> = issueFor(label, null).let { it.client to it.token }

    /** Removes the given clients (used after a replacement has been confirmed). */
    fun revokeAll(clientIds: Collection<String>) = registry.revoke(clientIds)

    /**
     * Issues a credential. When [callerPackage] is known, every earlier client issued to the same package is removed in
     * the same commit, so re-approving an app replaces its access instead of piling up another valid token. With
     * [replaceExisting] false the earlier clients are only reported in [Issued.replaced] and stay valid until the caller
     * removes them, so a cancelled approval can still undo the new credential without losing the old one.
     */
    fun issueFor(label: String, callerPackage: String?, replaceExisting: Boolean = true): Issued =
        registry.issueFor(label, callerPackage, replaceExisting)
    fun authenticate(token: String): Client? = registry.authenticate(token)
    fun clients(): List<Client> = registry.clients()
    fun revokeAll() = registry.revokeAll()
    fun revoke(clientId: String) = registry.revoke(clientId)
}

/** The credential table behind [ClientTokens], over any [SharedPreferences] (encrypted on a phone, plain in tests). */
internal class ClientRegistry(private val prefs: SharedPreferences) {
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision

    @Synchronized fun issueFor(label: String, callerPackage: String?, replaceExisting: Boolean = true): ClientTokens.Issued {
        val replaced = mutableListOf<ClientTokens.Client>()
        val editor = prefs.edit()
        if (callerPackage != null) prefs.all.forEach { (key, value) ->
            val row = runCatching { JSONObject(value as String) }.getOrNull() ?: return@forEach
            if (row.optString("package") == callerPackage) {
                if (replaceExisting) editor.remove(key)
                replaced += ClientTokens.Client(row.getString("id"), row.optString("label"))
            }
        }
        check(prefs.all.size - replaced.size < 32) { "Revoke an existing client before adding another." }
        val client = ClientTokens.Client(UUID.randomUUID().toString(), label.take(100))
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        val row = JSONObject().put("id", client.id).put("label", client.label)
        if (callerPackage != null) row.put("package", callerPackage)
        check(editor.putString(digest(token), row.toString()).commit()) { "Could not save the client credential." }
        _revision.value++
        return ClientTokens.Issued(client, token, replaced)
    }

    @Synchronized fun authenticate(token: String): ClientTokens.Client? {
        if (!token.matches(Regex("[A-Za-z0-9_-]{43}"))) return null
        return prefs.getString(digest(token), null)?.let { raw ->
            runCatching { JSONObject(raw).let { ClientTokens.Client(it.getString("id"), it.getString("label")) } }.getOrNull()
        }
    }

    @Synchronized fun clients(): List<ClientTokens.Client> = prefs.all.values.mapNotNull { raw ->
        runCatching { JSONObject(raw as String).let { ClientTokens.Client(it.getString("id"), it.getString("label")) } }.getOrNull()
    }
    @Synchronized fun revokeAll() { check(prefs.edit().clear().commit()); _revision.value++ }
    @Synchronized fun revoke(clientId: String) = revoke(listOf(clientId))
    @Synchronized fun revoke(clientIds: Collection<String>) {
        val editor = prefs.edit()
        prefs.all.forEach { (key, value) ->
            if (runCatching { JSONObject(value as String).optString("id") in clientIds }.getOrDefault(false)) editor.remove(key)
        }
        check(editor.commit()) { "Could not revoke the client credential." }
        _revision.value++
    }

    private fun digest(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

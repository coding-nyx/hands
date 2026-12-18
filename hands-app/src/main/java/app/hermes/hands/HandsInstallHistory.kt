package app.hermes.hands

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class InstallHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val packageName: String = "",
    val appLabel: String = "",
    val versionName: String = "",
    val versionCode: Long = 0L,
    val source: String = "",
    val mode: String = "",
    val clientLabel: String = "",
    val success: Boolean = false,
    val silent: Boolean = false,
    val splitCount: Int = 0,
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("timestamp_ms", timestampMs)
        .put("package", packageName)
        .put("app_label", appLabel)
        .put("version_name", versionName)
        .put("version_code", versionCode)
        .put("source", source)
        .put("mode", mode)
        .put("client", clientLabel)
        .put("success", success)
        .put("silent", silent)
        .put("split_count", splitCount)
        .also { obj ->
            errorCode?.let { obj.put("error_code", it) }
            errorMessage?.let { obj.put("error_message", it) }
        }

    companion object {
        fun fromJson(obj: JSONObject): InstallHistoryEntry = InstallHistoryEntry(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
            timestampMs = obj.optLong("timestamp_ms", 0L),
            packageName = obj.optString("package"),
            appLabel = obj.optString("app_label"),
            versionName = obj.optString("version_name"),
            versionCode = obj.optLong("version_code", 0L),
            source = obj.optString("source"),
            mode = obj.optString("mode"),
            clientLabel = obj.optString("client"),
            success = obj.optBoolean("success", false),
            silent = obj.optBoolean("silent", false),
            splitCount = obj.optInt("split_count", 0),
            errorCode = obj.optString("error_code").takeIf { it.isNotBlank() },
            errorMessage = obj.optString("error_message").takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Thread-safe persistent ring buffer (max 50 entries) of agent app installations for both
 * the Hands Android UI and `device.apps.install_history`.
 */
class HandsInstallHistory(
    private val storeFile: File,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    constructor(context: Context) : this(File(context.filesDir, "hands-install-history.json"))

    private val lock = Any()
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<List<InstallHistoryEntry>> = mutable

    fun record(entry: InstallHistoryEntry) {
        synchronized(lock) {
            val next = (listOf(entry) + mutable.value).take(maxEntries)
            mutable.value = next
            save(next)
        }
    }

    fun entries(limit: Int = maxEntries): List<InstallHistoryEntry> =
        mutable.value.take(limit.coerceIn(1, maxEntries))

    fun toJsonArray(limit: Int = maxEntries): JSONArray = JSONArray().apply {
        entries(limit).forEach { put(it.toJson()) }
    }

    fun clear() {
        synchronized(lock) {
            mutable.value = emptyList()
            runCatching { storeFile.delete() }
        }
    }

    private fun load(): List<InstallHistoryEntry> = runCatching {
        if (!storeFile.isFile) return emptyList()
        val arr = JSONArray(storeFile.readText(Charsets.UTF_8))
        buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(InstallHistoryEntry.fromJson(it)) }
            }
        }.take(maxEntries)
    }.getOrDefault(emptyList())

    private fun save(list: List<InstallHistoryEntry>) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
            val tmp = File(storeFile.parentFile, "${storeFile.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(storeFile)) {
                storeFile.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 50
    }
}

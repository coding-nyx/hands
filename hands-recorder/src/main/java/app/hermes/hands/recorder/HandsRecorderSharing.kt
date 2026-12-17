package app.hermes.hands.recorder

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

data class HandsRecorderSharingState(
    val enabled: Boolean = false,
    val clientId: String? = null,
    val detail: SharingDetailLevel = SharingDetailLevel.FULL_TRANSCRIPT,
    val includeCallTranscripts: Boolean = true,
    val allowAudioPull: Boolean = false,
    val retentionHours: Int = 24,
    val paused: Boolean = false,
    val consentVersion: Long = 0L,
    val pendingDeliveries: Int = 0,
    val message: String = "Transcript sharing is off.",
)

/**
 * Single-pinned-client consent & bounded passive transcript delivery engine.
 * Mirrors HandsNotifications' fail-closed contract: disabled by default, requires
 * local phone approval to enable/pin a client, pauses during private entry or pairing,
 * and revokes deliveries when consent/client changes.
 */
class HandsRecorderSharing internal constructor(
    context: Context,
    private val dao: RecorderDao,
    private val retentionManager: RecorderRetentionManager,
    private val retentionPolicyProvider: () -> RetentionPolicy,
    private val paused: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val prefs = context.getSharedPreferences("hands.recorder.sharing", Context.MODE_PRIVATE)
    private val monitor = Any()
    private val _state = MutableStateFlow(
        HandsRecorderSharingState(
            clientId = prefs.getString("client", null),
            detail = SharingDetailLevel.fromWire(prefs.getString("detail", SharingDetailLevel.FULL_TRANSCRIPT.wire))
                .let { if (it == SharingDetailLevel.OFF) SharingDetailLevel.FULL_TRANSCRIPT else it },
            includeCallTranscripts = prefs.getBoolean("include_calls", true),
            allowAudioPull = prefs.getBoolean("allow_audio_pull", false),
            retentionHours = prefs.getInt("retention_hours", 24).coerceIn(1, MAX_RETENTION_HOURS),
            consentVersion = prefs.getLong("consent_version", 0L).coerceAtLeast(0L),
        ),
    )
    val state: StateFlow<HandsRecorderSharingState> = _state

    init {
        refresh()
    }

    fun configureLocal(
        enabled: Boolean,
        clientId: String?,
        detail: SharingDetailLevel,
        includeCallTranscripts: Boolean,
        allowAudioPull: Boolean,
        retentionHours: Int,
    ) = synchronized(monitor) {
        require(retentionHours in 1..MAX_RETENTION_HOURS) { "bad_args" }
        require(clientId == null || clientId.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) { "bad_args" }
        require(!enabled || (!clientId.isNullOrBlank() && detail != SharingDetailLevel.OFF)) { "local_consent_required" }

        val nextVersion = _state.value.consentVersion + 1L
        _state.value = _state.value.copy(
            enabled = enabled,
            clientId = clientId,
            detail = if (detail == SharingDetailLevel.OFF && enabled) SharingDetailLevel.METADATA_ONLY else detail,
            includeCallTranscripts = includeCallTranscripts,
            allowAudioPull = allowAudioPull,
            retentionHours = retentionHours,
            consentVersion = nextVersion,
        )
        prefs.edit()
            .putString("client", clientId)
            .putString("detail", _state.value.detail.wire)
            .putBoolean("include_calls", includeCallTranscripts)
            .putBoolean("allow_audio_pull", allowAudioPull)
            .putInt("retention_hours", retentionHours)
            .putLong("consent_version", nextVersion)
            .apply()

        runBlocking {
            if (!enabled || clientId.isNullOrBlank()) dao.clearAllRemoteDeliveries()
            else dao.deleteOtherClientDeliveries(clientId)
        }
        refreshLocked()
    }

    fun onClientRevoked(revokedClientId: String) = synchronized(monitor) {
        if (_state.value.clientId == revokedClientId) {
            _state.value = _state.value.copy(
                enabled = false,
                clientId = null,
                consentVersion = _state.value.consentVersion + 1L,
            )
            prefs.edit()
                .remove("client")
                .putLong("consent_version", _state.value.consentVersion)
                .apply()
            runBlocking { dao.clearAllRemoteDeliveries() }
            refreshLocked()
        }
    }

    fun close() = synchronized(monitor) {
        _state.value = _state.value.copy(
            enabled = false,
            consentVersion = _state.value.consentVersion + 1L,
        )
        prefs.edit().putLong("consent_version", _state.value.consentVersion).apply()
        runBlocking { dao.clearAllRemoteDeliveries() }
        refreshLocked()
    }

    fun refresh() = synchronized(monitor) { refreshLocked() }

    fun isPassiveAllowed(clientId: String, action: String): Boolean = synchronized(monitor) {
        refreshLocked()
        val st = _state.value
        if (st.paused) return@synchronized false
        when (action) {
            "device.recorder.status" -> st.clientId == clientId
            "device.recorder.transcripts.list",
            "device.recorder.transcripts.search",
            "device.recorder.transcripts.ack" -> st.enabled && st.clientId == clientId && st.detail != SharingDetailLevel.OFF
            else -> false
        }
    }

    fun executePassive(
        clientId: String,
        action: String,
        args: JSONObject,
        runtimeStatus: RecorderRuntimeStatus,
        requirePermit: () -> Unit,
    ): JSONObject = synchronized(monitor) {
        requirePermit()
        refreshLocked()
        val st = _state.value
        check(!st.paused) { "recorder_sharing_paused" }
        check(st.clientId == clientId) { "local_consent_required" }
        if (action == "device.recorder.status") {
            return@synchronized ok(statusJson(runtimeStatus, st))
        }
        check(st.enabled && st.detail != SharingDetailLevel.OFF) { "local_consent_required" }

        val minTimeMs = now() - st.retentionHours * 3_600_000L
        return@synchronized when (action) {
            "device.recorder.transcripts.list" -> {
                val afterCursor = args.optLong("after_cursor", 0L).coerceAtLeast(0L)
                val limit = args.optInt("limit", 25).coerceIn(1, 50)
                val sinceMs = if (args.has("since_ms") && !args.isNull("since_ms")) args.optLong("since_ms") else null
                val sourceFilter = args.optString("source").takeIf { it in setOf("ambient", "scheduled", "call") }

                val (eventsArray, nextCursor, hasMore) = runBlocking {
                    syncDeliveriesLocked(st, minTimeMs)
                    val rows = dao.listPendingDeliveries(clientId, st.consentVersion, afterCursor, minTimeMs, limit + 1)
                    val trimmed = rows.take(limit)
                    val out = JSONArray()
                    var approxBytes = 0
                    var lastCursor = afterCursor
                    var truncatedBySize = false

                    for (delivery in trimmed) {
                        val bundle = dao.getRecordingBundle(delivery.recordingId) ?: continue
                        if (sinceMs != null && bundle.recording.endedAtMs < sinceMs) continue
                        if (sourceFilter != null && bundle.recording.source != sourceFilter) continue
                        val payload = serializeBundle(delivery, bundle, st.detail)
                        val serializedSize = payload.toString().toByteArray(Charsets.UTF_8).size
                        if (out.length() > 0 && approxBytes + serializedSize > MAX_PAGE_BYTES) {
                            truncatedBySize = true
                            break
                        }
                        approxBytes += serializedSize
                        out.put(payload)
                        lastCursor = delivery.cursor
                    }
                    Triple(out, lastCursor, rows.size > limit || truncatedBySize)
                }
                requirePermit()
                ok(
                    JSONObject()
                        .put("events", eventsArray)
                        .put("cursor", afterCursor)
                        .put("next_cursor", nextCursor)
                        .put("has_more", hasMore)
                        .put("consent_version", st.consentVersion)
                        .put("detail", st.detail.wire),
                )
            }

            "device.recorder.transcripts.search" -> {
                val rawQuery = args.optString("query").trim()
                require(rawQuery.isNotEmpty() && rawQuery.length <= 200) { "bad_args" }
                val limit = args.optInt("limit", 20).coerceIn(1, 50)
                val sinceMs = maxOf(
                    minTimeMs,
                    if (args.has("since_ms") && !args.isNull("since_ms")) args.optLong("since_ms") else 0L,
                )
                val sourceFilter = args.optString("source").takeIf { it in setOf("ambient", "scheduled", "call") }
                val ftsQuery = buildSafeFtsQuery(rawQuery)
                require(ftsQuery.isNotEmpty()) { "bad_args" }

                val matches = runBlocking { dao.searchFts(ftsQuery, sinceMs, sourceFilter, limit) }
                val arr = JSONArray()
                for (m in matches) {
                    if (!st.includeCallTranscripts && m.source == RecorderSource.CALL.wire) continue
                    arr.put(
                        JSONObject()
                            .put("recording_id", m.segment.recordingId)
                            .put("segment_id", m.segment.segmentId)
                            .put("day_key", m.dayKey)
                            .put("source", m.source)
                            .put("started_at_ms", m.startedAtMs + m.segment.startOffsetMs)
                            .put("ended_at_ms", m.startedAtMs + m.segment.endOffsetMs)
                            .put("speaker", m.segment.speakerLabel)
                            .put("language", m.segment.language)
                            .put("text", if (st.detail == SharingDetailLevel.FULL_TRANSCRIPT) m.segment.text else "")
                            .put("translated_text", if (st.detail == SharingDetailLevel.FULL_TRANSCRIPT) (m.segment.translatedText ?: "") else "")
                            .put("contact_name", m.contactName ?: "")
                            .put("call_type", m.callType ?: ""),
                    )
                }
                requirePermit()
                ok(
                    JSONObject()
                        .put("matches", arr)
                        .put("count", arr.length())
                        .put("consent_version", st.consentVersion)
                        .put("detail", st.detail.wire),
                )
            }

            "device.recorder.transcripts.ack" -> {
                val idsJson = args.optJSONArray("delivery_ids") ?: throw IllegalArgumentException("bad_args")
                require(idsJson.length() in 1..256) { "bad_args" }
                val ids = (0 until idsJson.length()).map { idx ->
                    val raw = idsJson.optString(idx)
                    require(UUID.fromString(raw).toString() == raw) { "bad_args" }
                    raw
                }
                val acked = runBlocking {
                    val count = dao.markDeliveriesAcked(clientId, ids, now())
                    retentionManager.onRemoteDeliveriesAcked(clientId, ids, retentionPolicyProvider())
                    count
                }
                refreshLocked()
                requirePermit()
                ok(
                    JSONObject()
                        .put("acknowledged", acked)
                        .put("consent_version", st.consentVersion),
                )
            }

            else -> error("unsupported_action", action)
        }
    }

    private suspend fun syncDeliveriesLocked(st: HandsRecorderSharingState, minTimeMs: Long) {
        val clientId = st.clientId ?: return
        dao.pruneRemoteDeliveries(clientId, st.consentVersion, minTimeMs)
        val eligible = dao.listEligibleForRemote(minTimeMs, st.includeCallTranscripts)
        for (bundle in eligible) {
            if (bundle.segments.isEmpty()) continue
            val existing = dao.findDelivery(clientId, bundle.recording.id)
            if (existing == null || existing.consentVersion != st.consentVersion) {
                dao.insertRemoteDelivery(
                    RemoteDeliveryEntity(
                        deliveryId = UUID.randomUUID().toString(),
                        clientId = clientId,
                        recordingId = bundle.recording.id,
                        consentVersion = st.consentVersion,
                        capturedAtMs = bundle.recording.endedAtMs,
                    ),
                )
            }
        }
    }

    private fun serializeBundle(
        delivery: RemoteDeliveryEntity,
        bundle: RecordingBundle,
        detail: SharingDetailLevel,
    ): JSONObject {
        val rec = bundle.recording
        val sortedSegments = bundle.segments.sortedBy { it.seq }
        val speakers = sortedSegments.map { it.speakerLabel }.distinct()
        val languages = sortedSegments.mapNotNull { it.language.takeIf(String::isNotBlank) }.distinct()

        val transcriptText = if (detail == SharingDetailLevel.FULL_TRANSCRIPT) {
            sortedSegments.joinToString("\n") { seg ->
                val base = "${seg.speakerLabel}: ${seg.text}"
                val tr = seg.translatedText?.takeIf(String::isNotBlank)
                if (tr != null) "$base [en: $tr]" else base
            }.take(MAX_ITEM_CHARS)
        } else ""

        val segArray = JSONArray()
        if (detail == SharingDetailLevel.FULL_TRANSCRIPT) {
            for (seg in sortedSegments) {
                segArray.put(
                    JSONObject()
                        .put("segment_id", seg.segmentId)
                        .put("start_offset_ms", seg.startOffsetMs)
                        .put("end_offset_ms", seg.endOffsetMs)
                        .put("speaker", seg.speakerLabel)
                        .put("language", seg.language)
                        .put("text", seg.text.take(4_000))
                        .put("translated_text", seg.translatedText?.take(4_000) ?: ""),
                )
            }
        }

        val transcriptObj = JSONObject()
            .put("delivery_id", delivery.deliveryId)
            .put("recording_id", rec.id)
            .put("day_key", rec.dayKey)
            .put("source", rec.source)
            .put("started_at_ms", rec.startedAtMs)
            .put("ended_at_ms", rec.endedAtMs)
            .put("duration_ms", rec.durationMs)
            .put("speakers", JSONArray(speakers))
            .put("languages", JSONArray(languages))
            .put("segment_count", sortedSegments.size)
            .put("detail_level", detail.wire)
            .put("passive", true)
            .put("text", transcriptText)
            .put("segments", segArray)

        bundle.callLink?.let { call ->
            transcriptObj.put(
                "call_meta",
                JSONObject()
                    .put("call_type", call.callType)
                    .put("contact_name", call.contactName)
                    .put("phone_number", call.phoneNumber)
                    .put("matched_confidence", call.matchedConfidence),
            )
        }

        return JSONObject()
            .put("delivery_id", delivery.deliveryId)
            .put("cursor", delivery.cursor)
            .put("consent_version", delivery.consentVersion)
            .put("captured_at_ms", delivery.capturedAtMs)
            .put("transcript", transcriptObj)
    }

    private fun statusJson(runtime: RecorderRuntimeStatus, st: HandsRecorderSharingState): JSONObject =
        JSONObject()
            .put("enabled", st.enabled)
            .put("client_id", st.clientId ?: JSONObject.NULL)
            .put("detail", st.detail.wire)
            .put("include_call_transcripts", st.includeCallTranscripts)
            .put("allow_audio_pull", st.allowAudioPull)
            .put("retention_hours", st.retentionHours)
            .put("paused", st.paused)
            .put("consent_version", st.consentVersion)
            .put("pending_deliveries", st.pendingDeliveries)
            .put("recording", runtime.recording)
            .put("paused_for_call", runtime.pausedForCall)
            .put("active_model_ready", runtime.activeModelReady)
            .put("pending_transcriptions", runtime.pendingTranscriptions)
            .put("free_storage_bytes", runtime.freeStorageBytes)

    private fun refreshLocked() {
        val st = _state.value
        val isPaused = runCatching { paused() }.getOrDefault(true)
        val pending = if (st.enabled && !st.clientId.isNullOrBlank()) {
            val minTime = now() - st.retentionHours * 3_600_000L
            runBlocking { dao.countPendingDeliveries(st.clientId, st.consentVersion, minTime) }
        } else 0
        val msg = when {
            !st.enabled -> "Transcript sharing is off."
            isPaused -> "Transcript sharing paused for phone privacy or pairing."
            else -> "Sharing ${st.detail.label.lowercase()} to pinned client · $pending queued"
        }
        _state.value = st.copy(paused = isPaused, pendingDeliveries = pending, message = msg)
    }

    companion object {
        const val MAX_RETENTION_HOURS = 72
        private const val MAX_PAGE_BYTES = 128 * 1024
        private const val MAX_ITEM_CHARS = 32_000

        val PASSIVE_ACTIONS = setOf(
            "device.recorder.status",
            "device.recorder.transcripts.list",
            "device.recorder.transcripts.search",
            "device.recorder.transcripts.ack",
        )

        val ARMED_ACTIONS = setOf(
            "device.recorder.control",
            "device.recorder.call_sync",
            "device.recorder.audio.pull",
        )

        val ALL_ACTIONS = PASSIVE_ACTIONS + ARMED_ACTIONS

        internal fun buildSafeFtsQuery(raw: String): String =
            raw.split(Regex("""\s+"""))
                .map { token -> token.filter { it.isLetterOrDigit() || it == '_' } }
                .filter { it.isNotEmpty() }
                .joinToString(" ") { "$it*" }

        private fun ok(result: JSONObject) = JSONObject().put("ok", true).put("result", result)
        private fun error(code: String, message: String) =
            JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", message))
    }
}

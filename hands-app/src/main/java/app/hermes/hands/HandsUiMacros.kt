package app.hermes.hands

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * High-level composite UI automation macros (`wait_for`, `scroll_until`, `batch`) executed locally
 * inside Hands so agents avoid high-latency HTTP/LLM polling loops.
 */
internal object HandsUiMacros {
    val ACTIONS = setOf(
        "device.ui.wait_for",
        "device.ui.scroll_until",
        "device.ui.batch",
    )

    private val BATCH_ALLOWED_ACTIONS = setOf(
        "device.click",
        "device.long_press",
        "device.double_tap",
        "device.pinch",
        "device.swipe",
        "device.scroll",
        "device.type",
        "device.press",
        "device.open_app",
        "device.snapshot",
        "device.wait",
        "device.clipboard.set",
        "device.ui.wait_for",
        "device.ui.scroll_until",
    )

    fun execute(
        action: String,
        args: JSONObject,
        checkAllowed: () -> Unit,
        snapshotFn: () -> JSONObject,
        actionFn: (String, JSONObject) -> JSONObject,
    ): JSONObject = when (action) {
        "device.ui.wait_for" -> waitFor(args, checkAllowed, snapshotFn)
        "device.ui.scroll_until" -> scrollUntil(args, checkAllowed, snapshotFn, actionFn)
        "device.ui.batch" -> batch(args, checkAllowed, snapshotFn, actionFn)
        else -> throw IllegalArgumentException("unsupported_action")
    }

    private fun waitFor(
        args: JSONObject,
        checkAllowed: () -> Unit,
        snapshotFn: () -> JSONObject,
    ): JSONObject {
        val criteria = MatchCriteria.from(args)
        criteria.requireNonEmpty()
        val gone = args.optBoolean("gone", false)
        val timeoutMs = args.optLong("timeout_ms", 5_000L).coerceIn(200L, 20_000L)
        val pollMs = args.optLong("poll_ms", 250L).coerceIn(100L, 1_000L)
        val failOnTimeout = args.optBoolean("fail_on_timeout", false)
        val start = SystemClock.elapsedRealtime()
        var lastSnapshot: JSONObject? = null
        while (true) {
            checkAllowed()
            val snap = runCatching { snapshotFn() }.getOrNull()
            if (snap != null) {
                lastSnapshot = snap
                val matched = findFirstNode(snap, criteria)
                val appOk = criteria.app == null || snap.optString("app") == criteria.app
                val satisfied = if (gone) (matched == null && appOk) else (matched != null && appOk)
                if (satisfied) {
                    return JSONObject()
                        .put("matched", !gone)
                        .put("gone", gone)
                        .put("timed_out", false)
                        .put("elapsed_ms", SystemClock.elapsedRealtime() - start)
                        .put("snapshot_id", snap.optString("snapshot_id"))
                        .put("app", snap.optString("app"))
                        .also { if (matched != null) it.put("node", matched) }
                }
            }
            val elapsed = SystemClock.elapsedRealtime() - start
            if (elapsed >= timeoutMs) {
                if (failOnTimeout) throw IllegalStateException("wait_timeout")
                return JSONObject()
                    .put("matched", false)
                    .put("gone", gone)
                    .put("timed_out", true)
                    .put("elapsed_ms", elapsed)
                    .also { snap ->
                        if (lastSnapshot != null) {
                            snap.put("snapshot_id", lastSnapshot.optString("snapshot_id"))
                            snap.put("app", lastSnapshot.optString("app"))
                        }
                    }
            }
            Thread.sleep(minOf(pollMs, (timeoutMs - elapsed).coerceAtLeast(1L)))
        }
    }

    private fun scrollUntil(
        args: JSONObject,
        checkAllowed: () -> Unit,
        snapshotFn: () -> JSONObject,
        actionFn: (String, JSONObject) -> JSONObject,
    ): JSONObject {
        val criteria = MatchCriteria.from(args)
        criteria.requireNonEmpty()
        val direction = args.optString("direction", "down").lowercase()
        require(direction in setOf("up", "down", "left", "right")) { "invalid_direction" }
        val maxScrolls = args.optInt("max_scrolls", 8).coerceIn(1, 20)
        val settleMs = args.optLong("settle_ms", 350L).coerceIn(100L, 1_500L)
        var previousFingerprint: String? = null
        var scrollsDone = 0
        var lastSnapshot = snapshotFn()

        for (step in 0..maxScrolls) {
            checkAllowed()
            if (step > 0) lastSnapshot = snapshotFn()
            val matched = findFirstNode(lastSnapshot, criteria)
            if (matched != null) {
                return JSONObject()
                    .put("found", true)
                    .put("scrolls", scrollsDone)
                    .put("end_of_list", false)
                    .put("snapshot_id", lastSnapshot.optString("snapshot_id"))
                    .put("app", lastSnapshot.optString("app"))
                    .put("node", matched)
            }
            val fp = lastSnapshot.optJSONArray("nodes")?.toString().orEmpty()
            if (step > 0 && fp == previousFingerprint) {
                return JSONObject()
                    .put("found", false)
                    .put("scrolls", scrollsDone)
                    .put("end_of_list", true)
                    .put("snapshot_id", lastSnapshot.optString("snapshot_id"))
                    .put("app", lastSnapshot.optString("app"))
            }
            previousFingerprint = fp
            if (step == maxScrolls) break

            val scrollArgs = JSONObject().put("direction", direction)
            if (args.has("container_ref") && step == 0 && lastSnapshot.has("snapshot_id")) {
                scrollArgs.put("ref", args.getString("container_ref"))
                scrollArgs.put("snapshot_id", lastSnapshot.optString("snapshot_id"))
            }
            actionFn("device.scroll", scrollArgs)
            scrollsDone += 1
            Thread.sleep(settleMs)
        }
        return JSONObject()
            .put("found", false)
            .put("scrolls", scrollsDone)
            .put("end_of_list", false)
            .put("snapshot_id", lastSnapshot.optString("snapshot_id"))
            .put("app", lastSnapshot.optString("app"))
    }

    private fun batch(
        args: JSONObject,
        checkAllowed: () -> Unit,
        snapshotFn: () -> JSONObject,
        actionFn: (String, JSONObject) -> JSONObject,
    ): JSONObject {
        val rawSteps = args.optJSONArray("steps") ?: throw IllegalArgumentException("steps is required")
        require(rawSteps.length() in 1..20) { "invalid_steps" }
        val stopOnError = args.optBoolean("stop_on_error", true)
        val results = JSONArray()
        var completed = 0
        var allOk = true

        for (i in 0 until rawSteps.length()) {
            checkAllowed()
            val step = rawSteps.optJSONObject(i) ?: throw IllegalArgumentException("invalid_step")
            val stepAction = step.optString("action")
            require(stepAction in BATCH_ALLOWED_ACTIONS) { "unsupported_batch_action" }
            val stepArgs = step.optJSONObject("args")?.let { JSONObject(it.toString()) } ?: JSONObject()

            val outcome = JSONObject().put("index", i).put("action", stepAction)
            try {
                // Selector-based targeting lets a batch step locate a control right before acting.
                val selectorText = stepArgs.optString("find_text").takeIf { it.isNotBlank() }
                val selectorRes = stepArgs.optString("find_resource_id").takeIf { it.isNotBlank() }
                if (selectorText != null || selectorRes != null) {
                    val snap = snapshotFn()
                    val node = findFirstNode(
                        snap,
                        MatchCriteria(text = selectorText, resourceId = selectorRes),
                    ) ?: throw IllegalStateException("target_not_found")
                    stepArgs.put("ref", node.getString("ref"))
                    stepArgs.put("snapshot_id", snap.getString("snapshot_id"))
                    stepArgs.remove("find_text")
                    stepArgs.remove("find_resource_id")
                }
                val result = when (stepAction) {
                    "device.wait" -> {
                        val ms = stepArgs.optLong("ms", 250L).coerceIn(0L, 5_000L)
                        Thread.sleep(ms)
                        JSONObject().put("ms", ms)
                    }
                    "device.snapshot" -> snapshotFn()
                    "device.ui.wait_for" -> waitFor(stepArgs, checkAllowed, snapshotFn)
                    "device.ui.scroll_until" -> scrollUntil(stepArgs, checkAllowed, snapshotFn, actionFn)
                    else -> actionFn(stepAction, stepArgs)
                }
                outcome.put("ok", true).put("result", result)
                completed += 1
            } catch (t: Exception) {
                allOk = false
                outcome.put("ok", false).put("error", t.message ?: "step_failed")
                results.put(outcome)
                if (stopOnError) break else continue
            }
            results.put(outcome)
        }

        return JSONObject()
            .put("ok", allOk)
            .put("completed", completed)
            .put("total", rawSteps.length())
            .put("results", results)
    }

    internal data class MatchCriteria(
        val text: String? = null,
        val resourceId: String? = null,
        val role: String? = null,
        val clickable: Boolean? = null,
        val editable: Boolean? = null,
        val app: String? = null,
    ) {
        fun requireNonEmpty() {
            require(
                !text.isNullOrBlank() ||
                    !resourceId.isNullOrBlank() ||
                    !role.isNullOrBlank() ||
                    clickable != null ||
                    editable != null ||
                    !app.isNullOrBlank(),
            ) { "empty_criteria" }
        }

        fun matches(node: JSONObject): Boolean {
            if (!text.isNullOrBlank()) {
                val haystack = listOf(
                    node.optString("text"),
                    node.optString("content_desc"),
                    node.optString("description"),
                    node.optString("hint"),
                ).joinToString("\n")
                if (!haystack.contains(text, ignoreCase = true)) return false
            }
            if (!resourceId.isNullOrBlank()) {
                val res = node.optString("resource_id")
                if (!res.contains(resourceId, ignoreCase = true)) return false
            }
            if (!role.isNullOrBlank()) {
                if (!node.optString("role").equals(role, ignoreCase = true)) return false
            }
            if (clickable != null && node.optBoolean("clickable") != clickable) return false
            if (editable != null && node.optBoolean("editable") != editable) return false
            return true
        }

        companion object {
            fun from(args: JSONObject): MatchCriteria = MatchCriteria(
                text = args.optString("text").takeIf { it.isNotBlank() },
                resourceId = args.optString("resource_id").takeIf { it.isNotBlank() },
                role = args.optString("role").takeIf { it.isNotBlank() },
                clickable = if (args.has("clickable")) args.getBoolean("clickable") else null,
                editable = if (args.has("editable")) args.getBoolean("editable") else null,
                app = args.optString("app").takeIf { it.isNotBlank() }
                    ?: args.optString("package").takeIf { it.isNotBlank() },
            )
        }
    }

    internal fun findFirstNode(snapshot: JSONObject, criteria: MatchCriteria): JSONObject? {
        val nodes = snapshot.optJSONArray("nodes") ?: return null
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            if (criteria.matches(node)) return node
        }
        return null
    }
}

package app.hermes.hands

import android.app.Application
import android.content.Context
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** `device.scheduler.list` shows a schedule's arguments only to the client that created it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsSchedulerOwnerTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    private fun record(id: String, owner: String?) = JSONObject().put("id", id).put("action", "device.sms.send")
        .put("args", JSONObject().put("body", "secret body $id")).put("delay_ms", 60_000).apply { owner?.let { put(HandsPimTelephonyTools.KEY_OWNER, it) } }.toString()

    @Test fun listRedactsOtherClientsArgumentsAndNeverShowsTheOwnerId() {
        ctx.getSharedPreferences(HandsPimTelephonyTools.PREFS_SCHEDULER, Context.MODE_PRIVATE).edit()
            .clear().putString("mine", record("mine", "creator")).putString("theirs", record("theirs", "someone-else"))
            .putString("old", record("old", null)).commit()
        val tools = HandsPimTelephonyTools(ctx)
        val tasks = tools.execute("device.scheduler.list", JSONObject(), "creator") {}!!.getJSONArray("tasks")
        val byId = (0 until tasks.length()).associate { tasks.getJSONObject(it).getString("id") to tasks.getJSONObject(it) }
        assertEquals("secret body mine", byId.getValue("mine").getJSONObject("args").getString("body"))
        for (id in listOf("theirs", "old")) {
            assertFalse(id, byId.getValue(id).has("args"))
            assertEquals("redacted", byId.getValue(id).getString("content_mode"))
        }
        assertFalse(tasks.toString().contains("client_id") || tasks.toString().contains("someone-else") || tasks.toString().contains("secret body theirs"))
        // A caller with no identity sees no arguments at all.
        val anonymous = tools.execute("device.scheduler.list", JSONObject(), null) {}!!.getJSONArray("tasks")
        assertFalse(anonymous.toString().contains("secret body"))
    }
}

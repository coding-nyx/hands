package app.hermes.hands

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * In-call telephony control, direct Calendar/Contacts CRUD, MediaStore media queries,
 * and persistent WorkManager action scheduling.
 */
internal class HandsPimTelephonyTools(
    private val context: Context,
) {
    /** [clientId] is the client making the call; a schedule remembers who created it. */
    fun execute(action: String, args: JSONObject, clientId: String? = null, checkAllowed: () -> Unit): JSONObject? {
        if (action !in ACTIONS) return null
        checkAllowed()
        return when (action) {
            "device.calls.state" -> callState()
            "device.calls.control" -> callControl(args)
            "device.calendar.create" -> calendarCreate(args)
            "device.calendar.update" -> calendarUpdate(args)
            "device.calendar.delete" -> calendarDelete(args)
            "device.contacts.create" -> contactCreate(args)
            "device.contacts.update" -> contactUpdate(args)
            "device.contacts.delete" -> contactDelete(args)
            "device.mediastore.recent" -> mediaRecent(args)
            "device.scheduler.set" -> schedulerSet(args, clientId)
            "device.scheduler.list" -> schedulerList(clientId)
            "device.scheduler.cancel" -> schedulerCancel(args)
            else -> null
        }
    }

    @SuppressLint("MissingPermission")
    private fun callState(): JSONObject {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("permission_missing:android.permission.READ_PHONE_STATE")
        }
        val telecom = context.getSystemService(TelecomManager::class.java)
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val audio = context.getSystemService(AudioManager::class.java)
        @Suppress("DEPRECATION")
        val callStateInt = telephony?.callState ?: TelephonyManager.CALL_STATE_IDLE
        val callStateName = when (callStateInt) {
            TelephonyManager.CALL_STATE_RINGING -> "ringing"
            TelephonyManager.CALL_STATE_OFFHOOK -> "offhook"
            else -> "idle"
        }
        return JSONObject()
            .put("in_call", telecom?.isInCall == true)
            .put("call_state", callStateName)
            .put("speakerphone", @Suppress("DEPRECATION") audio?.isSpeakerphoneOn == true)
            .put("microphone_mute", audio?.isMicrophoneMute == true)
    }

    @SuppressLint("MissingPermission")
    private fun callControl(args: JSONObject): JSONObject {
        val op = args.getString("command").lowercase()
        val telecom = context.getSystemService(TelecomManager::class.java)
        val audio = context.getSystemService(AudioManager::class.java)
        when (op) {
            "accept", "answer" -> {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                    throw IllegalStateException("permission_missing:android.permission.ANSWER_PHONE_CALLS")
                }
                @Suppress("DEPRECATION")
                telecom?.acceptRingingCall()
            }
            "end", "hangup", "reject" -> {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
                    throw IllegalStateException("permission_missing:android.permission.ANSWER_PHONE_CALLS")
                }
                @Suppress("DEPRECATION")
                val ended = telecom?.endCall() == true
                return JSONObject().put("command", op).put("ended", ended)
            }
            "speaker" -> {
                val enabled = args.getBoolean("enabled")
                @Suppress("DEPRECATION")
                audio?.let { it.isSpeakerphoneOn = enabled }
            }
            "mute" -> {
                val enabled = args.getBoolean("enabled")
                audio?.let { it.isMicrophoneMute = enabled }
            }
            else -> throw IllegalArgumentException("unsupported_call_command")
        }
        return JSONObject().put("command", op).put("applied", true)
    }

    private fun requireCalendarPermission() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("permission_missing:android.permission.WRITE_CALENDAR")
        }
    }

    private fun primaryCalendarId(): Long {
        val projection = arrayOf(
            CalendarContract.Calendars._ID,
            CalendarContract.Calendars.IS_PRIMARY,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        )
        context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)?.use { c ->
            var fallbackId: Long? = null
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val primary = c.getInt(1) == 1
                val level = c.getInt(2)
                if (level >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
                    if (primary) return id
                    if (fallbackId == null) fallbackId = id
                }
            }
            if (fallbackId != null) return fallbackId
        }
        throw IllegalStateException("no_writable_calendar")
    }

    private fun calendarCreate(args: JSONObject): JSONObject {
        requireCalendarPermission()
        val title = args.getString("title").trim()
        require(title.isNotEmpty()) { "title is required" }
        val calId = if (args.has("calendar_id")) args.getLong("calendar_id") else primaryCalendarId()
        val startMs = args.getLong("start_ms")
        val endMs = args.optLong("end_ms", startMs + 3_600_000L)
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, endMs)
            put(CalendarContract.Events.EVENT_TIMEZONE, args.optString("timezone", TimeZone.getDefault().id))
            if (args.has("description")) put(CalendarContract.Events.DESCRIPTION, args.getString("description"))
            if (args.has("location")) put(CalendarContract.Events.EVENT_LOCATION, args.getString("location"))
            if (args.has("all_day")) put(CalendarContract.Events.ALL_DAY, if (args.getBoolean("all_day")) 1 else 0)
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IllegalStateException("calendar_insert_failed")
        return JSONObject()
            .put("created", true)
            .put("event_id", ContentUris.parseId(uri))
            .put("calendar_id", calId)
            .put("uri", uri.toString())
    }

    private fun calendarUpdate(args: JSONObject): JSONObject {
        requireCalendarPermission()
        val eventId = args.getLong("event_id")
        val values = ContentValues().apply {
            if (args.has("title")) put(CalendarContract.Events.TITLE, args.getString("title"))
            if (args.has("start_ms")) put(CalendarContract.Events.DTSTART, args.getLong("start_ms"))
            if (args.has("end_ms")) put(CalendarContract.Events.DTEND, args.getLong("end_ms"))
            if (args.has("description")) put(CalendarContract.Events.DESCRIPTION, args.getString("description"))
            if (args.has("location")) put(CalendarContract.Events.EVENT_LOCATION, args.getString("location"))
        }
        require(values.size() > 0) { "no_update_fields" }
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val updated = context.contentResolver.update(uri, values, null, null)
        return JSONObject().put("updated", updated > 0).put("rows", updated).put("event_id", eventId)
    }

    private fun calendarDelete(args: JSONObject): JSONObject {
        requireCalendarPermission()
        val eventId = args.getLong("event_id")
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val rows = context.contentResolver.delete(uri, null, null)
        return JSONObject().put("deleted", rows > 0).put("rows", rows).put("event_id", eventId)
    }

    private fun requireContactsPermission() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("permission_missing:android.permission.WRITE_CONTACTS")
        }
    }

    private fun contactCreate(args: JSONObject): JSONObject {
        requireContactsPermission()
        val name = args.optString("name").trim()
        val phone = args.optString("phone").trim()
        val email = args.optString("email").trim()
        require(name.isNotEmpty() || phone.isNotEmpty() || email.isNotEmpty()) { "name_or_phone_or_email_required" }
        val ops = ArrayList<ContentProviderOperation>()
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null as String?)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null as String?)
                .build(),
        )
        if (name.isNotEmpty()) {
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name)
                    .build(),
            )
        }
        if (phone.isNotEmpty()) {
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build(),
            )
        }
        if (email.isNotEmpty()) {
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, email)
                    .withValue(ContactsContract.CommonDataKinds.Email.TYPE, ContactsContract.CommonDataKinds.Email.TYPE_WORK)
                    .build(),
            )
        }
        val res = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        val rawUri = res.firstOrNull()?.uri
        return JSONObject()
            .put("created", rawUri != null)
            .put("raw_contact_id", rawUri?.let { ContentUris.parseId(it) } ?: -1L)
    }

    private fun contactUpdate(args: JSONObject): JSONObject {
        requireContactsPermission()
        val contactId = args.getLong("contact_id").toString()
        val ops = ArrayList<ContentProviderOperation>()
        if (args.has("name")) {
            ops.add(
                ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                        arrayOf(contactId, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
                    )
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, args.getString("name"))
                    .build(),
            )
        }
        if (args.has("phone")) {
            ops.add(
                ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                        arrayOf(contactId, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE),
                    )
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, args.getString("phone"))
                    .build(),
            )
        }
        if (args.has("email")) {
            ops.add(
                ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                        arrayOf(contactId, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE),
                    )
                    .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, args.getString("email"))
                    .build(),
            )
        }
        require(ops.isNotEmpty()) { "no_update_fields" }
        val results = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        return JSONObject().put("updated", results.sumOf { it.count ?: 0 } > 0).put("contact_id", contactId.toLong())
    }

    private fun contactDelete(args: JSONObject): JSONObject {
        requireContactsPermission()
        val contactId = args.getLong("contact_id")
        val rows = context.contentResolver.delete(
            ContactsContract.RawContacts.CONTENT_URI,
            "${ContactsContract.RawContacts.CONTACT_ID}=?",
            arrayOf(contactId.toString()),
        )
        return JSONObject().put("deleted", rows > 0).put("rows", rows).put("contact_id", contactId)
    }

    private fun mediaRecent(args: JSONObject): JSONObject {
        val kind = args.optString("type", "images").lowercase()
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val uri: Uri = when (kind) {
            "images" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            "downloads" -> if (Build.VERSION.SDK_INT >= 29) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Files.getContentUri("external")
            else -> throw IllegalArgumentException("invalid_media_type")
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val rows = JSONArray()
        context.contentResolver.query(uri, projection, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
            while (c.moveToNext() && rows.length() < limit) {
                val id = c.getLong(0)
                val itemUri = ContentUris.withAppendedId(uri, id)
                rows.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", c.getString(1).orEmpty())
                        .put("mime_type", c.getString(2).orEmpty())
                        .put("size_bytes", c.getLong(3))
                        .put("added_sec", c.getLong(4))
                        .put("uri", itemUri.toString()),
                )
            }
        }
        return JSONObject().put("type", kind).put("items", rows).put("count", rows.length())
    }

    private fun schedulerSet(args: JSONObject, clientId: String?): JSONObject {
        val id = args.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val actionName = args.getString("action")
        val actionArgs = args.optJSONObject("args")?.toString() ?: "{}"
        val delayMs = args.optLong("delay_ms", 60_000L).coerceIn(1_000L, 7 * 86_400_000L)
        val triggerAtMs = System.currentTimeMillis() + delayMs

        val record = JSONObject()
            .put("id", id)
            .put("action", actionName)
            .put("args", JSONObject(actionArgs))
            .put("delay_ms", delayMs)
            .put("trigger_at_ms", triggerAtMs)
            .put("created_at_ms", System.currentTimeMillis())
        // Who made the schedule: only that client ever sees the arguments again (in the list and in the event when it runs).
        clientId?.let { record.put(KEY_OWNER, it) }

        val prefs = context.getSharedPreferences(PREFS_SCHEDULER, Context.MODE_PRIVATE)
        prefs.edit().putString(id, record.toString()).apply()

        val data = Data.Builder()
            .putString(HandsScheduledTaskWorker.KEY_TASK_ID, id)
            .putString(HandsScheduledTaskWorker.KEY_ACTION, actionName)
            .putString(HandsScheduledTaskWorker.KEY_ARGS, actionArgs)
            .apply { clientId?.let { putString(HandsScheduledTaskWorker.KEY_OWNER, it) } }
            .build()
        val request = OneTimeWorkRequestBuilder<HandsScheduledTaskWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(data)
            .addTag(WORK_TAG)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("hands_sched_$id", ExistingWorkPolicy.REPLACE, request)

        return JSONObject(record.toString()).apply { remove(KEY_OWNER) }.put("scheduled", true)
    }

    private fun schedulerList(clientId: String?): JSONObject {
        val prefs = context.getSharedPreferences(PREFS_SCHEDULER, Context.MODE_PRIVATE)
        val tasks = JSONArray()
        prefs.all.values.forEach { raw ->
            runCatching { JSONObject(raw as String) }.getOrNull()?.let { task ->
                val mine = clientId != null && task.optString(KEY_OWNER) == clientId
                task.remove(KEY_OWNER)
                // Arguments can hold anything an agent put there: only the client that scheduled the run sees them.
                if (!mine) task.remove("args").also { task.put("content_mode", "redacted") }
                tasks.put(task)
            }
        }
        return JSONObject().put("tasks", tasks).put("count", tasks.length())
    }

    private fun schedulerCancel(args: JSONObject): JSONObject {
        val id = args.getString("id")
        val prefs = context.getSharedPreferences(PREFS_SCHEDULER, Context.MODE_PRIVATE)
        val existed = prefs.contains(id)
        prefs.edit().remove(id).apply()
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork("hands_sched_$id")
        return JSONObject().put("cancelled", true).put("existed", existed).put("id", id)
    }

    companion object {
        internal const val PREFS_SCHEDULER = "hands.scheduler"
        internal const val KEY_OWNER = "client_id"
        private const val WORK_TAG = "hands_scheduled_task"

        val ACTIONS = setOf(
            "device.calls.state",
            "device.calls.control",
            "device.calendar.create",
            "device.calendar.update",
            "device.calendar.delete",
            "device.contacts.create",
            "device.contacts.update",
            "device.contacts.delete",
            "device.mediastore.recent",
            "device.scheduler.set",
            "device.scheduler.list",
            "device.scheduler.cancel",
        )
    }
}

class HandsScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val action = inputData.getString(KEY_ACTION) ?: return Result.failure()
        val rawArgs = inputData.getString(KEY_ARGS) ?: "{}"
        val owner = inputData.getString(KEY_OWNER)
        val app = applicationContext as? HandsApplication ?: return Result.failure()
        app.runtime.executeScheduled(id, action, JSONObject(rawArgs), owner)
        applicationContext.getSharedPreferences(HandsPimTelephonyTools.PREFS_SCHEDULER, Context.MODE_PRIVATE)
            .edit().remove(id).apply()
        return Result.success()
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_ACTION = "action"
        const val KEY_ARGS = "args"
        const val KEY_OWNER = "owner_client_id"
    }
}

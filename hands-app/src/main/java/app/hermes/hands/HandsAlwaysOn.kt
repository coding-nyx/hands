package app.hermes.hands

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.hermes.companion.device.BatteryBackgroundPolicy
import java.util.concurrent.TimeUnit

/**
 * Persisted always-on lifecycle for [HandsHostService]: survives reboots, app updates, task swipes,
 * and background kills without auto-arming screen control.
 */
object HandsAlwaysOn {
    private const val PREFS = "hands.settings"
    private const val KEY_ALWAYS_ON = "always_on"
    private const val KEY_MANUALLY_STOPPED = "always_on_manually_stopped"
    private const val WORK_NAME = "hands_always_on_watchdog"
    private const val RESUME_CHANNEL = "hands_always_on_resume"
    internal const val RESUME_NOTIFICATION_ID = 4902
    private const val TAG = "HandsAlwaysOn"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ALWAYS_ON, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ALWAYS_ON, enabled)
            .apply { if (enabled) putBoolean(KEY_MANUALLY_STOPPED, false) }
            .apply()
        syncWatchdog(context, enabled)
        if (!enabled) clearResumeNotification(context)
    }

    fun isManuallyStopped(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MANUALLY_STOPPED, false)

    fun setManuallyStopped(context: Context, stopped: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MANUALLY_STOPPED, stopped)
            .apply()
    }

    fun isBatteryUnrestricted(context: Context): Boolean =
        BatteryBackgroundPolicy.status(context).ignoringBatteryOptimizations

    fun canRestoreInBackground(context: Context): Boolean {
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked != false
        if (!unlocked) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    fun ensureRunning(context: Context): Boolean {
        val appContext = context.applicationContext
        if (!isEnabled(appContext) || isManuallyStopped(appContext)) return false
        if (!canRestoreInBackground(appContext)) {
            showResumeNotification(appContext)
            return false
        }
        return try {
            ContextCompat.startForegroundService(appContext, Intent(appContext, HandsHostService::class.java))
            clearResumeNotification(appContext)
            true
        } catch (t: RuntimeException) {
            Log.w(TAG, "Background restore blocked by OS policy: ${t.message}")
            showResumeNotification(appContext)
            false
        }
    }

    fun syncWatchdog(context: Context, enabled: Boolean = isEnabled(context)) {
        runCatching {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (enabled) {
                val request = PeriodicWorkRequestBuilder<HandsAlwaysOnWorker>(15, TimeUnit.MINUTES).build()
                wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
            } else {
                wm.cancelUniqueWork(WORK_NAME)
            }
        }
    }

    fun showResumeNotification(context: Context) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(
            NotificationChannel(RESUME_CHANNEL, "Hands Always-On recovery", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(
            context,
            RESUME_NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notice = NotificationCompat.Builder(context, RESUME_CHANNEL)
            .setSmallIcon(R.drawable.ic_hands)
            .setContentTitle("Hands Always-On paused by Android")
            .setContentText("Tap to resume background connection. Disable battery optimization for Hands.")
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(RESUME_NOTIFICATION_ID, notice)
    }

    fun clearResumeNotification(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(RESUME_NOTIFICATION_ID) }
    }
}

class HandsAlwaysOnWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? HandsApplication ?: return Result.success()
        if (!HandsAlwaysOn.isEnabled(applicationContext) || HandsAlwaysOn.isManuallyStopped(applicationContext)) {
            return Result.success()
        }
        if (!app.runtime.state.value.serving) {
            HandsAlwaysOn.ensureRunning(applicationContext)
        }
        return Result.success()
    }
}

/** Restores Always-On Hands host after device unlock reboot or app update without arming control. */
class HandsBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!HandsAlwaysOn.isEnabled(context) || HandsAlwaysOn.isManuallyStopped(context)) return
        HandsAlwaysOn.syncWatchdog(context, true)
        HandsAlwaysOn.ensureRunning(context)
    }
}

package com.github.kr328.clash.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ResultReceiver
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.Global
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.startForegroundServiceCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.componentName
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.service.data.Imported
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ProfileReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED -> {
                Global.launch {
                    reset()

                    val service = Intent(Intents.ACTION_PROFILE_SCHEDULE_UPDATES)
                        .setComponent(ProfileWorker::class.componentName)

                    context.startForegroundServiceCompat(service)
                }
            }
            Intents.ACTION_PROFILE_REQUEST_UPDATE, Intents.ACTION_PROFILE_PERIODIC_UPDATE -> {
                val redirect = intent.setComponent(ProfileWorker::class.componentName)

                context.startForegroundServiceCompat(redirect)
            }
        }
    }

    companion object {
        internal const val EXTRA_STARTUP_COMPLETION = "startup_completion"
        private val lock = Mutex()
        private var initialized: Boolean = false

        suspend fun rescheduleAll(context: Context) = lock.withLock {
            if (initialized)
                return

            initialized = true

            Log.i("Reschedule all profiles update")

            ImportedDao().queryAllUUIDs()
                .mapNotNull { ImportedDao().queryByUUID(it) }
                .filter { it.type != Profile.Type.File }
                .forEach { scheduleNext(context, it) }
        }

        fun cancelNext(context: Context, imported: Imported) {
            val alarms = context.getSystemService<AlarmManager>() ?: return
            alarms.cancel(pendingIntentOf(context, imported, Intents.ACTION_PROFILE_PERIODIC_UPDATE))
            alarms.cancel(pendingIntentOf(context, imported, Intents.ACTION_PROFILE_REQUEST_UPDATE))
        }

        fun schedule(context: Context, imported: Imported) {
            pendingIntentOf(context, imported, Intents.ACTION_PROFILE_REQUEST_UPDATE)
                .send(context, 0, null)
        }

        internal suspend fun awaitStartupUpdate(context: Context, uuid: UUID): Unit =
            suspendCancellableCoroutine { continuation ->
                val completion = object : ResultReceiver(null) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        continuation.resume(Unit)
                    }
                }
                val intent = Intent(Intents.ACTION_PROFILE_REQUEST_UPDATE)
                    .setComponent(ProfileWorker::class.componentName)
                    .setUUID(uuid)
                    .putExtra(EXTRA_STARTUP_COMPLETION, completion)
                try {
                    context.startForegroundServiceCompat(intent)
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }

        fun scheduleNext(context: Context, imported: Imported, afterFailure: Boolean = false) {
            cancelNext(context, imported)
            val activeSubscription = imported.type == Profile.Type.Url &&
                ServiceStore(context).activeProfile == imported.uuid
            val updateInterval = if (activeSubscription) Profile.DEFAULT_UPDATE_INTERVAL else imported.interval
            if (imported.type == Profile.Type.File ||
                (!activeSubscription && updateInterval < TimeUnit.MINUTES.toMillis(15)))
                return

            val current = System.currentTimeMillis()
            val config = context.importedDir
                .resolve(imported.uuid.toString())
                .resolve("config.yaml")
            if (!config.isFile)
                return

            val last = if (afterFailure) current else config.lastModified().coerceAtMost(current)
            val next = (last + updateInterval).coerceAtLeast(current)
            val alarms = context.getSystemService<AlarmManager>() ?: return
            val intent = pendingIntentOf(context, imported, Intents.ACTION_PROFILE_PERIODIC_UPDATE)
            if (activeSubscription && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent)
            else
                alarms.set(if (activeSubscription) AlarmManager.RTC_WAKEUP else AlarmManager.RTC, next, intent)
        }

        private suspend fun reset() = lock.withLock {
            initialized = false
        }

        private fun pendingIntentOf(context: Context, imported: Imported, action: String): PendingIntent {
            val intent = Intent(action)
                .setComponent(ProfileReceiver::class.componentName)
                .setUUID(imported.uuid)

            return PendingIntent.getBroadcast(
                context,
                0,
                intent,
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        }
    }
}

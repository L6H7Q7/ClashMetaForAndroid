package com.github.kr328.clash.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.registerReceiverCompat
import com.github.kr328.clash.common.compat.startForegroundCompat
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.constants.Permissions
import com.github.kr328.clash.common.id.UndefinedIds
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.setUUID
import com.github.kr328.clash.common.util.uuid
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendBroadcastSelf
import com.github.kr328.clash.service.util.sendProfileUpdateCompleted
import com.github.kr328.clash.service.util.sendProfileUpdateFailed
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.*
import java.util.concurrent.TimeUnit

class ProfileWorker : BaseService() {
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val commandLock = Any()
    private val updateLock = Mutex()
    private val pending = mutableSetOf<UUID?>()
    private var lastStartId = 0
    private var idleJob: Job? = null

    override fun onCreate() {
        super.onCreate()

        createChannels()

        foreground()

    }

    override fun onDestroy() {
        workerScope.cancel()
        stopForeground(true)

        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        synchronized(commandLock) {
            lastStartId = startId
            when (intent?.action) {
                Intents.ACTION_PROFILE_REQUEST_UPDATE, Intents.ACTION_PROFILE_PERIODIC_UPDATE -> {
                    val periodic = intent.action == Intents.ACTION_PROFILE_PERIODIC_UPDATE
                    intent.uuid?.let { uuid -> enqueue(uuid) { run(uuid, periodic) } }
                }
                Intents.ACTION_PROFILE_SCHEDULE_UPDATES -> enqueue(null) {
                    ProfileReceiver.rescheduleAll(this)
                }
            }
            stopWhenIdle()
        }

        return START_NOT_STICKY
    }

    private fun enqueue(uuid: UUID?, operation: suspend () -> Unit) {
        if (!pending.add(uuid))
            return

        workerScope.launch {
            try {
                updateLock.withLock { operation() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Profile worker command failed (${e.javaClass.simpleName})")
            } finally {
                synchronized(commandLock) {
                    pending.remove(uuid)
                    stopWhenIdle()
                }
            }
        }
    }

    private fun stopWhenIdle() {
        idleJob?.cancel()
        if (pending.isNotEmpty() || !workerScope.isActive)
            return

        val startId = lastStartId
        idleJob = workerScope.launch {
            delay(TimeUnit.SECONDS.toMillis(2))
            synchronized(commandLock) {
                if (pending.isEmpty() && lastStartId == startId)
                    stopSelfResult(startId)
            }
        }
    }

    private suspend fun run(uuid: UUID, periodic: Boolean) {
        val imported = ImportedDao().queryByUUID(uuid) ?: return
        val pauseVpn = periodic && imported.type == Profile.Type.Url
        var succeeded = false
        Log.i(if (periodic) "Periodic profile update started" else "Profile update requested")

        try {
            processing(imported.name) {
                if (pauseVpn) {
                    updateWithVpnRestart(uuid)
                } else {
                    ProfileProcessor.update(this, uuid, null)
                }
            }

            succeeded = true
            completed(imported.uuid, imported.name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(imported.uuid, imported.name, e.message ?: "Unknown")
        } finally {
            withContext(NonCancellable) {
                ImportedDao().queryByUUID(uuid)?.let {
                    ProfileReceiver.scheduleNext(this@ProfileWorker, it, afterFailure = !succeeded)
                }
            }
        }
    }

    private suspend fun updateWithVpnRestart(uuid: UUID) {
        val store = ServiceStore(this)
        val stopped = CompletableDeferred<Unit>()
        var manuallyStopped = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intents.ACTION_CLASH_REQUEST_STOP -> {
                        if (!intent.getBooleanExtra(EXTRA_PERIODIC_PAUSE, false))
                            manuallyStopped = true
                    }
                    Intents.ACTION_CLASH_STOPPED -> stopped.complete(Unit)
                }
            }
        }
        var generation: Long? = null
        var registered = false
        try {
            withContext(Dispatchers.Main) {
                if (store.activeProfile != uuid || !StatusProvider.vpnRunning ||
                    VpnService.prepare(this@ProfileWorker) != null)
                    return@withContext

                registerReceiverCompat(receiver, IntentFilter().apply {
                    addAction(Intents.ACTION_CLASH_REQUEST_STOP)
                    addAction(Intents.ACTION_CLASH_STOPPED)
                }, Permissions.RECEIVE_SELF_BROADCASTS)
                registered = true
                generation = StatusProvider.vpnGeneration
                sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP)
                    .putExtra(EXTRA_PERIODIC_PAUSE, true))
            }

            if (generation != null) {
                withTimeout(TimeUnit.SECONDS.toMillis(10)) { stopped.await() }
                Log.i("VPN paused for periodic profile update")
            }

            ProfileProcessor.update(this, uuid, null)
            Log.i("Periodic profile update saved")
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                if (registered)
                    unregisterReceiver(receiver)

                if (generation == StatusProvider.vpnGeneration && !manuallyStopped &&
                    !StatusProvider.serviceRunning && store.activeProfile == uuid &&
                    VpnService.prepare(this@ProfileWorker) == null) {
                    // ProfileWorker is already a foreground service in the same process.
                    checkNotNull(startService(TunService::class.intent))
                    Log.i("VPN restart requested after periodic profile update")
                }
            }
        }
    }

    private fun createChannels() {
        NotificationManagerCompat.from(this).createNotificationChannelsCompat(
            listOf(
                NotificationChannelCompat.Builder(
                    SERVICE_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(getString(R.string.profile_service_status)).build(),
                NotificationChannelCompat.Builder(
                    STATUS_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(getString(R.string.profile_process_status)).build(),
                NotificationChannelCompat.Builder(
                    RESULT_CHANNEL,
                    NotificationManagerCompat.IMPORTANCE_DEFAULT
                ).setName(getString(R.string.profile_process_result)).build()
            )
        )
    }

    private fun foreground() {
        val notification = NotificationCompat.Builder(this, SERVICE_CHANNEL)
            .setContentTitle(getString(R.string.profile_updater))
            .setContentText(getString(R.string.running))
            .setColor(getColorCompat(R.color.color_clash))
            .setSmallIcon(R.drawable.ic_logo_service)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

        startForegroundCompat(R.id.nf_profile_worker, notification)
    }

    private suspend inline fun processing(name: String, block: () -> Unit) {
        val id = UndefinedIds.next()

        val notification = NotificationCompat.Builder(this, STATUS_CHANNEL)
            .setContentTitle(getString(R.string.profile_updating))
            .setContentText(name)
            .setColor(getColorCompat(R.color.color_clash))
            .setSmallIcon(R.drawable.ic_logo_service)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(STATUS_CHANNEL)
            .build()

        NotificationManagerCompat.from(applicationContext)
            .notify(id, notification)
        try {
            block()
        } finally {
            withContext(NonCancellable) {
                NotificationManagerCompat.from(applicationContext)
                    .cancel(id)
            }
        }
    }

    private fun resultBuilder(id: Int, uuid: UUID): NotificationCompat.Builder {
        val intent = PendingIntent.getActivity(
            this,
            id,
            Intent().setComponent(Components.PROPERTIES_ACTIVITY).setUUID(uuid),
            pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
        )

        return NotificationCompat.Builder(this, RESULT_CHANNEL)
            .setColor(getColorCompat(R.color.color_clash))
            .setSmallIcon(R.drawable.ic_logo_service)
            .setOnlyAlertOnce(true)
            .setContentIntent(intent)
            .setAutoCancel(true)
            .setGroup(RESULT_CHANNEL)
    }

    private fun completed(uuid: UUID, name: String) {
        val id = UndefinedIds.next()

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(R.string.update_successfully))
            .setContentText(getString(R.string.format_update_complete, name))
            .build()

        NotificationManagerCompat.from(this)
            .notify(id, notification)

        sendProfileUpdateCompleted(uuid)
    }

    private fun failed(uuid: UUID, name: String, reason: String) {
        val id = UndefinedIds.next()

        val content = getString(R.string.format_update_failure, name, reason)

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(R.string.update_failure))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .build()

        NotificationManagerCompat.from(this)
            .notify(id, notification)

        sendProfileUpdateFailed(uuid, reason)
    }

    companion object {
        private const val EXTRA_PERIODIC_PAUSE = "periodic_pause"
        private const val SERVICE_CHANNEL = "profile_service_channel"
        private const val STATUS_CHANNEL = "profile_status_channel"
        private const val RESULT_CHANNEL = "profile_result_channel"
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }
}

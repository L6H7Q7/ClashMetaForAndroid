package com.github.kr328.clash.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ResultReceiver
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
    private val pending = mutableMapOf<UUID?, MutableList<ResultReceiver>>()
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
                    val completion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(ProfileReceiver.EXTRA_STARTUP_COMPLETION, ResultReceiver::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<ResultReceiver>(ProfileReceiver.EXTRA_STARTUP_COMPLETION)
                    }
                    intent.uuid?.let { uuid -> enqueue(uuid, completion) { run(uuid, periodic) } }
                }
                Intents.ACTION_PROFILE_SCHEDULE_UPDATES -> enqueue(null) {
                    ProfileReceiver.rescheduleAll(this)
                }
            }
            stopWhenIdle()
        }

        return START_NOT_STICKY
    }

    private fun enqueue(
        uuid: UUID?,
        completion: ResultReceiver? = null,
        operation: suspend () -> Unit,
    ) {
        val existing = pending[uuid]
        if (existing != null) {
            completion?.let { existing.add(it) }
            return
        }
        pending[uuid] = listOfNotNull(completion).toMutableList()

        workerScope.launch {
            try {
                updateLock.withLock { operation() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Profile worker command failed (${e.javaClass.simpleName})")
            } finally {
                val completions = synchronized(commandLock) {
                    val callbacks = pending.remove(uuid).orEmpty()
                    stopWhenIdle()
                    callbacks
                }
                completions.forEach { it.send(0, null) }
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
        var reconnect: String? = null
        Log.i(if (periodic) "Periodic profile update started" else "Profile update requested")

        try {
            if (pauseVpn) {
                updateWithVpnRestart(uuid) { reconnect = it }
            } else {
                ProfileProcessor.update(this, uuid, null)
            }

            succeeded = true
            if (!periodic) Log.i("Profile update finished successfully")
            if (periodic)
                showPeriodicResult(uuid, imported.name, null, reconnect)
            sendProfileUpdateCompleted(uuid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            if (periodic)
                showPeriodicResult(uuid, imported.name, reason, reconnect)
            sendProfileUpdateFailed(uuid, reason)
        } finally {
            withContext(NonCancellable) {
                ImportedDao().queryByUUID(uuid)?.let {
                    ProfileReceiver.scheduleNext(this@ProfileWorker, it, afterFailure = !succeeded)
                }
            }
        }
    }

    private suspend fun updateWithVpnRestart(uuid: UUID, onReconnect: (String) -> Unit) {
        val store = ServiceStore(this)
        val stopped = CompletableDeferred<Unit>()
        val restored = CompletableDeferred<Boolean>()
        var manuallyStopped = false
        var restarting = false
        var stopReason: String? = null
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intents.ACTION_CLASH_REQUEST_STOP -> {
                        if (!intent.getBooleanExtra(Intents.EXTRA_PERIODIC_PAUSE, false))
                            manuallyStopped = true
                    }
                    Intents.ACTION_CLASH_STOPPED -> {
                        // 定时重连失败（含 YouTube 检测未通过）时，TunService
                        // 会把具体原因带出来；更新结果通知要如实展示。
                        stopReason = intent.getStringExtra(Intents.EXTRA_STOP_REASON)
                        if (restarting) restored.complete(false) else stopped.complete(Unit)
                    }
                    Intents.ACTION_CLASH_READY -> {
                        if (restarting) restored.complete(true)
                    }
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
                    addAction(Intents.ACTION_CLASH_READY)
                }, Permissions.RECEIVE_SELF_BROADCASTS)
                registered = true
                generation = StatusProvider.vpnGeneration
                sendBroadcastSelf(Intent(Intents.ACTION_CLASH_REQUEST_STOP)
                    .putExtra(Intents.EXTRA_PERIODIC_PAUSE, true))
            }

            if (generation != null) {
                if (withTimeoutOrNull(10_000) { stopped.await() } == null)
                    throw IllegalStateException(getString(R.string.notification_vpn_not_paused))
                Log.i("VPN paused for periodic profile update")
            }

            ProfileProcessor.update(this, uuid, null)
            Log.i("Periodic profile update saved")
        } finally {
            withContext(NonCancellable) {
                if (registered) {
                    try {
                        val state = withContext(Dispatchers.Main) {
                            when {
                                manuallyStopped || store.activeProfile != uuid -> getString(R.string.notification_vpn_restart_skipped)
                                StatusProvider.serviceRunning -> getString(R.string.notification_vpn_running)
                                generation != StatusProvider.vpnGeneration ||
                                    VpnService.prepare(this@ProfileWorker) != null -> getString(R.string.notification_vpn_not_restored)
                                else -> {
                                    restarting = true
                                    val started = runCatching {
                                        startService(TunService::class.intent
                                            .putExtra(Intents.EXTRA_PERIODIC_RECONNECT, true)) != null
                                    }.getOrDefault(false)
                                    if (started) Log.i("VPN restart requested after periodic profile update")
                                    if (started) null else getString(R.string.notification_vpn_not_restored)
                                }
                            }
                        }
                        val result = state ?: if (withTimeoutOrNull(20_000) { restored.await() } == true) {
                            getString(R.string.notification_vpn_restored)
                        } else {
                            // 重连失败时优先展示 TunService 带出的真实原因
                            // （例如「N 个候选节点均未在 3s 内返回 HTTP 204」），
                            // 让用户知道是连接验证没通过，而不是笼统的「未确认」。
                            stopReason?.takeIf { it.isNotBlank() }
                                ?.let { getString(R.string.notification_vpn_verify_failed, it) }
                                ?: getString(R.string.notification_vpn_not_restored)
                        }
                        onReconnect(result)
                    } finally {
                        withContext(Dispatchers.Main) { unregisterReceiver(receiver) }
                    }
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
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()

        startForegroundCompat(R.id.nf_profile_worker, notification)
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

    private fun showPeriodicResult(uuid: UUID, name: String, reason: String?, reconnect: String?) {
        val id = UndefinedIds.next()
        val title = if (reason == null) R.string.notification_periodic_success else R.string.notification_periodic_failed
        val summary = if (reason == null) {
            getString(R.string.format_update_complete, name)
        } else {
            getString(R.string.format_update_failure, name, subscriptionUrl.replace(reason, "[URL]"))
        }
        val content = if (reconnect == null) summary else "$summary\n$reconnect"

        val notification = resultBuilder(id, uuid)
            .setContentTitle(getString(title))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .build()

        val manager = NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) {
            runCatching { manager.notify(id, notification) }
                .onFailure { Log.w("Periodic update notification could not be posted", it) }
        }
    }

    companion object {
        private const val SERVICE_CHANNEL = "profile_service_channel"
        private const val RESULT_CHANNEL = "profile_result_channel"
        private val subscriptionUrl = Regex("https?://[^\\s\"')]+", RegexOption.IGNORE_CASE)
    }

    override fun onBind(intent: Intent?): IBinder {
        return Binder()
    }
}

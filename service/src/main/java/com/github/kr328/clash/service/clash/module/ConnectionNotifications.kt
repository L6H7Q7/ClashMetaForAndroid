package com.github.kr328.clash.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.resolveActiveProxyNode
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.util.sendBroadcastSelf

class ConnectionNotifications(private val service: Service) {
    private var started = false
    private var periodicReconnect = false
    private var transportReady = false
    private var profileName: String? = null
    private var successSent = false

    @Synchronized
    fun started(periodicReconnect: Boolean) {
        if (started)
            return
        started = true
        this.periodicReconnect = periodicReconnect
        finishIfReady()
    }

    @Synchronized
    fun transportReady() {
        transportReady = true
        finishIfReady()
    }

    @Synchronized
    fun profileReady(name: String) {
        profileName = name
        finishIfReady()
    }

    @Synchronized
    fun stopped(reason: String?, periodicPause: Boolean) {
        if (!started || periodicPause || (periodicReconnect && !successSent && reason == null))
            return
        if (reason != null) {
            reportFailure(service, reason)
        } else {
            post(service, R.id.nf_disconnect, R.string.notification_disconnected, reason ?: profileName)
        }
    }

    private fun finishIfReady() {
        val name = profileName ?: return
        if (!started || !transportReady || successSent)
            return
        successSent = true
        service.sendBroadcastSelf(Intent(Intents.ACTION_CLASH_READY))
        if (!periodicReconnect) {
            // 优先使用连接验证的实际出站结果：它由 Go 侧在固定选择之后
            // 重新沿组链解析并核对过，等于「真的走这个节点」。
            // 只有在拿不到验证结果时才退回界面侧的解析，避免通知与事实不符。
            val verifiedNode = StatusProvider.verifiedConnection?.node?.takeIf { it.isNotBlank() }
            val node = verifiedNode ?: runCatching {
                if (Clash.queryTunnelState().mode == TunnelState.Mode.Direct) {
                    "DIRECT"
                } else {
                    resolveActiveProxyNode(Clash.queryGroupNames(false)) { group ->
                        Clash.queryGroup(group, ProxySort.Default)
                    }
                }
            }.getOrNull() ?: service.getString(R.string.notification_node_pending)
            post(
                service,
                R.id.nf_connect_success,
                R.string.notification_connection_success,
                service.getString(R.string.notification_connected_profile_node, name, node),
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "clash_connection_events"

        fun reportFailure(context: Context, reason: String) {
            post(context, R.id.nf_connect_failure, R.string.notification_connection_failed, reason)
        }

        private fun post(context: Context, id: Int, title: Int, message: String?) {
            runCatching {
                val manager = NotificationManagerCompat.from(context)
                if (!manager.areNotificationsEnabled())
                    return
                manager.createNotificationChannel(
                    NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                        .setName(context.getText(R.string.notification_connection_channel))
                        .build()
                )
                val openApp = PendingIntent.getActivity(
                    context,
                    id,
                    Intent().setComponent(Components.MAIN_ACTIVITY),
                    pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
                )
                manager.notify(
                    id,
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_logo_service)
                        .setContentTitle(context.getText(title))
                        .setContentText(message)
                        .setContentIntent(openApp)
                        .setAutoCancel(true)
                        .build()
                )
            }.onFailure {
                Log.w("Connection notification could not be posted", it)
            }
        }
    }
}

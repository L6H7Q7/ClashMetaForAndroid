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
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.isProxyNodeLabel
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.util.sendBroadcastSelf

class ConnectionNotifications(private val service: Service) {
    private var started = false
    private var periodicReconnect = false
    private var transportReady = false
    private var profileName: String? = null

    /** 上一次真正写进通知的「配置 -> 节点」。内容没变就不重复 notify。 */
    private var lastSuccess: Pair<String, String>? = null

    @Synchronized
    fun started(periodicReconnect: Boolean) {
        if (started)
            return
        started = true
        this.periodicReconnect = periodicReconnect
        updateSuccess()
    }

    @Synchronized
    fun transportReady() {
        transportReady = true
        updateSuccess()
    }

    @Synchronized
    fun profileReady(name: String) {
        profileName = name
        updateSuccess()
    }

    @Synchronized
    fun stopped(reason: String?, periodicPause: Boolean) {
        if (!started || periodicPause || (periodicReconnect && lastSuccess == null && reason == null))
            return
        cancelSuccess()
        if (reason != null) {
            reportFailure(service, reason)
        } else {
            post(service, R.id.nf_disconnect, R.string.notification_disconnected, reason ?: profileName)
        }
    }

    /**
     * 连接成功通知的唯一入口。
     *
     * 首次是提醒；此后只要「实际出站节点」变了，就用同一个通知 ID 静默覆盖
     * （改偏好地区、定时更新后的重连、首选失败后自动恢复都会走到这里），
     * 不让通知上的节点名停在旧值上。
     */
    @Synchronized
    private fun updateSuccess() {
        val name = profileName ?: return
        if (!started || !transportReady)
            return
        val node = currentNode() ?: return
        val display = name to node
        if (lastSuccess == display)
            return
        // 定时更新触发的重连不打扰用户；运行中的静默刷新同理。
        val silent = lastSuccess != null || periodicReconnect
        lastSuccess = display
        Log.i("Connection notification: $name -> $node${if (silent) " (silent update)" else ""}")
        post(
            service,
            R.id.nf_connect_success,
            R.string.notification_connection_success,
            service.getString(R.string.notification_connected_profile_node, name, node),
            silent = silent,
        )
    }

    /**
     * 当前真实出口节点。
     *
     * 只能信任内核侧的 activeNode：它沿 MATCH 规则解析，会穿过「🌏 地区优选」
     * 这类 hidden 组。界面侧的组列表（queryGroupNames）会跳过 hidden 组，
     * 于是从机场自己的第一个组开始解，落到「自动选择」的节点上，与真实出口不符。
     * 内核尚未就绪时才退回本次连接验证的结果。
     */
    private fun currentNode(): String? {
        val fromKernel = runCatching {
            val state = Clash.queryTunnelState()
            if (state.mode == TunnelState.Mode.Direct) {
                "DIRECT"
            } else {
                state.activeNode.takeIf { it.isProxyNodeLabel() && it !in nonNodeLabels }
            }
        }.getOrNull()
        if (!fromKernel.isNullOrBlank()) {
            val verified = StatusProvider.verifiedConnection?.node
            if (!verified.isNullOrBlank() && verified != fromKernel)
                Log.w("Notification node drift: kernel=$fromKernel, verified=$verified")
            return fromKernel
        }
        return StatusProvider.verifiedConnection?.node?.takeIf { it.isNotBlank() }
    }

    private fun cancelSuccess() {
        runCatching { NotificationManagerCompat.from(service).cancel(R.id.nf_connect_success) }
    }

    companion object {
        private const val CHANNEL_ID = "clash_connection_events"

        /** 内核内置目标，不是订阅节点，不该出现在「节点」位置。 */
        private val nonNodeLabels =
            setOf("REJECT", "REJECT-DROP", "PASS", "PASS-RULE", "COMPATIBLE", "DNS")

        fun reportFailure(context: Context, reason: String) {
            post(context, R.id.nf_connect_failure, R.string.notification_connection_failed, reason)
        }

        private fun post(context: Context, id: Int, title: Int, message: String?, silent: Boolean = false) {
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
                        .setOnlyAlertOnce(true)
                        .setSilent(silent)
                        .setAutoCancel(true)
                        .build()
                )
            }.onFailure {
                Log.w("Connection notification could not be posted", it)
            }
        }
    }
}

package com.github.kr328.clash.service.clash.module

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.compat.getColorCompat
import com.github.kr328.clash.common.compat.pendingIntentFlags
import com.github.kr328.clash.common.compat.startForegroundCompat
import com.github.kr328.clash.common.constants.Components
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.util.formatSubscriptionBytes
import com.github.kr328.clash.core.util.isProxyNodeLabel
import com.github.kr328.clash.service.R
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import java.util.Locale
import java.util.concurrent.TimeUnit

class StaticNotificationModule(service: Service) : Module<Unit>(service) {
    private val store = ServiceStore(service)
    private val manager = NotificationManagerCompat.from(service)
    private var lastContent: Pair<String, String?>? = null

    private val builder = NotificationCompat.Builder(service, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_logo_service)
        .setOngoing(true)
        .setColor(service.getColorCompat(R.color.color_clash))
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .setContentIntent(
            PendingIntent.getActivity(
                service,
                R.id.nf_clash_status,
                Intent().setComponent(Components.MAIN_ACTIVITY)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                pendingIntentFlags(PendingIntent.FLAG_UPDATE_CURRENT)
            )
        )

    private fun update() {
        val status = StatusProvider.subscriptionStatus ?: return
        val node = if (StatusProvider.loadedProfile != null) {
            // 必须读内核侧的 activeNode：它沿 MATCH 规则解析，会穿过 hidden 的
            // 「🌏 地区优选」组；界面侧组列表会跳过 hidden 组，解到的往往是
            // 「自动选择」的节点，与真实出口不符。
            runCatching { Clash.queryTunnelState().activeNode }
                .getOrNull()
                ?.takeIf { it.isProxyNodeLabel() }
        } else {
            null
        }
        val region = node?.let(::nodeRegion)
        val remaining = status.remainingBytes?.takeIf { store.showNotificationRemaining }?.let {
            service.getString(R.string.notification_remaining_traffic, formatSubscriptionBytes(it))
        }
        val content = listOfNotNull(region, remaining).joinToString(" · ").ifEmpty { null }
        val display = status.name to content
        if (lastContent == display)
            return

        val notification = builder
            .setContentTitle(status.name)
            .setContentText(content)
            .build()
        manager.notify(R.id.nf_clash_status, notification)
        lastContent = display
    }

    override suspend fun run(): Unit = coroutineScope {
        var screenOn = service.getSystemService<PowerManager>()?.isInteractive ?: true
        val screen = receiveBroadcast(false, Channel.CONFLATED) {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val loaded = receiveBroadcast(capacity = Channel.CONFLATED) {
            addAction(Intents.ACTION_PROFILE_LOADED)
        }
        val refresh = ticker(TimeUnit.SECONDS.toMillis(2))
        update()
        while (true) {
            select<Unit> {
                screen.onReceive {
                    screenOn = it.action == Intent.ACTION_SCREEN_ON
                    if (screenOn) update()
                }
                loaded.onReceive { update() }
                if (screenOn) refresh.onReceive { update() }
            }
        }
    }

    companion object {
        const val CHANNEL_ID = "clash_status_channel"
        private val regionTag = Regex("·([^|]+)\\|")
        private val countryFlag = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")

        private fun nodeRegion(name: String): String? {
            val region = regionTag.find(name)?.groupValues?.get(1)?.trim()
            if (!region.isNullOrEmpty())
                return region

            val flag = countryFlag.find(name)?.value ?: return null
            val country = "${'A' + (flag.codePointAt(0) - 0x1F1E6)}${'A' + (flag.codePointAt(2) - 0x1F1E6)}"
            return Locale("", country).displayCountry.takeIf { it.isNotBlank() && it != country }
        }

        fun createNotificationChannel(service: Service) {
            NotificationManagerCompat.from(service).createNotificationChannel(
                NotificationChannelCompat.Builder(
                    CHANNEL_ID,
                    NotificationManagerCompat.IMPORTANCE_LOW
                ).setName(service.getText(R.string.clash_service_status_channel)).build()
            )
        }

        fun notifyLoadingNotification(service: Service) {
            val notification =
                NotificationCompat.Builder(service, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_logo_service)
                    .setOngoing(true)
                    .setColor(service.getColorCompat(R.color.color_clash))
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setContentTitle(service.getText(R.string.loading))
                    .build()

            service.startForegroundCompat(R.id.nf_clash_status, notification)
        }
    }
}

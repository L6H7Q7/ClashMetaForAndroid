package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.bridge.*
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

/** 节点名递归下钻的最大层数，防止策略组互相引用造成死循环 */
private const val MAX_PROXY_DEPTH = 8

/** 订阅里混在节点列表中的“假节点”关键字，命中一律视为无效 */
private val FAKE_PROXY_NAME_KEYWORDS = listOf(
    "剩余流量",
    "套餐到期",
    "建议每日更新",
    "有异常请重启",
    "距离下次重置",
)

class MainActivity : BaseActivity<MainDesign>() {
    private data class ActiveProxy(val group: String?, val node: String?)

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.fetch()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning)
                                stopClashService()
                            else
                                design.startClash()
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) {
                                startActivity(LogcatActivity::class.intent)
                            } else {
                                startActivity(LogsActivity::class.intent)
                            }
                        }
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp ->
                            startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            design.showAbout(queryAppVersionName())
                    }
                }
                design.modeRequests.onReceive {
                    val mode = it

                    design.showToast(DesignR.string.mode_switch_tips, ToastDuration.Long)

                    withClash {
                        val sessionOverride = queryOverride(Clash.OverrideSlot.Session)

                        sessionOverride.mode = mode

                        patchOverride(Clash.OverrideSlot.Session, sessionOverride)
                    }

                    design.setMode(mode)
                    // 模式切换后立即刷新一次，避免代理卡片/节点名沿用到切换前的状态
                    design.fetch()
                }
                if (clashRunning) {
                    ticker.onReceive {
                        design.fetchTraffic()
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        withProfile {
            val active = queryActive()

            setProfileName(active?.name)
            setProfileSubscription(
                total = active?.total ?: 0L,
                used = (active?.upload ?: 0L) + (active?.download ?: 0L),
                expire = active?.expire ?: 0L
            )
        }

        val active = queryActiveProxy(state.mode)

        setProxyName(active.group)
        setProxyNodeName(active.node)
    }

    /**
     * 取当前出口。
     * group：第一层策略组名（代理卡片副标题用）
     * node：沿 now 递归下钻后的真实节点名（运行卡片右侧用），下钻失败/假节点/超深度时回退为 group
     */
    private suspend fun queryActiveProxy(mode: TunnelState.Mode): ActiveProxy {
        if (!clashRunning || mode == TunnelState.Mode.Direct)
            return ActiveProxy(null, null)

        return withClash {
            val groups = runCatching { queryProxyGroupNames(false) }.getOrNull().orEmpty()
            val group = groups.firstOrNull { it == "GLOBAL" } ?: groups.firstOrNull()
                ?: return@withClash ActiveProxy(null, null)

            var current = runCatching { queryProxyGroup(group, ProxySort.Default) }.getOrNull()
                ?: return@withClash ActiveProxy(group, group)

            val visited = mutableSetOf(group)

            var depth = 0
            while (depth < MAX_PROXY_DEPTH) {
                val now = current.now

                if (isFakeProxyName(now))
                    return@withClash ActiveProxy(group, group)

                val nested = current.proxies.firstOrNull { it.name == now }?.isGroup == true

                if (!nested)
                    return@withClash ActiveProxy(group, now.takeIf { it.isNotBlank() && it != "?" } ?: group)

                if (!visited.add(now))
                    return@withClash ActiveProxy(group, group)

                current = runCatching { queryProxyGroup(now, ProxySort.Default) }.getOrNull()
                    ?: return@withClash ActiveProxy(group, group)

                depth++
            }

            ActiveProxy(group, group)
        }
    }

    /** 订阅里混在节点列表中的“假节点”（流量/到期提示），命中即视为取不到真实节点 */
    private fun isFakeProxyName(name: String?): Boolean {
        if (name.isNullOrBlank() || name == "?")
            return true

        return FAKE_PROXY_NAME_KEYWORDS.any { name.contains(it) }
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName + "\n" + Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    private fun setupShortcuts() {
        // Skip dynamic shortcut setup when the app icon is hidden.
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}

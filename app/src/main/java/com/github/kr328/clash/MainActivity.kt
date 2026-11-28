package com.github.kr328.clash

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.service.ProfileReceiver
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.store.ServiceStore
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
    private val serviceStore by lazy { ServiceStore(this) }
    private var displayedProxyNode: String? = null

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        design.fetch()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            if (!startupActionsDone) {
                                startupActionsDone = true
                                val active = withProfile { queryActive() }
                                if (active != null && active.imported) {
                                    if (active.type == Profile.Type.Url) {
                                        runCatching {
                                            ProfileReceiver.requestStartupUpdate(this@MainActivity, active.uuid)
                                        }.onFailure {
                                            Log.w("Startup subscription update could not be scheduled", it)
                                        }
                                    }
                                    if (uiStore.autoStart && !clashRunning)
                                        design.startClash(active)
                                }
                            }
                            design.fetch()
                        }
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
                                design.startClash(withProfile { queryActive() })
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenRegionPreferences ->
                            startActivity(RegionSettingsActivity::class.intent)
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
                        if (activityStarted)
                            design.fetchActiveProxy()
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)
        setRegionPreference(withContext(Dispatchers.IO) { serviceStore.regionFilter })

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

        fetchActiveProxy(state.mode)
    }

    private suspend fun MainDesign.fetchActiveProxy(
        mode: TunnelState.Mode? = null
    ) {
        val active = if (clashRunning)
            queryActiveProxyNode(mode ?: withClash { queryTunnelState().mode })
        else
            null

        if (active == displayedProxyNode)
            return
        displayedProxyNode = active
        setProxyNodeName(active)
    }

    /** 沿当前选择查找真实节点，暂时不可用时留空。 */
    private suspend fun queryActiveProxyNode(mode: TunnelState.Mode): String? {
        if (!clashRunning || mode == TunnelState.Mode.Direct)
            return null

        return withClash {
            val groups = queryProxyGroupNames(false)
            val group = groups.firstOrNull { it == "GLOBAL" }
                ?: groups.firstOrNull()
                ?: return@withClash null

            var current = queryProxyGroup(group, ProxySort.Default)

            val visited = mutableSetOf(group)

            var depth = 0
            while (depth < MAX_PROXY_DEPTH) {
                val now = current.now

                if (now.isBlank() || now == "?" || isFakeProxyName(now))
                    return@withClash null

                val selected = current.proxies.firstOrNull { it.name == now }
                    ?: return@withClash null
                if (!selected.isGroup)
                    return@withClash now

                if (!visited.add(now))
                    return@withClash null

                current = queryProxyGroup(now, ProxySort.Default)

                depth++
            }

            null
        }
    }

    /** 订阅里混在节点列表中的“假节点”（流量/到期提示），命中即视为取不到真实节点 */
    private fun isFakeProxyName(name: String): Boolean {
        return FAKE_PROXY_NAME_KEYWORDS.any { name.contains(it) }
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash(active: Profile?) {
        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        try {
            val vpnRequest = startClashService()
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: IllegalStateException) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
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

    companion object {
        private var startupActionsDone = false
    }
}

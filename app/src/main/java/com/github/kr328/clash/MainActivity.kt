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
import com.github.kr328.clash.common.Global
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
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.isProxyNodeLabel
import com.github.kr328.clash.service.clash.module.ConnectionNotifications
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.UUID
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    private val serviceStore by lazy { ServiceStore(this) }
    private var displayedProxyNode: String? = null
    private var profileReady = false
    private var startupObserver: Job? = null
    private var manualStart: Job? = null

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
                            observeStartup(design)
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
                            if (clashRunning) {
                                automaticConnectionHandled = true
                                stopClashService()
                            } else if (manualStart?.isActive != true) {
                                automaticConnectionHandled = true
                                manualStart = launch {
                                    startupUpdate?.await()
                                    if (activityStarted && !clashRunning)
                                        design.startClash(withProfile { queryActive() }, manual = true)
                                }
                            }
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenRegionPreferences ->
                            startActivity(RegionSettingsActivity::class.intent)
                        MainDesign.Request.OpenDirectRules ->
                            startActivity(DirectRulesActivity::class.intent)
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

    private fun observeStartup(design: MainDesign) {
        val startup = startupUpdate ?: beginStartupUpdate(uiStore.autoStart && !clashRunning)
            .also { startupUpdate = it }
        if (startupObserver?.isActive == true || (automaticConnectionHandled && startup.isCompleted))
            return

        startupObserver = launch {
            val expectedProfile = startup.await()
            if (!activityStarted)
                return@launch

            if (!automaticConnectionHandled) {
                automaticConnectionHandled = true
                if (expectedProfile != null && uiStore.autoStart && !clashRunning) {
                    val current = withProfile { queryActive() }
                    if (current?.uuid == expectedProfile && activityStarted && !clashRunning) {
                        Log.i("Starting automatic connection after startup preparation")
                        design.startClash(current)
                    }
                }
            }
            design.fetch()
        }
    }

    private suspend fun MainDesign.fetch() {
        val active = withProfile { queryActive() }
        val running = clashRunning
        profileReady = running && active != null && withClash {
            isProxyProfileLoaded(active.uuid.toString())
        }
        setClashRunning(running, connecting = running && !profileReady)
        setStartupUpdating(!running && uiStore.autoStart && startupUpdate?.isActive == true)
        val (regionFilter, directRuleCount) = withContext(Dispatchers.IO) {
            serviceStore.regionFilter to serviceStore.directDomains.size
        }
        setRegionPreference(regionFilter)
        setDirectRuleCount(directRuleCount)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        setProfileName(active?.name)
        setProfileSubscription(
            total = active?.total ?: 0L,
            used = (active?.upload ?: 0L) + (active?.download ?: 0L),
            expire = active?.expire ?: 0L
        )

        fetchActiveProxy(state)
    }

    private suspend fun MainDesign.fetchActiveProxy(
        state: TunnelState? = null
    ) {
        val active = if (clashRunning && profileReady)
            (state ?: withClash { queryTunnelState() }).activeNode.takeIf { it.isProxyNodeLabel() }
        else
            null

        if (active == displayedProxyNode)
            return
        displayedProxyNode = active
        setProxyNodeName(active)
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash(active: Profile?, manual: Boolean = false) {
        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        if (manual && serviceStore.regionFilter.isBlank()) {
            val profile = active.uuid.toString()
            showStartupPicker(profile, uiStore.regionOrder) { node ->
                if (clashRunning || !activityStarted || serviceStore.regionFilter.isNotBlank() ||
                    withProfile { queryActive()?.uuid } != active.uuid) return@showStartupPicker false
                if (node == null) return@showStartupPicker requestService(null)

                val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val extras = startupExtras(profile, node, ready)
                requestService(extras) && kotlinx.coroutines.withTimeoutOrNull(90000L) { ready.await() } == true
            }
        } else {
            requestService(null)
        }
    }

    private suspend fun requestService(extras: Bundle?): Boolean {
        try {
            val vpnRequest = startClashService(extras)
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK) {
                    return startClashService(extras) == null
                } else {
                    ConnectionNotifications.reportFailure(
                        this@MainActivity,
                        getString(com.github.kr328.clash.service.R.string.notification_vpn_permission_denied),
                    )
                    return false
                }
            }
            return true
        } catch (e: IllegalStateException) {
            ConnectionNotifications.reportFailure(
                this@MainActivity,
                e.message ?: getString(DesignR.string.unable_to_start_vpn),
            )
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
            return false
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
        private var startupUpdate: Deferred<UUID?>? = null
        private var automaticConnectionHandled = false

        private fun beginStartupUpdate(autoConnect: Boolean): Deferred<UUID?> = Global.async {
            val active = try {
                withProfile { queryActive() }?.takeIf { it.imported }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("Could not read the startup profile", e)
                null
            } ?: return@async null

            if (active.type == Profile.Type.Url) {
                try {
                    withProfile { updateAtStartup(active.uuid) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("Startup subscription update could not be scheduled", e)
                }
            }
            active.uuid.takeIf { autoConnect }
        }
    }
}

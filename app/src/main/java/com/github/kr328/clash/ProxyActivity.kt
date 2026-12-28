package com.github.kr328.clash

import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.design.RegionSettingsDesign.Region
import com.github.kr328.clash.design.R
import com.github.kr328.clash.design.ProxyDesign
import com.github.kr328.clash.design.model.ProxyState
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.service.store.ServiceStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class ProxyActivity : BaseActivity<ProxyDesign>() {
    override suspend fun main() {
        val serviceStore = ServiceStore(this)
        val regionOrder = Region.ordered(uiStore.regionOrder)
        val profile = withProfile { queryActive()?.uuid?.toString() }
        val mode = withClash { queryOverride(Clash.OverrideSlot.Session).mode }
        val live = profile != null && withClash { isProxyProfileLoaded(profile) }
        val names = if (profile == null) emptyList() else withClash {
            if (live)
                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable)
            else
                previewProxyGroupNames(profile, uiStore.proxyExcludeNotSelectable)
        }
        val states = List(names.size) { ProxyState("?") }
        val unorderedStates = names.indices.map { names[it] to states[it] }.toMap()
        val reloadLock = Semaphore(10)

        val design = ProxyDesign(
            this,
            mode,
            names,
            uiStore,
            canTest = live
        )

        setContentDesign(design)

        design.requests.send(ProxyDesign.Request.ReloadAll)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart, Event.ProfileChanged, Event.ProfileLoaded,
                        Event.ClashStop, Event.ServiceRecreated -> {
                            val current = withProfile { queryActive()?.uuid?.toString() }
                            val loaded = current != null && withClash { isProxyProfileLoaded(current) }
                            val groupNamesChanged = loaded && withClash {
                                queryProxyGroupNames(uiStore.proxyExcludeNotSelectable) != names
                            }
                            if (current != profile || loaded != live || groupNamesChanged ||
                                (it == Event.ProfileChanged && !live)) {
                                reopen()
                                return@onReceive
                            }
                            if (it == Event.ProfileLoaded)
                                design.requests.trySend(ProxyDesign.Request.ReloadAll)
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        ProxyDesign.Request.ReLaunch -> {
                            reopen()
                            return@onReceive
                        }
                        ProxyDesign.Request.ReloadAll -> {
                            names.indices.forEach { idx ->
                                design.requests.trySend(ProxyDesign.Request.Reload(idx))
                            }
                        }
                        is ProxyDesign.Request.Reload -> {
                            if (profile == null)
                                return@onReceive
                            launch {
                                val group = reloadLock.withPermit {
                                    withClash {
                                        if (live)
                                            queryProxyGroup(names[it.index], uiStore.proxySort)
                                        else
                                            previewProxyGroup(profile, names[it.index], uiStore.proxySort)
                                    }
                                }
                                val state = states[it.index]

                                state.now = group.now

                                val proxies = if (uiStore.proxySort == ProxySort.Default) {
                                    // Keep group and built-in controls in place. Only order selectable leaves.
                                    val leaves = group.proxies.filter { !it.isGroup && it.name !in builtins }
                                        .map { Region.sortKey(regionOrder, Region.fromNode(it.name), it.delay) to it }
                                        .sortedBy { it.first }
                                        .map { it.second }
                                        .iterator()
                                    group.proxies.map { if (it.isGroup || it.name in builtins) it else leaves.next() }
                                } else group.proxies

                                design.updateGroup(
                                    it.index,
                                    proxies,
                                    group.type == "Selector",
                                    state,
                                    unorderedStates
                                )
                            }
                        }
                        is ProxyDesign.Request.Select -> {
                            if (profile == null || states[it.index].now == it.name) return@onReceive
                            val disableRegion = serviceStore.regionFilter.isNotBlank()
                            if (disableRegion && !confirmDisableRegion(it.name)) return@onReceive
                            val switched = runCatching {
                                withClash { selectProfileProxy(profile, names[it.index], it.name, disableRegion) }
                            }.getOrDefault(false)
                            if (switched) {
                                if (disableRegion) {
                                    reopen()
                                    return@onReceive
                                }
                                states[it.index].now = it.name
                                design.requestRedrawVisible()
                            } else {
                                design.showToast(R.string.not_selected_proxy, ToastDuration.Short)
                                design.requests.trySend(ProxyDesign.Request.Reload(it.index))
                            }
                        }
                        is ProxyDesign.Request.UrlTest -> {
                            if (!live)
                                return@onReceive
                            launch {
                                withClash {
                                    healthCheck(names[it.index])
                                }

                                design.requests.send(ProxyDesign.Request.Reload(it.index))
                            }
                        }
                        is ProxyDesign.Request.PatchMode -> {
                            design.showModeSwitchTips()

                            withClash {
                                val o = queryOverride(Clash.OverrideSlot.Session)

                                o.mode = it.mode

                                patchOverride(Clash.OverrideSlot.Session, o)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun confirmDisableRegion(node: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle(R.string.region_disable_confirm)
                .setMessage(getString(R.string.region_disable_message, node))
                .setPositiveButton(R.string.region_disable_and_switch) { _, _ -> continuation.resume(true) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> continuation.resume(false) }
                .setOnCancelListener { continuation.resume(false) }
                .show()
            continuation.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
        }

    private val builtins = setOf("DIRECT", "REJECT", "REJECT-DROP", "PASS", "COMPATIBLE", "DNS")

    private fun reopen() {
        startActivity(ProxyActivity::class.intent)
        finish()
    }
}

package com.github.kr328.clash.service

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.clash.service.clash.module.ConfigurationModule
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.Selection
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.remote.IClashManager
import com.github.kr328.clash.service.remote.ILogObserver
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.sendOverrideChanged
import com.github.kr328.clash.service.util.importedDir
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class ClashManager(private val context: Context) : IClashManager,
    CoroutineScope by CoroutineScope(Dispatchers.IO) {
    private val store = ServiceStore(context)
    private var logReceiver: ReceiveChannel<LogMessage>? = null
    @Volatile
    private var preview: Pair<UUID, Map<String, ProxyGroup>>? = null

    override fun queryTunnelState(): TunnelState {
        return Clash.queryTunnelState()
    }

    override fun queryTrafficTotal(): Long {
        return Clash.queryTrafficTotal()
    }

    override fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String> {
        return Clash.queryGroupNames(excludeNotSelectable)
    }

    override fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup {
        return Clash.queryGroup(name, proxySort)
    }

    override fun isProxyProfileLoaded(profile: String): Boolean {
        return StatusProvider.serviceRunning && StatusProvider.loadedProfile?.toString() == profile
    }

    override suspend fun openPicker(profile: String, session: String): List<String> =
        withContext(Dispatchers.IO) {
            val uuid = UUID.fromString(profile)
            check(store.activeProfile == uuid && !StatusProvider.serviceRunning)
            ProfileProcessor.withImportedFiles {
                Clash.openPicker(context.importedDir.resolve(profile), session)
            }
        }

    override suspend fun probePicker(session: String, index: Int): Int =
        withContext(Dispatchers.IO) { Clash.probePicker(session, index) }

    override suspend fun previewProxyGroupNames(
        profile: String,
        excludeNotSelectable: Boolean
    ): List<String> = withContext(Dispatchers.IO) {
        val uuid = UUID.fromString(profile)
        if (store.activeProfile != uuid)
            return@withContext emptyList()

        // Cache all groups so opening another tab does not reparse the profile.
        val groups = ProfileProcessor.withImportedFiles {
            Clash.previewProxyGroups(context.importedDir.resolve(profile), false)
        }
        preview = uuid to groups
        groups.filterValues { !excludeNotSelectable || it.type == "Selector" }.keys.toList()
    }

    override suspend fun previewProxyGroup(
        profile: String,
        name: String,
        proxySort: ProxySort
    ): ProxyGroup = withContext(Dispatchers.IO) {
        val uuid = UUID.fromString(profile)
        val group = preview?.takeIf { it.first == uuid }?.second?.get(name)
            ?: return@withContext ProxyGroup("Unknown", emptyList(), "")
        val selected = SelectionDao().querySelections(uuid).firstOrNull { it.proxy == name }?.selected

        val proxies = when (proxySort) {
            ProxySort.Default -> group.proxies
            ProxySort.Title -> group.proxies.sortedBy { it.title }
            ProxySort.Delay -> group.proxies.sortedBy { it.delay }
        }
        group.copy(proxies = proxies, now = selected?.takeIf { saved ->
            proxies.any { it.name == saved }
        } ?: group.now)
    }

    override suspend fun selectProfileProxy(
        profile: String,
        group: String,
        name: String,
        disableRegion: Boolean,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val uuid = UUID.fromString(profile)
            ConfigurationModule.selectionLock.withLock {
                if (store.activeProfile != uuid || !ImportedDao().exists(uuid))
                    return@withLock false

                val regionEnabled = store.regionFilter.isNotBlank()
                if (regionEnabled && !disableRegion) return@withLock false
                val loaded = isProxyProfileLoaded(profile)
                val candidates = if (loaded)
                    Clash.queryGroup(group, ProxySort.Default)
                else
                    preview?.takeIf { it.first == uuid }?.second?.get(group)

                if (candidates == null || candidates.type != "Selector" ||
                    candidates.proxies.none { it.name == name })
                    return@withLock false

                if (regionEnabled && loaded) {
                    return@withLock selectWithRegionDisabled(uuid, group, name)
                }
                if (loaded && !Clash.patchSelector(group, name))
                    return@withLock false

                SelectionDao().setSelected(Selection(uuid, group, name))
                if (regionEnabled) store.regionFilter = ""
                true
            }
        }

    private suspend fun selectWithRegionDisabled(uuid: UUID, group: String, node: String): Boolean {
        val session = Clash.queryOverride(Clash.OverrideSlot.Session)
        val previousRegion = session.regionFilter
        val path = context.importedDir.resolve(uuid.toString())

        suspend fun reload(region: String?) {
            session.regionFilter = region
            Clash.patchOverride(Clash.OverrideSlot.Session, session)
            Clash.load(path, waitForRegion = false).await()
            SelectionDao().querySelections(uuid).forEach { Clash.patchSelector(it.proxy, it.selected) }
        }

        try {
            reload(null)
            val selection = Clash.verifyConnection(manualGroup = group, manualNode = node)
            check(selection.ok) { selection.reason }
            val recheck = Clash.verifyConnection(expected = selection.node)
            check(recheck.ok) { recheck.reason }
            SelectionDao().setSelected(Selection(uuid, group, node))
            store.regionFilter = ""
            StatusProvider.verifiedConnection = selection
            return true
        } catch (error: Exception) {
            withContext(NonCancellable) {
                reload(previousRegion)
                val restored = Clash.verifyConnection()
                StatusProvider.verifiedConnection = restored.takeIf { it.ok }
            }
            if (error is CancellationException) throw error
            Log.w("Could not switch to the requested node", error)
            return false
        }
    }

    override fun queryConfiguration(): UiConfiguration {
        return Clash.queryConfiguration()
    }

    override fun queryProviders(): ProviderList {
        return ProviderList(Clash.queryProviders())
    }

    override fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride {
        return Clash.queryOverride(slot)
    }

    override fun patchSelector(group: String, name: String): Boolean {
        return Clash.patchSelector(group, name).also {
            val current = store.activeProfile ?: return@also

            if (it) {
                SelectionDao().setSelected(Selection(current, group, name))
            } else {
                SelectionDao().removeSelected(current, group)
            }
        }
    }

    override fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride) {
        Clash.patchOverride(slot, configuration)

        context.sendOverrideChanged()
    }

    override fun clearOverride(slot: Clash.OverrideSlot) {
        Clash.clearOverride(slot)
    }

    override suspend fun healthCheck(group: String) {
        return Clash.healthCheck(group).await()
    }

    override suspend fun updateProvider(type: Provider.Type, name: String) {
        return Clash.updateProvider(type, name).await()
    }

    override fun setLogObserver(observer: ILogObserver?) {
        synchronized(this) {
            logReceiver?.apply {
                cancel()

                Clash.forceGc()
            }

            if (observer != null) {
                logReceiver = Clash.subscribeLogcat().also { c ->
                    launch {
                        try {
                            while (isActive) {
                                observer.newItem(c.receive())
                            }
                        } catch (e: CancellationException) {
                            // intended behavior
                            // ignore
                        } catch (e: Exception) {
                            Log.w("UI crashed", e)
                        } finally {
                            withContext(NonCancellable) {
                                c.cancel()

                                Clash.forceGc()
                            }
                        }
                    }
                }
            }
        }
    }
}

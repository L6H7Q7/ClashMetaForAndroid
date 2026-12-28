package com.github.kr328.clash.service.clash.module

import android.app.Service
import com.github.kr328.clash.service.StartupSelection
import kotlinx.coroutines.Deferred
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.StatusProvider
import com.github.kr328.clash.service.data.ImportedDao
import com.github.kr328.clash.service.data.SelectionDao
import com.github.kr328.clash.service.store.ServiceStore
import com.github.kr328.clash.service.util.importedDir
import com.github.kr328.clash.service.util.sendProfileLoaded
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*

class ConfigurationModule(
    service: Service,
    private val onProfileReady: (String) -> Unit,
    private val initial: Deferred<StartupSelection.Pick?>,
) : Module<ConfigurationModule.LoadException>(service) {
    data class LoadException(val message: String)

    private val store = ServiceStore(service)
    private val reload = Channel<Unit>(Channel.CONFLATED)
    private val firstProfile = CompletableDeferred<Unit>()
    val onFirstProfileReady get() = firstProfile.onAwait

    suspend fun verifyTransport(close: CloseModule, onClose: (CloseModule.RequestClose) -> Unit): Boolean =
        coroutineScope {
            val verification = async {
                selectionLock.withLock {
                    val selected = checkNotNull(StatusProvider.verifiedConnection)
                    if (selected.ranked.isEmpty()) {
                        val result = withContext(Dispatchers.IO) { Clash.verifyConnection(expected = selected.node) }
                        check(result.ok) { result.reason }
                        return@withLock
                    }
                    var active = selected.node
                    var reason = ""
                    var group = selected.group
                    val winner = verifiedRank(selected.ranked.size) { index ->
                        val node = selected.ranked[index]
                        val result = withContext(Dispatchers.IO) {
                            Clash.verifyConnection(expected = active, rankedNode = node.name)
                        }
                        // A selection error invalidates this ranking; a failed GET advances it.
                        check(result.node == node.name) { result.reason }
                        active = node.name
                        reason = result.reason
                        group = result.group
                        Log.i("ChatGPT rank ${index + 1}: ${node.name}, ok=${result.ok} $reason")
                        result.ok
                    }
                    check(winner >= 0) { "偏好地区的候选节点均未通过 ChatGPT 复测：$reason" }
                    val node = selected.ranked[winner]
                    StatusProvider.verifiedConnection = selected.copy(group = group, node = node.name, delay = node.delay)
                }
            }
            try {
                select {
                    close.onEvent { onClose(it); false }
                    verification.onAwait { true }
                }
            } finally {
                verification.cancel()
            }
        }

    override suspend fun run() {
        // Keep the same rules during profile reloads until the next connection.
        val directDomains = store.directDomains.sorted()
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        var loaded: UUID? = null
        var pick = initial.await()

        reload.trySend(Unit)

        while (true) {
            val changed: UUID? = select {
                broadcasts.onReceive {
                    if (it.action == Intents.ACTION_PROFILE_CHANGED)
                        UUID.fromString(it.getStringExtra(Intents.EXTRA_UUID))
                    else
                        null
                }
                reload.onReceive {
                    null
                }
            }

            try {
                val current = store.activeProfile
                    ?: throw NullPointerException("No profile selected")

                if (current == loaded && changed != null && changed != loaded)
                    continue

                loaded = current

                val active = ImportedDao().queryByUUID(current)
                    ?: throw NullPointerException("No profile selected")

                Clash.setAgeSecretKey(active.ageSecretKey?.takeIf { it.isNotBlank() })

                selectionLock.withLock {
                    val storedRegion = store.regionFilter.trim().takeIf { it.isNotEmpty() }
                    val requested = pick
                    pick = null
                    check(requested == null || (requested.profile == current.toString() && storedRegion == null)) {
                        "配置或地区偏好已变化，请重新选择"
                    }
                    val session = Clash.queryOverride(Clash.OverrideSlot.Session)
                    val previous = StatusProvider.verifiedConnection?.takeIf {
                        StatusProvider.loadedProfile == active.uuid &&
                            storedRegion != null && session.regionFilter == storedRegion
                    }
                    if (session.regionFilter != storedRegion || session.directDomains != directDomains) {
                        session.regionFilter = storedRegion
                        session.directDomains = directDomains
                        Clash.patchOverride(Clash.OverrideSlot.Session, session)
                    }

                    StatusProvider.loadedProfile = null
                    StatusProvider.verifiedConnection = null
                    Clash.load(
                        service.importedDir.resolve(active.uuid.toString()),
                        waitForRegion = false,
                    ).await()

                    val remove = SelectionDao().querySelections(active.uuid)
                        .filterNot { Clash.patchSelector(it.proxy, it.selected) }
                        .map { it.proxy }

                    SelectionDao().removeSelections(active.uuid, remove)

                    // 验证必须放在「恢复保存的选择」之后：
                    // 否则上一次保存的选择会把刚验证过的节点又切走，
                    // 手选时仅验证指定节点，自动连接则沿用原有优选策略。
                    val verification = withContext(Dispatchers.IO) {
                        Clash.verifyConnection(
                            manualNode = requested?.node.orEmpty(),
                            previousNode = previous?.node.orEmpty()
                        )
                    }.also {
                        check(requested == null || !it.ok || it.node == requested.node) { "实际出口与所选节点不符" }
                    }
                    if (!verification.ok) {
                        val reason = verification.reason.ifBlank { "ChatGPT 检测未通过" }
                        if (previous == null || verification.node != previous.node) {
                            throw IllegalStateException(reason)
                        }
                        ConnectionNotifications.reportFailure(service, reason)
                        StatusProvider.verifiedConnection = previous
                    } else {
                        StatusProvider.verifiedConnection = verification
                    }
                    StatusProvider.loadedProfile = active.uuid
                    Log.i(
                        "Connection verified: ${verification.group} -> " +
                            "${verification.node} (${verification.delay}ms, " +
                            "${verification.passed}/${verification.checked} passed)"
                    )
                }

                StatusProvider.currentProfile = active.name
                val remaining = active.total.takeIf { it > 0 }?.let { total ->
                    (total - active.upload.coerceIn(0, total) - active.download.coerceIn(0, total))
                        .coerceAtLeast(0)
                }
                StatusProvider.subscriptionStatus = StatusProvider.Companion.SubscriptionStatus(active.name, remaining)

                onProfileReady(active.name)
                firstProfile.complete(Unit)
                service.sendProfileLoaded(current)

                Log.d("Profile ${active.name} loaded")
            } catch (e: Exception) {
                return enqueueEvent(LoadException(e.message ?: "Unknown"))
            }
        }
    }

    companion object {
        internal val selectionLock = Mutex()
    }
}

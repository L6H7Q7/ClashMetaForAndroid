package com.github.kr328.clash.service.clash.module

import android.app.Service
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
) : Module<ConfigurationModule.LoadException>(service) {
    data class LoadException(val message: String)

    private val store = ServiceStore(service)
    private val reload = Channel<Unit>(Channel.CONFLATED)
    private val firstProfile = CompletableDeferred<Unit>()
    val onFirstProfileReady get() = firstProfile.onAwait

    override suspend fun run() {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_PROFILE_CHANGED)
            addAction(Intents.ACTION_OVERRIDE_CHANGED)
        }

        var loaded: UUID? = null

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
                    val session = Clash.queryOverride(Clash.OverrideSlot.Session)
                    val previous = StatusProvider.verifiedConnection?.takeIf {
                        StatusProvider.loadedProfile == active.uuid &&
                            storedRegion != null && session.regionFilter == storedRegion
                    }
                    if (session.regionFilter != storedRegion) {
                        session.regionFilter = storedRegion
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
                    // 通知就会撒谎。Go 侧会把通过 ChatGPT 检测的最快节点
                    // 固定下来，并在返回前复核实际出站。
                    val verification = withContext(Dispatchers.IO) {
                        Clash.verifyConnection(previousNode = previous?.node.orEmpty())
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

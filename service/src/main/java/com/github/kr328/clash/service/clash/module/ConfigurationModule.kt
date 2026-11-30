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

                // 把地区偏好注入 session override。
                //
                // 为什么必须在这里做：ClashRuntime 在启动与销毁时都会调用
                // clearOverride(Session)，所以界面上写进 session 的任何内容在 VPN
                // 重启后都会丢失。而 Go 侧 patchRegionFilter 正是在 Clash.load()
                // 触发的配置处理链里读取该字段，因此注入点必须紧挨 load 之前。
                //
                // 未勾选任何地区时写入 null：Go 侧看到空值仍会剔除自动组里的假节点，
                // 只是不新增「🌏 地区优选」组，行为等同于「未启用地区优选」。
                run {
                    val regionFilter = store.regionFilter.trim()
                    val sessionOverride = Clash.queryOverride(Clash.OverrideSlot.Session)

                    if (sessionOverride.regionFilter != regionFilter.takeIf { it.isNotEmpty() }) {
                        sessionOverride.regionFilter = regionFilter.takeIf { it.isNotEmpty() }

                        Clash.patchOverride(Clash.OverrideSlot.Session, sessionOverride)
                    }
                }

                selectionLock.withLock {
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
                    // 通知就会撒谎。Go 侧会把通过 YouTube 检测的最快节点
                    // 固定下来，并在返回前复核实际出站。
                    val verification = withContext(Dispatchers.IO) { Clash.verifyConnection() }
                    if (!verification.ok) {
                        throw IllegalStateException(
                            verification.reason.ifBlank { "YouTube 检测未通过" }
                        )
                    }

                    StatusProvider.verifiedConnection = verification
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

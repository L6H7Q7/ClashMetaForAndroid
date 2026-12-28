package com.github.kr328.clash.service.remote

import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.core.model.*
import com.github.kr328.kaidl.BinderInterface

@BinderInterface
interface IClashManager {
    fun queryTunnelState(): TunnelState
    fun queryTrafficTotal(): Long
    fun queryProxyGroupNames(excludeNotSelectable: Boolean): List<String>
    fun queryProxyGroup(name: String, proxySort: ProxySort): ProxyGroup
    fun isProxyProfileLoaded(profile: String): Boolean
    suspend fun openPicker(profile: String, session: String): List<String>
    suspend fun probePicker(session: String, index: Int): Int
    suspend fun previewProxyGroupNames(profile: String, excludeNotSelectable: Boolean): List<String>
    suspend fun previewProxyGroup(profile: String, name: String, proxySort: ProxySort): ProxyGroup
    suspend fun selectProfileProxy(profile: String, group: String, name: String, disableRegion: Boolean): Boolean
    fun queryConfiguration(): UiConfiguration
    fun queryProviders(): ProviderList

    fun patchSelector(group: String, name: String): Boolean

    suspend fun healthCheck(group: String)
    suspend fun updateProvider(type: Provider.Type, name: String)

    fun queryOverride(slot: Clash.OverrideSlot): ConfigurationOverride
    fun patchOverride(slot: Clash.OverrideSlot, configuration: ConfigurationOverride)
    fun clearOverride(slot: Clash.OverrideSlot)

    fun setLogObserver(observer: ILogObserver?)
}

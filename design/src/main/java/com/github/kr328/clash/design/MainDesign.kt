package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.widget.PopupMenu
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.formatSubscriptionBytes
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignMainBinding
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.root
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainDesign(context: Context) : Design<MainDesign.Request>(context) {
    enum class Request {
        ToggleStatus,
        OpenProxy,
        OpenRegionPreferences,
        OpenDirectRules,
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenSettings,
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    private var currentMode: TunnelState.Mode = TunnelState.Mode.Rule

    val modeRequests = Channel<TunnelState.Mode>(Channel.UNLIMITED)

    override val root: View
        get() = binding.root

    suspend fun setRegionPreference(filter: String) {
        withContext(Dispatchers.Main) {
            binding.regionSelection = RegionSettingsDesign.Region.selectedFrom(filter)
                .firstOrNull()
                ?.let { context.getString(it.titleRes) }
                ?: context.getString(R.string.not_selected)
        }
    }

    suspend fun setDirectRuleCount(count: Int) {
        withContext(Dispatchers.Main) {
            binding.directRuleCount = context.resources.getQuantityString(R.plurals.direct_rule_count, count, count)
        }
    }

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name?.takeIf { it.isNotBlank() }
        }
    }

    /**
     * 订阅用量（来自订阅响应头 subscription-userinfo），显示在代理卡片的配置名下方。
     *
     * @param total 总流量字节数，0 表示订阅未提供
     * @param used 已用流量字节数（upload + download）
     * @param expire 到期时间毫秒时间戳，0 表示订阅未提供
     */
    suspend fun setProfileSubscription(total: Long, used: Long, expire: Long) {
        withContext(Dispatchers.Main) {
            binding.profileSubscription = formatSubscription(total, used, expire)
        }
    }

    private fun formatSubscription(total: Long, used: Long, expire: Long): String? {
        if (total <= 0L || expire <= 0L)
            return null

        val remain = (total - used).coerceAtLeast(0L)
        val amount = formatSubscriptionBytes(remain)
        val expireText = SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(expire))

        return context.getString(R.string.format_profile_subscription, amount, expireText)
    }


    suspend fun setClashRunning(running: Boolean, connecting: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
            binding.clashConnecting = connecting
        }
    }

    suspend fun setStartupUpdating(updating: Boolean) {
        withContext(Dispatchers.Main) {
            binding.startupUpdating = updating
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            val description = value.trafficTotal()
            if (binding.forwarded != description)
                binding.forwarded = description
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            currentMode = mode

            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    /** 运行卡片第二行显示当前节点名。 */
    suspend fun setProxyNodeName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.proxyNodeName = name?.takeIf { it.isNotBlank() }
        }
    }

    fun showModeMenu() {
        val menu = PopupMenu(context, binding.modeCard)

        menu.menuInflater.inflate(R.menu.menu_mode, menu.menu)

        when (currentMode) {
            TunnelState.Mode.Direct -> menu.menu.findItem(R.id.direct_mode).isChecked = true
            TunnelState.Mode.Global -> menu.menu.findItem(R.id.global_mode).isChecked = true
            TunnelState.Mode.Rule -> menu.menu.findItem(R.id.rule_mode).isChecked = true
            else -> {}
        }

        menu.setOnMenuItemClickListener {
            val mode = when (it.itemId) {
                R.id.rule_mode -> TunnelState.Mode.Rule
                R.id.global_mode -> TunnelState.Mode.Global
                R.id.direct_mode -> TunnelState.Mode.Direct
                else -> return@setOnMenuItemClickListener false
            }

            it.isChecked = true

            modeRequests.trySend(mode)

            true
        }

        menu.show()
    }

    suspend fun setHasProviders(has: Boolean) {
        withContext(Dispatchers.Main) {
            binding.hasProviders = has
        }
    }


    init {
        binding.self = this

        // 首帧兜底：流量数据尚未到达时，不要渲染成「null Forwarded」
        binding.forwarded = 0L.trafficTotal()

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}

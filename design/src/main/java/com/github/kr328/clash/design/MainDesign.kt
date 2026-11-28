package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import com.github.kr328.clash.core.model.TunnelState
import com.github.kr328.clash.core.util.trafficTotal
import com.github.kr328.clash.design.databinding.DesignAboutBinding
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
        OpenProfiles,
        OpenProviders,
        OpenLogs,
        OpenSettings,
        OpenHelp,
        OpenAbout,
    }

    private val binding = DesignMainBinding
        .inflate(context.layoutInflater, context.root, false)

    private var currentMode: TunnelState.Mode = TunnelState.Mode.Rule

    private var proxyGroupName: String? = null

    val modeRequests = Channel<TunnelState.Mode>(Channel.UNLIMITED)

    override val root: View
        get() = binding.root

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            // 配置卡片第二行：配置名；没选配置时显示「未选择」
            binding.profileName = name?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.not_selected)
        }
    }

    /**
     * 订阅用量（来自订阅响应头 subscription-userinfo），渲染在配置卡片第三行。
     *
     * @param total 总流量字节数，0 表示订阅未提供
     * @param used 已用流量字节数（upload + download）
     * @param expire 到期时间毫秒时间戳，0 表示订阅未提供
     */
    suspend fun setProfileSubscription(total: Long, used: Long, expire: Long) {
        withContext(Dispatchers.Main) {
            // 订阅没提供用量时传 null，第三行整行隐藏（不留空行）
            binding.profileSubscription = formatSubscription(total, used, expire)
        }
    }

    private fun formatSubscription(total: Long, used: Long, expire: Long): String? {
        if (total <= 0L || expire <= 0L)
            return null

        val remain = (total - used).coerceAtLeast(0L)
        val amount = formatBytes(remain)
        val expireText = SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(expire))

        return context.getString(R.string.format_profile_subscription, amount, expireText)
    }

    private fun formatBytes(bytes: Long): String {
        val gib = bytes.toDouble() / 1024 / 1024 / 1024

        return when {
            gib >= 1024 -> String.format(Locale.US, "%.2f TB", gib / 1024)
            gib >= 1 -> String.format(Locale.US, "%.2f GB", gib)
            else -> String.format(Locale.US, "%.0f MB", gib * 1024)
        }
    }

    suspend fun setClashRunning(running: Boolean) {
        withContext(Dispatchers.Main) {
            binding.clashRunning = running
        }
    }

    suspend fun setForwarded(value: Long) {
        withContext(Dispatchers.Main) {
            binding.forwarded = value.trafficTotal()
        }
    }

    suspend fun setMode(mode: TunnelState.Mode) {
        withContext(Dispatchers.Main) {
            currentMode = mode

            binding.mode = when (mode) {
                TunnelState.Mode.Direct -> context.getString(R.string.direct_mode)
                // 全局模式默认出口是 DIRECT，加一句提示避免误判为没连上
                TunnelState.Mode.Global -> context.getString(R.string.global_mode_hint)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }

            applyProxySubtext()
        }
    }

    /** 代理卡片副标题：当前策略组名；Direct 模式下显示「直连（DIRECT）」 */
    suspend fun setProxyName(name: String?) {
        withContext(Dispatchers.Main) {
            proxyGroupName = name

            applyProxySubtext()
        }
    }

    /** 运行卡片标题行右侧：递归下钻得到的真实出口节点名 */
    suspend fun setProxyNodeName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.proxyNodeName = name?.takeIf { it.isNotBlank() }
        }
    }

    private fun applyProxySubtext() {
        binding.proxySubtext = when {
            currentMode == TunnelState.Mode.Direct -> context.getString(R.string.proxy_direct)
            else -> proxyGroupName?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.not_selected_proxy)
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

    suspend fun showAbout(versionName: String) {
        withContext(Dispatchers.Main) {
            val binding = DesignAboutBinding.inflate(context.layoutInflater).apply {
                this.versionName = versionName
            }

            AlertDialog.Builder(context)
                .setView(binding.root)
                .show()
        }
    }

    init {
        binding.self = this

        // 首帧兜底：流量数据尚未到达时，不要渲染成「null Forwarded」
        binding.forwarded = 0L.trafficTotal()

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)

        applyProxySubtext()
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
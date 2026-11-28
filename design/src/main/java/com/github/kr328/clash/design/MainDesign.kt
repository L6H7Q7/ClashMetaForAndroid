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

    val modeRequests = Channel<TunnelState.Mode>(Channel.UNLIMITED)

    override val root: View
        get() = binding.root

    suspend fun setProfileName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.profileName = name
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
                TunnelState.Mode.Global -> context.getString(R.string.global_mode)
                TunnelState.Mode.Rule -> context.getString(R.string.rule_mode)
                else -> context.getString(R.string.rule_mode)
            }
        }
    }

    suspend fun setProxyName(name: String?) {
        withContext(Dispatchers.Main) {
            binding.proxyName = name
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

        binding.colorClashStarted = context.resolveThemedColor(com.google.android.material.R.attr.colorPrimary)
        binding.colorClashStopped = context.resolveThemedColor(R.attr.colorClashStopped)
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}
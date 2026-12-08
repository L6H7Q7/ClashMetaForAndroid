package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import com.github.kr328.clash.design.databinding.DesignSettingsDirectRulesBinding
import com.github.kr328.clash.design.dialog.requestModelTextInput
import com.github.kr328.clash.design.preference.clickable
import com.github.kr328.clash.design.preference.preferenceScreen
import com.github.kr328.clash.design.preference.tips
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.net.IDN
import java.util.Locale

class DirectRulesDesign(context: Context) : Design<DirectRulesDesign.Request>(context) {
    sealed interface Request {
        data object Add : Request
        data class Remove(val domain: String) : Request
    }

    private val binding = DesignSettingsDirectRulesBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)
    }

    fun showDomains(domains: Set<String>) {
        val screen = preferenceScreen(context) {
            tips(R.string.direct_rules_tips)
            domains.sorted().forEach { domain ->
                clickable(R.string.delete, R.drawable.ic_outline_delete) {
                    title = domain
                    summary = context.getText(R.string.delete)
                    clicked { confirmRemove(domain) }
                }
            }
            clickable(R.string.direct_rule_add, R.drawable.ic_baseline_add) {
                clicked { requests.trySend(Request.Add) }
            }
        }
        binding.content.removeAllViews()
        binding.content.addView(screen.root)
    }

    suspend fun requestDomain(domains: Set<String>): String? {
        val entered = context.requestModelTextInput(
            initial = null,
            reset = null,
            title = context.getText(R.string.direct_rule_add),
            hint = "example.com",
            error = context.getText(R.string.direct_rule_invalid),
            validator = { text -> normalizeDomain(text)?.let { it !in domains } == true },
        )
        return entered?.let(::normalizeDomain)
    }

    suspend fun showSavedForNextConnection() =
        showToast(R.string.direct_rules_saved, ToastDuration.Long)

    private fun confirmRemove(domain: String) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.direct_rule_delete)
            .setMessage(domain)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> requests.trySend(Request.Remove(domain)) }
            .show()
    }

    private fun normalizeDomain(text: String): String? {
        val ascii = try {
            IDN.toASCII(text.trim(), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT).removeSuffix(".")
        } catch (_: IllegalArgumentException) {
            return null
        }
        return ascii.takeIf {
            it.length <= 253 && '.' in it && it.split('.').none(String::isEmpty) &&
                it.substringAfterLast('.').any(Char::isLetter)
        }
    }
}

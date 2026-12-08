package com.github.kr328.clash

import com.github.kr328.clash.design.DirectRulesDesign
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class DirectRulesActivity : BaseActivity<DirectRulesDesign>() {
    override suspend fun main() {
        val store = ServiceStore(this)
        val design = DirectRulesDesign(this)
        setContentDesign(design)
        var domains = withContext(Dispatchers.IO) { store.directDomains }
        design.showDomains(domains)

        for (request in design.requests) {
            val updated = when (request) {
                DirectRulesDesign.Request.Add -> {
                    val domain = design.requestDomain(domains) ?: continue
                    domains + domain
                }
                is DirectRulesDesign.Request.Remove -> domains - request.domain
            }
            if (updated != domains) {
                withContext(Dispatchers.IO) { store.directDomains = updated }
                domains = updated
                design.showDomains(domains)
                if (clashRunning) design.showSavedForNextConnection()
            }
        }
    }
}

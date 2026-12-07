package com.github.kr328.clash

import com.github.kr328.clash.design.RegionSettingsDesign
import com.github.kr328.clash.service.util.sendOverrideChanged
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class RegionSettingsActivity : BaseActivity<RegionSettingsDesign>() {
    override suspend fun main() {
        val design = RegionSettingsDesign(this)

        setContentDesign(design)

        val store = ServiceStore(this)
        val initial = store.regionFilter
        defer {
            if (store.regionFilter != initial) sendOverrideChanged()
        }

        while (isActive) {
            select<Unit> {
                events.onReceive {

                }
                design.requests.onReceive {

                }
            }
        }
    }
}

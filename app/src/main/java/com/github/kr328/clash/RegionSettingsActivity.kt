package com.github.kr328.clash

import com.github.kr328.clash.design.RegionSettingsDesign
import com.github.kr328.clash.service.util.sendOverrideChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select

class RegionSettingsActivity : BaseActivity<RegionSettingsDesign>() {
    override suspend fun main() {
        val design = RegionSettingsDesign(this)

        setContentDesign(design)

        defer {
            // 地区勾选已经写进 ServiceStore。这里广播 override 变更，让
            // ConfigurationModule 重新加载配置，从而把新的 region-filter 注入
            // session override 并重建「🌏 地区优选」组。
            // 没有实际变更时多发一次也无害：重载是幂等的，且仅在 Clash 运行中
            // 才会被 ConfigurationModule 收到。
            sendOverrideChanged()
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

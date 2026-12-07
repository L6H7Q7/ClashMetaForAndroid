package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import com.github.kr328.clash.design.databinding.DesignSettingsRegionBinding
import com.github.kr328.clash.design.preference.OnChangedListener
import com.github.kr328.clash.design.preference.SwitchPreference
import com.github.kr328.clash.design.preference.category
import com.github.kr328.clash.design.preference.preferenceScreen
import com.github.kr328.clash.design.preference.switch
import com.github.kr328.clash.design.preference.tips
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.store.ServiceStore
import kotlinx.coroutines.Dispatchers
import kotlin.reflect.KMutableProperty0

class RegionSettingsDesign(context: Context) : Design<Unit>(context) {
    /**
     * 与 Go 侧 knownRegions 一一对应的 11 个地区。
     * 枚举声明顺序只用于展示开关，勾选顺序单独保存。
     */
    enum class Region(val key: String, val titleRes: Int) {
        HongKong("香港", R.string.region_hong_kong),
        Taiwan("台湾", R.string.region_taiwan),
        Japan("日本", R.string.region_japan),
        Singapore("新加坡", R.string.region_singapore),
        UnitedStates("美国", R.string.region_united_states),
        Korea("韩国", R.string.region_korea),
        UnitedKingdom("英国", R.string.region_united_kingdom),
        Germany("德国", R.string.region_germany),
        France("法国", R.string.region_france),
        Netherlands("荷兰", R.string.region_netherlands),
        Thailand("泰国", R.string.region_thailand);

        companion object {
            internal fun selectedFrom(filter: String): List<Region> {
                return filter.split(',')
                    .mapNotNull { field -> entries.firstOrNull { it.key == field.trim() } }
                    .distinct()
            }
        }
    }

    private val store = ServiceStore(context)
    private val switches = mutableMapOf<Region, SwitchPreference>()

    private val binding = DesignSettingsRegionBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    // 11 个开关各自需要一个 KMutableProperty0<Boolean>，无法在运行时凭空造出属性，
    // 因此逐个声明。真正的读写都委托给 currentRegions/setSelected。
    var hongKong: Boolean
        get() = isSelected(Region.HongKong)
        set(value) = setSelected(Region.HongKong, value)

    var taiwan: Boolean
        get() = isSelected(Region.Taiwan)
        set(value) = setSelected(Region.Taiwan, value)

    var japan: Boolean
        get() = isSelected(Region.Japan)
        set(value) = setSelected(Region.Japan, value)

    var singapore: Boolean
        get() = isSelected(Region.Singapore)
        set(value) = setSelected(Region.Singapore, value)

    var unitedStates: Boolean
        get() = isSelected(Region.UnitedStates)
        set(value) = setSelected(Region.UnitedStates, value)

    var korea: Boolean
        get() = isSelected(Region.Korea)
        set(value) = setSelected(Region.Korea, value)

    var unitedKingdom: Boolean
        get() = isSelected(Region.UnitedKingdom)
        set(value) = setSelected(Region.UnitedKingdom, value)

    var germany: Boolean
        get() = isSelected(Region.Germany)
        set(value) = setSelected(Region.Germany, value)

    var france: Boolean
        get() = isSelected(Region.France)
        set(value) = setSelected(Region.France, value)

    var netherlands: Boolean
        get() = isSelected(Region.Netherlands)
        set(value) = setSelected(Region.Netherlands, value)

    var thailand: Boolean
        get() = isSelected(Region.Thailand)
        set(value) = setSelected(Region.Thailand, value)

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            tips(R.string.region_preference_tips)

            category(R.string.region_category)

            Region.values().forEach { region ->
                switches[region] = switch(
                    value = propertyOf(region),
                    title = region.titleRes,
                    valueDispatcher = Dispatchers.Main.immediate,
                ) {
                    listener = OnChangedListener(::updateSwitches)
                }
            }
        }

        binding.content.addView(screen.root)
        updateSwitches()
    }

    private fun propertyOf(region: Region): KMutableProperty0<Boolean> = when (region) {
        Region.HongKong -> this::hongKong
        Region.Taiwan -> this::taiwan
        Region.Japan -> this::japan
        Region.Singapore -> this::singapore
        Region.UnitedStates -> this::unitedStates
        Region.Korea -> this::korea
        Region.UnitedKingdom -> this::unitedKingdom
        Region.Germany -> this::germany
        Region.France -> this::france
        Region.Netherlands -> this::netherlands
        Region.Thailand -> this::thailand
    }

    private fun currentRegion(): Region? = Region.selectedFrom(store.regionFilter).firstOrNull()

    private fun isSelected(region: Region): Boolean = region == currentRegion()

    private fun updateSwitches() {
        val selected = currentRegion()
        switches.forEach { (region, preference) -> preference.checked = region == selected }
    }

    private fun setSelected(region: Region, selected: Boolean) {
        if (selected) {
            store.regionFilter = region.key
        } else if (isSelected(region)) {
            store.regionFilter = ""
        }
    }
}

package com.github.kr328.clash.design

import android.content.Context
import android.view.View
import com.github.kr328.clash.design.databinding.DesignSettingsRegionBinding
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.kr328.clash.design.databinding.PreferenceSwitchBinding
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.util.applyFrom
import com.github.kr328.clash.design.util.bindAppBarElevation
import com.github.kr328.clash.design.util.layoutInflater
import com.github.kr328.clash.design.util.root
import com.github.kr328.clash.service.store.ServiceStore

class RegionSettingsDesign(context: Context) : Design<Unit>(context) {
    /**
     * 与 Go 侧 knownRegions 一一对应的 11 个地区。
     * 枚举顺序为初始顺序，拖动排序独立于偏好开关。
     */
    enum class Region(val key: String, val country: String, val titleRes: Int) {
        HongKong("香港", "HK", R.string.region_hong_kong),
        Taiwan("台湾", "TW", R.string.region_taiwan),
        Japan("日本", "JP", R.string.region_japan),
        Singapore("新加坡", "SG", R.string.region_singapore),
        UnitedStates("美国", "US", R.string.region_united_states),
        Korea("韩国", "KR", R.string.region_korea),
        UnitedKingdom("英国", "GB", R.string.region_united_kingdom),
        Germany("德国", "DE", R.string.region_germany),
        France("法国", "FR", R.string.region_france),
        Netherlands("荷兰", "NL", R.string.region_netherlands),
        Thailand("泰国", "TH", R.string.region_thailand);

        companion object {
            fun ordered(saved: String): List<Region> = (selectedFrom(saved) + entries).distinct()

            private val flag = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
            private val code = Regex("(?<![A-Za-z])(HK|TW|JP|SG|US|KR|GB|DE|FR|NL|TH)(?![A-Za-z])", RegexOption.IGNORE_CASE)

            fun fromNode(name: String): Region? {
                val tag = name.substringAfter('·', "").substringBefore('|').trim()
                entries.firstOrNull { it.key == tag }?.let { return it }
                entries.firstOrNull { name.contains(it.key) }?.let { return it }
                val country = flag.find(name)?.value?.let {
                    val a = 'A' + (it.codePointAt(0) - 0x1F1E6)
                    val b = 'A' + (it.codePointAt(2) - 0x1F1E6)
                    "$a$b"
                } ?: code.find(name)?.value?.uppercase()
                return entries.firstOrNull { it.country == country }
            }

            fun sortKey(order: List<Region>, region: Region?, delay: Int?): Int {
                val position = region?.let(order::indexOf)?.takeIf { it >= 0 } ?: order.size
                return position * 65536 + (delay?.takeIf { it in 1..65534 } ?: 65535)
            }

            internal fun selectedFrom(filter: String): List<Region> {
                return filter.split(',')
                    .mapNotNull { field -> entries.firstOrNull { it.key == field.trim() } }
                    .distinct()
            }
        }
    }

    private val store = ServiceStore(context)
    private val ui = UiStore(context)
    private val order = Region.ordered(ui.regionOrder).toMutableList()
    private val binding = DesignSettingsRegionBinding.inflate(context.layoutInflater, context.root, false)
    override val root: View get() = binding.root

    private class Row(view: View, val item: PreferenceSwitchBinding? = null) :
        RecyclerView.ViewHolder(view)

    private val rows = object : RecyclerView.Adapter<Row>() {
        override fun getItemCount() = order.size + 1
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
            if (viewType == 0) return Row(TextView(context).apply {
                setText(R.string.region_preference_tips)
                val inset = resources.getDimensionPixelSize(R.dimen.item_tailing_margin)
                setPadding(inset, inset, inset, inset)
            })
            val item = PreferenceSwitchBinding.inflate(context.layoutInflater, parent, false)
            item.summaryView.visibility = View.GONE
            item.iconView.setBackgroundResource(R.drawable.ic_region_drag)
            return Row(item.root, item)
        }

        override fun onBindViewHolder(holder: Row, position: Int) {
            val item = holder.item ?: return
            val region = order[position - 1]
            item.titleView.setText(region.titleRes)
            item.switchView.isChecked = selected() == region
            item.root.setOnClickListener {
                val old = selected()
                store.regionFilter = if (old == region) "" else region.key
                if (old != null && old != region) notifyItemChanged(order.indexOf(old) + 1)
                notifyItemChanged(order.indexOf(region) + 1)
            }
        }
    }

    private fun selected() = Region.selectedFrom(store.regionFilter).firstOrNull()

    init {
        binding.self = this
        binding.activityBarLayout.applyFrom(context)
        binding.scrollRoot.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = rows
            bindAppBarElevation(binding.activityBarLayout)
        }
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun getDragDirs(list: RecyclerView, holder: RecyclerView.ViewHolder) =
                if (holder.itemViewType == 0) 0 else super.getDragDirs(list, holder)

            override fun onMove(list: RecyclerView, source: RecyclerView.ViewHolder,
                                target: RecyclerView.ViewHolder): Boolean {
                val from = source.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from <= 0 || to <= 0) return false
                order.add(to - 1, order.removeAt(from - 1))
                rows.notifyItemMoved(from, to)
                ui.regionOrder = order.joinToString(",") { it.key }
                return true
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
        }).attachToRecyclerView(binding.scrollRoot)
    }
}

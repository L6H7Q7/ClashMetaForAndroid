package com.github.kr328.clash

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.github.kr328.clash.design.RegionSettingsDesign.Region
import com.github.kr328.clash.service.StartupSelection
import com.github.kr328.clash.core.util.isProxyNodeLabel
import com.github.kr328.clash.util.withClash
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.UUID

internal fun startupExtras(profile: String, node: String, ready: CompletableDeferred<Boolean>) =
    Bundle().apply {
        putString(StartupSelection.EXTRA_PROFILE, profile)
        putString(StartupSelection.EXTRA_NODE, node)
        putParcelable(StartupSelection.EXTRA_RESULT, object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                ready.complete(resultCode == 1)
            }
        })
    }

private data class Node(val index: Int, val name: String, val region: Region?, var delay: Int? = null)

private class NodeList(private val order: List<Region>) : BaseAdapter() {
    val nodes = mutableListOf<Node>()
    fun sort() {
        nodes.sortWith(compareBy<Node> { Region.sortKey(order, it.region, it.delay) }.thenBy { it.index })
        notifyDataSetChanged()
    }

    override fun getCount() = nodes.size
    override fun getItem(position: Int) = nodes[position]
    override fun getItemId(position: Int) = getItem(position).index.toLong()
    override fun hasStableIds() = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: View.inflate(parent.context, android.R.layout.simple_list_item_2, null)
        val node = getItem(position)
        val delay = when (node.delay) {
            null -> "测速中…"
            0 -> "超时或不可用"
            else -> "${node.delay} ms"
        }
        view.findViewById<TextView>(android.R.id.text1).text = node.name
        view.findViewById<TextView>(android.R.id.text2).text = "${node.region?.key ?: "其他"}  ·  $delay"
        return view
    }
}

internal suspend fun MainActivity.showStartupPicker(
    profile: String,
    savedOrder: String,
    connect: suspend (String?) -> Boolean
) = coroutineScope {
    val session = UUID.randomUUID().toString()
    val order = Region.ordered(savedOrder)
    val adapter = NodeList(order)
    val actions = Channel<Node?>(1)
    val dialog = MaterialAlertDialogBuilder(this@showStartupPicker)
        .setTitle("正在读取节点…")
        .setAdapter(adapter, null)
        .setNegativeButton(android.R.string.cancel, null)
        .setNeutralButton("重新测速", null)
        .setOnDismissListener { actions.close() }
        .show()
    val refresh = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
    val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
    refresh.isEnabled = false
    refresh.setOnClickListener { actions.trySend(null) }
    dialog.listView.setOnItemClickListener { _, _, _, id ->
        actions.trySend(adapter.nodes.first { it.index.toLong() == id })
    }
    try {
        val names = withClash { openPicker(profile, session) }
        if (!dialog.isShowing) return@coroutineScope
        if (names.isEmpty()) {
            dialog.dismiss()
            connect(null) // Direct mode has no selectable exit.
            return@coroutineScope
        }
        names.forEachIndexed { index, name ->
            if (name.isProxyNodeLabel()) adapter.nodes.add(Node(index, name, Region.fromNode(name)))
        }
        val total = adapter.count
        check(total > 0)
        adapter.sort()
        while (dialog.isShowing) {
            refresh.isEnabled = false
            val queue = adapter.nodes.toList().iterator()
            adapter.nodes.forEach { it.delay = null }
            adapter.notifyDataSetChanged()
            var completed = 0
            dialog.setTitle("选择节点 · 0/$total")
            val probes = launch {
                // All queue and view mutations run on Main. Only the remote probes run on IO.
                coroutineScope {
                    repeat(minOf(8, total)) {
                        launch {
                            while (isActive && queue.hasNext()) {
                                val node = queue.next()
                                node.delay = try {
                                    withClash { probePicker(session, node.index) }.coerceAtLeast(0)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    0
                                }
                                completed++
                                dialog.setTitle("选择节点 · $completed/$total")
                                adapter.notifyDataSetChanged()
                            }
                        }
                    }
                }
                // Keep rows still during measurement so a tap cannot land on a moving target.
                adapter.sort()
                refresh.isEnabled = true
            }
            val action = actions.receiveCatching()
            probes.cancel()
            if (action.isClosed) break
            val node = action.getOrNull() ?: continue
            dialog.listView.isEnabled = false
            refresh.isEnabled = false
            cancel.isEnabled = false
            dialog.setCancelable(false)
            dialog.setTitle("正在连接 ${node.name}")
            if (connect(node.name)) break
            Toast.makeText(this@showStartupPicker, "连接失败，请重新选择节点", Toast.LENGTH_LONG).show()
            dialog.setCancelable(true)
            cancel.isEnabled = true
            dialog.listView.isEnabled = true
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Toast.makeText(this@showStartupPicker, "无法读取节点，请检查当前配置或更新订阅", Toast.LENGTH_LONG).show()
    } finally {
        dialog.dismiss()
        withContext(NonCancellable) {
            withTimeoutOrNull(3000) { runCatching { withClash { probePicker(session, -1) } } }
        }
    }
}

package com.github.kr328.clash.core.util

import com.github.kr328.clash.core.model.ProxyGroup

private const val MAX_PROXY_DEPTH = 8
private val placeholderNames = listOf(
    "剩余流量", "套餐到期", "建议每日更新", "有异常请重启", "距离下次重置",
)

fun String.isProxyNodeLabel(): Boolean =
    isNotBlank() && this != "?" && placeholderNames.none { contains(it) }

fun resolveActiveProxyNode(groups: List<String>, queryGroup: (String) -> ProxyGroup): String? {
    var group = groups.firstOrNull { it == "GLOBAL" } ?: groups.firstOrNull() ?: return null
    val visited = mutableSetOf<String>()
    repeat(MAX_PROXY_DEPTH) {
        if (!visited.add(group))
            return null
        val current = queryGroup(group)
        val name = current.now
        if (!name.isProxyNodeLabel())
            return null
        val selected = current.proxies.firstOrNull { it.name == name } ?: return null
        if (!selected.isGroup)
            return name
        group = name
    }
    return null
}

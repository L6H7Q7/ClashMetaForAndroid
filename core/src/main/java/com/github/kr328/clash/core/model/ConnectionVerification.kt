package com.github.kr328.clash.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 一次「连接前验证」的结果。
 *
 * 由 Go 侧 connection.Verify 生成：使用与 Windows 客户端相同的 YouTube
 * 检测地址（generate_204?cvr_connection_check=1）、单节点 3 秒、只接受
 * HTTP 204，并在固定选择后复核实际出站。
 */
@Serializable
data class ConnectionVerification(
    val ok: Boolean = false,
    val mode: String = "",
    /** 实际出站的组名，例如「🌏 地区优选 - 日本」。 */
    val group: String = "",
    /** 实际出站的叶子节点名。 */
    val node: String = "",
    /** 本次检测得到的延迟（毫秒）。 */
    val delay: Int = 0,
    @SerialName("testUrl")
    val testUrl: String = "",
    /** 失败原因；ok=true 时为空。 */
    val reason: String = "",
    /** 实际测过的候选节点数。 */
    val checked: Int = 0,
    /** 通过 HTTP 204 检测的候选节点数。 */
    val passed: Int = 0,
)

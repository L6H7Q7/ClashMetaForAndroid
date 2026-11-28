package com.github.kr328.clash.log

import android.content.Context
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.model.LogMessage
import com.github.kr328.clash.design.model.LogFile
import com.github.kr328.clash.util.logsDir
import java.io.File

/**
 * App 侧诊断信息落盘工具。
 *
 * 配置下载发生在 :background 进程（内核侧），失败时只有一个错误字符串经 Binder 回到 UI 进程，
 * 而「日志」页读的是 logsDir 下的内核日志文件（clash-<毫秒时间戳>.log，每行 "时间戳:级别:消息"）。
 * 这里把 UI 进程拿到的失败原因按同样的文件格式追加进最近一个日志文件，
 * 用户打开「日志」→ 最新一条记录即可看到真实原因（HTTP 状态 / 异常类型 / 超时）。
 */
object AppDiagnostics {
    private const val FORMAT = "%d:%s:%s"
    private val fileNameRegex = Regex("clash-(\\d+)\\.log")

    fun record(context: Context, message: String) {
        Log.e(message)

        try {
            val dir = context.logsDir

            if (!dir.exists()) {
                dir.mkdirs()
            }

            val target: File = dir.listFiles()
                ?.asSequence()
                ?.filter { it.isFile && fileNameRegex.matches(it.name) }
                ?.maxByOrNull { fileNameRegex.matchEntire(it.name)!!.groupValues[1].toLongOrNull() ?: 0L }
                ?: dir.resolve(LogFile.generate().fileName)

            val line = FORMAT.format(
                System.currentTimeMillis(),
                LogMessage.Level.Error.name,
                message.replace('\n', ' ')
            )

            target.appendText(line + System.lineSeparator())
        } catch (e: Exception) {
            Log.e("Write app diagnostics failed: $e", e)
        }
    }
}

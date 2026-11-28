package com.github.kr328.clash.design.util

import com.github.kr328.clash.design.Design
import com.github.kr328.clash.design.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 用对话框展示失败原因。
 *
 * 原先导入失败只走 [showExceptionToast]：一个 3.5 秒的 toast，用户经常完全没察觉，
 * 表现就是「进度框跑完直接回到表单，什么都没发生」。失败属于必须让用户看明白的事情，
 * 这里改成阻塞式对话框，用户可以慢慢读真实原因。
 */
suspend fun Design<*>.showMessageDialog(title: CharSequence, message: CharSequence) {
    withContext(Dispatchers.Main) {
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage(message)
            .setCancelable(true)
            .setPositiveButton(R.string.ok) { _, _ -> }
            .show()
    }
}

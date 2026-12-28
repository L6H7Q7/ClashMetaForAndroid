package com.github.kr328.clash.service

import android.content.Intent
import android.os.ResultReceiver
import kotlinx.coroutines.CompletableDeferred

/** Keep the choice scoped to the first start command, including VPN permission retries. */
class StartupSelection {
    data class Pick(val profile: String?, val node: String)

    val initial = CompletableDeferred<Pick?>()
    private var receiver: ResultReceiver? = null

    @Suppress("DEPRECATION")
    fun started(intent: Intent?) {
        if (initial.isCompleted) return
        receiver = intent?.getParcelableExtra(EXTRA_RESULT)
        initial.complete(intent?.getStringExtra(EXTRA_NODE)?.let {
            Pick(intent.getStringExtra(EXTRA_PROFILE), it)
        })
    }

    @Synchronized
    fun finish(success: Boolean) {
        receiver?.send(if (success) 1 else 0, null)
        receiver = null
    }

    companion object {
        const val EXTRA_PROFILE = "startup.profile"
        const val EXTRA_NODE = "startup.node"
        const val EXTRA_RESULT = "startup.result"
    }
}

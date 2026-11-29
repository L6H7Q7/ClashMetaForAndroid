package com.github.kr328.clash.service.clash.module

import android.app.Service
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log

class CloseModule(service: Service) : Module<CloseModule.RequestClose>(service) {
    data class RequestClose(val periodicPause: Boolean)

    override suspend fun run() {
        val broadcasts = receiveBroadcast {
            addAction(Intents.ACTION_CLASH_REQUEST_STOP)
        }

        val request = broadcasts.receive()

        Log.d("User request close")

        return enqueueEvent(RequestClose(request.getBooleanExtra(Intents.EXTRA_PERIODIC_PAUSE, false)))
    }
}

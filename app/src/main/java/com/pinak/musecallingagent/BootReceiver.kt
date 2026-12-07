package com.pinak.musecallingagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val appContext = context.applicationContext
        MuseStandbyService.start(appContext)

        val pendingResult = goAsync()
        val finished = AtomicBoolean(false)
        val finishOnce = {
            if (finished.compareAndSet(false, true)) {
                pendingResult.finish()
            }
        }
        // Never hold a BroadcastReceiver past Android's ~10s ANR limit during Render cold starts.
        Handler(Looper.getMainLooper()).postDelayed(finishOnce, 7_000L)
        MuseStandbyService.syncDeviceRegistration(appContext, force = true) {
            finishOnce()
        }
    }
}

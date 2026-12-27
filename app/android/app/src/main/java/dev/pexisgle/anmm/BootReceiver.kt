package dev.pexisgle.anmm

import android.content.*
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as AnmmApplication
        val pending = goAsync()
        app.scope.launch {
            try {
                if (app.vault.ready()) {
                    app.scheduler.schedule()
                    Notice.refresh(app)
                    // Geofences do not survive a reboot.
                    app.places.sync(force = true)
                }
            } finally {
                pending.finish()
            }
        }
    }
}

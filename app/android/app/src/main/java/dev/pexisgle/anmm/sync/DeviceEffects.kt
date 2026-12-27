package dev.pexisgle.anmm.sync

import dev.pexisgle.anmm.AnmmApplication
import dev.pexisgle.anmm.Notice
import dev.pexisgle.anmm.NotificationCollector
import kotlinx.serialization.json.JsonObject

/** Android effects kept outside the protocol and database implementation. */
class DeviceEffects(private val app: AnmmApplication) {
    suspend fun collect() {
        NotificationCollector.rebindIfNeeded(app)
        LocationCapture.capture(app)
        app.places.sync()
    }

    suspend fun execute(command: JsonObject) = Notice.execute(app, command)

    suspend fun refresh() = Notice.refresh(app)
}

package me.vwave.onefinder

import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent

/**
 * The system binds this while the tracker is connected, which keeps the process alive and unfrozen
 * for the connection, and restarts it if it dies. It replaces a permanent foreground service.
 */
class PresenceService : CompanionDeviceService() {
    override fun onCreate() {
        super.onCreate()
        // After the process died, the system binds the service again without repeating the event.
        trackerController.start()
    }

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED,
            -> trackerController.start()
        }
    }
}

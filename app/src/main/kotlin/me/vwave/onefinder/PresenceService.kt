package me.vwave.onefinder

import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent

/**
 * The system binds this while the tracker is nearby, which starts the app's process if needed and
 * keeps it alive for the connection. It replaces a permanent foreground service.
 */
class PresenceService : CompanionDeviceService() {
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED,
            DevicePresenceEvent.EVENT_BT_CONNECTED,
            -> trackerController.start()
        }
    }
}

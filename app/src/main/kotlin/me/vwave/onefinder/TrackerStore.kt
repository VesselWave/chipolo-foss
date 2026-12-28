package me.vwave.onefinder

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.vwave.onefinder.protocol.PairingKey

// A damaged file means pairing again, which beats crashing at every start.
private val Context.dataStore by preferencesDataStore(
    "tracker", corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

data class PairedTracker(
    val address: String,
    val addressType: Int,
    val associationId: Int,
    val key: PairingKey,
)

data class Settings(
    val findPhone: Boolean = false,
    val leftBehind: Boolean = false,
    val lastSeen: Long? = null,
)

/** Everything the app remembers: one tracker and the alert settings, in app-private storage. */
class TrackerStore(context: Context) {
    private val data = context.dataStore

    val tracker: Flow<PairedTracker?> = data.data.map(::readTracker)

    val settings: Flow<Settings> = data.data.map {
        Settings(it[FIND_PHONE] ?: false, it[LEFT_BEHIND] ?: false, it[LAST_SEEN])
    }

    suspend fun save(tracker: PairedTracker) {
        data.edit {
            it[ADDRESS] = tracker.address
            it[ADDRESS_TYPE] = tracker.addressType
            it[ASSOCIATION] = tracker.associationId
            it[KEY] = tracker.key.bytes
        }
    }

    suspend fun setFindPhone(on: Boolean) { data.edit { it[FIND_PHONE] = on } }

    suspend fun setLeftBehind(on: Boolean) { data.edit { it[LEFT_BEHIND] = on } }

    suspend fun setLastSeen(time: Long) { data.edit { it[LAST_SEEN] = time } }

    suspend fun clear() { data.edit { it.clear() } }

    private fun readTracker(preferences: Preferences): PairedTracker? {
        return PairedTracker(
            address = preferences[ADDRESS] ?: return null,
            addressType = preferences[ADDRESS_TYPE] ?: return null,
            associationId = preferences[ASSOCIATION] ?: return null,
            key = PairingKey(preferences[KEY] ?: return null),
        )
    }

    private companion object {
        val ADDRESS = stringPreferencesKey("address")
        val ADDRESS_TYPE = intPreferencesKey("address_type")
        val ASSOCIATION = intPreferencesKey("association_id")
        val KEY = byteArrayPreferencesKey("pairing_key")
        val FIND_PHONE = booleanPreferencesKey("find_phone")
        val LEFT_BEHIND = booleanPreferencesKey("left_behind")
        val LAST_SEEN = longPreferencesKey("last_seen")
    }
}

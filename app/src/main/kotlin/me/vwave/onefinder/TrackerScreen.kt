package me.vwave.onefinder

import android.text.format.DateUtils
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map

@Composable
fun OneFinderTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}

private enum class Paired { LOADING, NO, YES }

@Composable
fun TrackerScreen(
    controller: TrackerController,
    onPair: (String) -> Unit,
    onFixConnection: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onFindPhone: (Boolean) -> Unit,
    onLeftBehind: (Boolean) -> Unit,
    onRememberPlace: (Boolean) -> Unit,
    onOpenLocationSettings: () -> Unit,
    onShowPlace: (Place) -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val settings by controller.store.settings.collectAsStateWithLifecycle(Settings())
    val pairedFlow = remember(controller) {
        controller.store.tracker.map { if (it == null) Paired.NO else Paired.YES }
    }
    val paired by pairedFlow.collectAsStateWithLifecycle(Paired.LOADING)
    // Kept here so it survives the permission prompt and the system's tracker picker.
    var key by rememberSaveable { mutableStateOf("") }
    var releasing by rememberSaveable { mutableStateOf(false) }

    // Includes the keyboard, so the button below the key field can be scrolled above it.
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing) { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val pairing = state.pairing
            when {
                pairing != null -> PairingProgress(pairing, controller::cancelPairing)
                paired == Paired.NO -> PairPrompt(
                    key,
                    state.message,
                    onKey = { key = it; controller.showMessage(null) },
                    onPair,
                    onOpenSettings,
                )
                paired == Paired.YES -> {
                    TrackerStatus(state, settings.lastSeen)
                    if (settings.rememberPlace && state.connection != Connection.CONNECTED) {
                        LastPlace(settings.place, settings.lastSeen, onShowPlace)
                    }
                    when (state.connection) {
                        Connection.CONNECTED, Connection.SEARCHING -> RingButton(state, controller::setSound)
                        Connection.BLUETOOTH_OFF -> MainButton(R.string.turn_on_bluetooth, onFixConnection)
                        Connection.NO_PERMISSION ->
                            // Android stops asking after two refusals, so after one the button opens settings.
                            if (state.message == R.string.error_no_permission) {
                                MainButton(R.string.open_settings, onOpenSettings)
                            } else {
                                MainButton(R.string.fix_permission, onFixConnection)
                            }
                        Connection.KEY_REJECTED -> MainButton(R.string.release, { releasing = true })
                    }
                    if (state.soundFailed && state.connection == Connection.CONNECTED) Problem(R.string.sound_failed, onFix = null)
                    Spacer(Modifier.height(8.dp))
                    AlertToggle(R.string.find_phone_title, R.string.find_phone_body, settings.findPhone, onFindPhone)
                    AlertToggle(
                        R.string.left_behind_title, R.string.left_behind_body, settings.leftBehind, onLeftBehind,
                    )
                    BlockedAlerts(settings, state.blockedAlerts, onOpenNotificationSettings)
                    PlaceToggle(settings.rememberPlace, state.placeAccess, onRememberPlace, onOpenLocationSettings)
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Details(state)
                    if (state.connection != Connection.KEY_REJECTED) {
                        OutlinedButton({ releasing = true }) { Text(stringResource(R.string.release)) }
                    }
                    if (releasing) ReleaseDialog(state, { releasing = false }, controller::release)
                }
            }
            // PairPrompt shows it itself, next to its button.
            if (paired == Paired.YES) {
                state.message?.takeUnless { it in SHOWN_AS_STATUS }
                    ?.let { Problem(it, onOpenSettings.takeIf { _ -> it in FIXED_IN_SETTINGS }) }
            }
        }
    }
}

internal val FIXED_IN_SETTINGS = setOf(R.string.error_no_permission, R.string.location_denied)

/** With a paired tracker, its status and main button already say these. */
private val SHOWN_AS_STATUS = setOf(R.string.error_no_permission, R.string.error_bluetooth_off)

@Composable
internal fun Problem(message: Int, onFix: (() -> Unit)?, fix: Int = R.string.open_settings) =
    Problem(stringResource(message), onFix, fix)

@Composable
internal fun Problem(message: String, onFix: (() -> Unit)?, fix: Int) {
    Text(
        message,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
    )
    if (onFix != null) OutlinedButton(onFix) { Text(stringResource(fix)) }
}

@Composable
private fun TrackerStatus(state: TrackerState, lastSeen: Long?) {
    val status = when (state.connection) {
        Connection.CONNECTED -> if (state.sound == Sound.ON) R.string.status_ringing else R.string.status_connected
        Connection.SEARCHING -> R.string.status_searching
        Connection.BLUETOOTH_OFF -> R.string.status_bluetooth_off
        Connection.NO_PERMISSION -> R.string.status_no_permission
        Connection.KEY_REJECTED -> R.string.status_key_rejected
    }
    Text(
        stringResource(R.string.tracker_name),
        Modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineMedium,
    )
    Text(
        stringResource(status),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium,
        color = if (state.connection == Connection.CONNECTED) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (state.connection != Connection.CONNECTED && lastSeen != null) {
        Text(stringResource(R.string.last_seen, relativeTime(lastSeen)), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val hint = when (state.connection) {
        Connection.CONNECTED, Connection.BLUETOOTH_OFF -> return
        Connection.SEARCHING -> R.string.hint_searching
        Connection.NO_PERMISSION -> R.string.hint_no_permission
        Connection.KEY_REJECTED -> R.string.hint_key_rejected
    }
    Text(stringResource(hint))
}

@Composable
private fun RingButton(state: TrackerState, onSound: (Boolean) -> Unit) {
    val label = when (state.sound) {
        Sound.OFF -> R.string.ring
        Sound.CHANGING -> R.string.sound_changing
        Sound.ON -> R.string.stop_ringing
    }
    MainButton(label, { onSound(state.sound == Sound.OFF) }, enabled = state.connection == Connection.CONNECTED)
}

/** The one thing to do now: ring the tracker, or fix what keeps it from connecting. */
@Composable
private fun MainButton(label: Int, onClick: () -> Unit, enabled: Boolean = true) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 72.dp), enabled) {
        Text(stringResource(label), style = MaterialTheme.typography.titleLarge)
    }

@Composable
private fun BlockedAlerts(settings: Settings, blocked: Set<Alert>, onOpenNotificationSettings: () -> Unit) {
    val silent = listOfNotNull(
        Alert.FIND_PHONE.takeIf { settings.findPhone },
        Alert.LEFT_BEHIND.takeIf { settings.leftBehind },
    ).filter { it in blocked }
    val message = when {
        silent.isEmpty() -> return
        blocked.containsAll(Alert.entries) -> stringResource(R.string.alerts_blocked)
        else -> stringResource(R.string.alert_blocked, stringResource(silent.single().title))
    }
    Problem(message, onOpenNotificationSettings, R.string.open_settings)
}

@Composable
internal fun AlertToggle(title: Int, body: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked, onCheckedChange = null)
    }
}

/** Keeps itself up to date while it is on screen. */
@Composable
internal fun relativeTime(time: Long): String {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), time, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(DateUtils.MINUTE_IN_MILLIS - (value - time).mod(DateUtils.MINUTE_IN_MILLIS))
            }
        }
    }
    if (now - time < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.just_now)
    val context = LocalContext.current
    return remember(now, context) {
        DateUtils.getRelativeDateTimeString(
            context, time, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0,
        ).toString()
    }
}

@Composable
private fun ReleaseDialog(state: TrackerState, onDismiss: () -> Unit, onRelease: () -> Unit) {
    val body = when {
        state.fixedKey -> R.string.release_confirm_fixed_key
        state.connection == Connection.CONNECTED -> R.string.release_confirm_connected
        else -> R.string.release_confirm_away
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.release_title)) },
        text = { Text(stringResource(body)) },
        confirmButton = {
            TextButton({ onDismiss(); onRelease() }) { Text(stringResource(R.string.release)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** For reporting problems. Unknown until the first connection after the app starts. */
@Composable
private fun Details(state: TrackerState) {
    Text(
        stringResource(R.string.details, state.firmware ?: return, state.hardware ?: return),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

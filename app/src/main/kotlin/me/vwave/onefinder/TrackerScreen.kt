package me.vwave.onefinder

import android.text.format.DateUtils
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
    onFixPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    onFindPhone: (Boolean) -> Unit,
    onLeftBehind: (Boolean) -> Unit,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val settings by controller.store.settings.collectAsStateWithLifecycle(Settings())
    val pairedFlow = remember(controller) {
        controller.store.tracker.map { if (it == null) Paired.NO else Paired.YES }
    }
    val paired by pairedFlow.collectAsStateWithLifecycle(Paired.LOADING)
    // Kept here so it survives the permission prompt and the system's tracker picker.
    var key by rememberSaveable { mutableStateOf("") }

    Scaffold { insets ->
        Column(
            Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val pairing = state.pairing
            when {
                pairing != null -> PairingProgress(pairing, controller::cancelPairing)
                paired == Paired.NO -> PairPrompt(key, { key = it }, onPair)
                paired == Paired.YES -> {
                    TrackerStatus(state, settings.lastSeen, onFixPermission)
                    RingButton(state, controller::setSound)
                    Spacer(Modifier.height(8.dp))
                    AlertToggle(R.string.find_phone_title, R.string.find_phone_body, settings.findPhone, onFindPhone)
                    AlertToggle(
                        R.string.left_behind_title, R.string.left_behind_body, settings.leftBehind, onLeftBehind,
                    )
                    val alertsWanted = settings.findPhone || settings.leftBehind
                    if (alertsWanted && !state.alertsAllowed) Problem(R.string.alerts_blocked, onOpenSettings)
                    ReleaseButton(state.connection == Connection.CONNECTED, state.fixedKey, controller::release)
                    Details(state)
                }
            }
            state.message?.let { Problem(it, onOpenSettings.takeIf { _ -> it in FIXED_IN_SETTINGS }) }
        }
    }
}

private val FIXED_IN_SETTINGS = setOf(R.string.status_no_permission, R.string.notifications_denied)

@Composable
private fun Problem(message: Int, onOpenSettings: (() -> Unit)?) {
    Text(
        stringResource(message),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
    )
    if (onOpenSettings != null) OutlinedButton(onOpenSettings) { Text(stringResource(R.string.open_settings)) }
}

@Composable
private fun PairPrompt(key: String, onKey: (String) -> Unit, onPair: (String) -> Unit) {
    Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.headlineMedium)
    Text(stringResource(R.string.pair_body), style = MaterialTheme.typography.bodyLarge)
    OutlinedTextField(
        key,
        onKey,
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.key_label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
    )
    Text(stringResource(R.string.key_body), style = MaterialTheme.typography.bodySmall)
    Button({ onPair(key) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(stringResource(R.string.pair_action)) }
}

@Composable
private fun PairingProgress(step: PairingStep, onCancel: () -> Unit) {
    val message = when (step) {
        PairingStep.CONNECTING -> R.string.pairing_connecting
        PairingStep.WAITING_FOR_PRESS -> R.string.pairing_press
    }
    CircularProgressIndicator()
    Text(
        stringResource(message),
        Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
        style = MaterialTheme.typography.headlineSmall,
    )
    TextButton(onCancel) { Text(stringResource(R.string.cancel)) }
}

@Composable
private fun TrackerStatus(state: TrackerState, lastSeen: Long?, onFixPermission: () -> Unit) {
    val status = when (state.connection) {
        Connection.CONNECTED -> R.string.status_connected
        Connection.SEARCHING -> R.string.status_searching
        Connection.BLUETOOTH_OFF -> R.string.status_bluetooth_off
        Connection.NO_PERMISSION -> R.string.status_no_permission
        Connection.KEY_REJECTED -> R.string.status_key_rejected
    }
    Text(stringResource(R.string.tracker_name), style = MaterialTheme.typography.headlineMedium)
    Text(
        stringResource(status),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.titleMedium,
        color = if (state.connection == Connection.CONNECTED) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (state.connection != Connection.CONNECTED && lastSeen != null) {
        val time = DateUtils.getRelativeDateTimeString(
            LocalContext.current, lastSeen, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0,
        )
        Text(stringResource(R.string.last_seen, time), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (state.connection == Connection.NO_PERMISSION) {
        OutlinedButton(onFixPermission) { Text(stringResource(R.string.fix_permission)) }
    }
}

@Composable
private fun RingButton(state: TrackerState, onSound: (Boolean) -> Unit) {
    Button(
        onClick = { onSound(!state.sounding) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
        enabled = state.connection == Connection.CONNECTED,
    ) {
        Text(
            stringResource(if (state.sounding) R.string.stop else R.string.ring),
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

@Composable
private fun AlertToggle(title: Int, body: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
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

@Composable
private fun ReleaseButton(connected: Boolean, fixedKey: Boolean, onRelease: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    TextButton({ asking = true }) { Text(stringResource(R.string.release)) }
    if (!asking) return
    val body = when {
        fixedKey -> R.string.release_confirm_fixed_key
        connected -> R.string.release_confirm_connected
        else -> R.string.release_confirm_away
    }
    AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text(stringResource(R.string.release)) },
        text = { Text(stringResource(body)) },
        confirmButton = {
            TextButton({ asking = false; onRelease() }) { Text(stringResource(R.string.release)) }
        },
        dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun Details(state: TrackerState) {
    val unknown = stringResource(R.string.unknown)
    Text(
        stringResource(
            R.string.details,
            state.firmware ?: unknown, state.hardware ?: unknown, state.battery?.toString() ?: unknown,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

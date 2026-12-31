package me.vwave.onefinder

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlin.math.roundToInt

/** The place saved for the tracker while it is away, and how far to trust it. */
@Composable
internal fun LastPlace(place: Place?, lastSeen: Long?, onShowPlace: (Place) -> Unit) {
    if (place == null) {
        Text(stringResource(R.string.place_none), color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val meters = place.accuracy.roundToInt()
    val accuracy = if (meters < 1000) stringResource(R.string.meters, meters.coerceAtLeast(1))
    else stringResource(R.string.kilometers, (meters / 1000f).roundToInt())
    val older = lastSeen != null && !place.matches(lastSeen)
    Text(
        if (older) stringResource(R.string.place_older, relativeTime(place.time))
        else stringResource(R.string.place_fresh, accuracy),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    OutlinedButton({ onShowPlace(place) }) { Text(stringResource(R.string.show_place)) }
}

/** A dialog cuts off text that does not fit, such as at the largest font size, unless it scrolls. */
@Composable
internal fun ScrollingText(text: String) = Text(text, Modifier.verticalScroll(rememberScrollState()))

/** The way left to allow location once Android has stopped asking. */
@Composable
internal fun AllowInSettings(onOpen: () -> Unit, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(stringResource(R.string.allow_in_settings)) },
    text = { ScrollingText(stringResource(R.string.allow_in_settings_body, allTheTimeLabel())) },
    confirmButton = { TextButton(onOpen) { Text(stringResource(R.string.open_settings)) } },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.cancel)) } },
)

/** What this phone calls "Allow all the time". */
@Composable
private fun allTheTimeLabel() = LocalContext.current.packageManager.backgroundPermissionOptionLabel.toString()

/** Android offers no maps app to open the place with, so the coordinates have to do. */
@Composable
internal fun NoMapsApp(coordinates: String, onCopy: () -> Unit, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    title = { Text(stringResource(R.string.no_maps_app)) },
    text = { ScrollingText(stringResource(R.string.no_maps_app_body, coordinates)) },
    confirmButton = { TextButton({ onCopy(); onClose() }) { Text(stringResource(R.string.copy)) } },
    dismissButton = { TextButton(onClose) { Text(stringResource(R.string.close)) } },
)

/** Explains the permissions before Android asks for them, because it asks twice and says little. */
@Composable
internal fun PlaceToggle(
    on: Boolean,
    access: PlaceAccess,
    onChange: (Boolean) -> Unit,
    onOpenLocationSettings: () -> Unit,
) {
    var explaining by rememberSaveable { mutableStateOf(false) }
    val allTheTime = allTheTimeLabel()
    AlertToggle(R.string.place_title, R.string.place_body, on) { turnOn ->
        if (turnOn && access != PlaceAccess.ALLOWED) explaining = true else onChange(turnOn)
    }
    if (on) {
        val fix = { onChange(true) }
        when (access) {
            PlaceAccess.DENIED -> Problem(R.string.place_denied, fix, R.string.allow_location)
            PlaceAccess.LOCATION_OFF -> Problem(R.string.place_location_off, onOpenLocationSettings)
            PlaceAccess.ONLY_WHILE_OPEN ->
                Problem(stringResource(R.string.place_only_while_open, allTheTime), fix, R.string.allow_location)
            PlaceAccess.APPROXIMATE -> Problem(R.string.place_approximate, fix, R.string.allow_location)
            PlaceAccess.ALLOWED -> Unit
        }
    }
    if (!explaining) return
    AlertDialog(
        onDismissRequest = { explaining = false },
        title = { Text(stringResource(R.string.place_title)) },
        text = { ScrollingText(stringResource(R.string.place_explanation, allTheTime)) },
        confirmButton = {
            TextButton({ explaining = false; onChange(true) }) { Text(stringResource(R.string.next)) }
        },
        dismissButton = { TextButton({ explaining = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

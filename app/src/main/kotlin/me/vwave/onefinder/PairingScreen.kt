package me.vwave.onefinder

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun PairPrompt(key: String, onKey: (String) -> Unit, onPair: (String) -> Unit) {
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
internal fun PairingProgress(step: PairingStep, onCancel: () -> Unit) {
    val message = when (step) {
        PairingStep.CONNECTING -> R.string.pairing_connecting
        PairingStep.WAITING_FOR_PRESS -> R.string.pairing_press
        PairingStep.PAIRED -> R.string.pairing_done
    }
    CircularProgressIndicator()
    Text(
        stringResource(message),
        Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
        style = MaterialTheme.typography.headlineSmall,
    )
    if (step != PairingStep.PAIRED) TextButton(onCancel) { Text(stringResource(R.string.cancel)) }
}

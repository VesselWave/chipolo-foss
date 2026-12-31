package me.vwave.onefinder

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp

private const val KEY_HELP_URL = "https://github.com/VesselWave/chipolo-foss#getting-started"

private val KEY_ERRORS = setOf(R.string.error_fixed_key, R.string.error_wrong_key, R.string.error_key_format)

/** Most people have no key, so its field stays out of the way until they or the tracker ask for it. */
@Composable
internal fun PairPrompt(
    key: String,
    message: Int?,
    onKey: (String) -> Unit,
    onPair: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var keyNeeded by rememberSaveable { mutableStateOf(key.isNotEmpty() || message in KEY_ERRORS) }
    var askedForField by remember { mutableStateOf(false) }

    Text(stringResource(R.string.pair_title), style = MaterialTheme.typography.headlineMedium)
    Text(stringResource(R.string.pair_body), style = MaterialTheme.typography.bodyLarge)
    if (keyNeeded) KeyField(key, onKey, { onPair(key) }, isError = message in KEY_ERRORS, takeFocus = askedForField)

    // With large text or in landscape, a new problem could otherwise appear outside the screen.
    val problem = remember { BringIntoViewRequester() }
    LaunchedEffect(message) { if (message != null) problem.bringIntoView() }
    Column(Modifier.bringIntoViewRequester(problem), Arrangement.spacedBy(16.dp)) {
        message?.let { Problem(it, onOpenSettings.takeIf { _ -> it == R.string.error_no_permission }) }
        Button({ onPair(key) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Text(stringResource(R.string.pair_action))
        }
    }

    Text(stringResource(R.string.pair_privacy), style = MaterialTheme.typography.bodyMedium)
    if (!keyNeeded) {
        TextButton({ askedForField = true; keyNeeded = true }) { Text(stringResource(R.string.key_action)) }
    }
}

@Composable
private fun KeyField(key: String, onKey: (String) -> Unit, onDone: () -> Unit, isError: Boolean, takeFocus: Boolean) {
    val focus = remember { FocusRequester() }
    OutlinedTextField(
        key,
        onKey,
        Modifier.fillMaxWidth().focusRequester(focus),
        label = { Text(stringResource(R.string.key_label)) },
        isError = isError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            KeyboardCapitalization.None, autoCorrectEnabled = false, KeyboardType.Ascii, ImeAction.Go,
        ),
        keyboardActions = KeyboardActions(onGo = { onDone() }),
    )
    val link = TextLinkStyles(SpanStyle(MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    Text(
        buildAnnotatedString {
            append(stringResource(R.string.key_body))
            append(' ')
            withLink(LinkAnnotation.Url(KEY_HELP_URL, link)) { append(stringResource(R.string.key_help)) }
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    LaunchedEffect(Unit) { if (takeFocus) focus.requestFocus() }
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

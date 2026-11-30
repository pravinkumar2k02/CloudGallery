package app.ptgallery.ui.encryption

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.ptgallery.common.security.PassphraseProblem
import app.ptgallery.data.security.ProtectionMode
import app.ptgallery.ui.common.CheckRow
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SecureScreen

@Composable
fun EncryptionScreen(viewModel: EncryptionViewModel, state: EncryptionUiState, onDone: () -> Unit, onBack: () -> Unit) {
    SecureScreen()
    ScreenScaffold("Encryption", onBack) { padding ->
        FormColumn(padding) {
            state.error?.let { ErrorCard(it) }
            when (state.step) {
                SetupStep.CHOOSE -> ChooseMode(state, viewModel, onDone)
                SetupStep.DEVICE_WARNING -> DeviceWarning(viewModel)
                SetupStep.PASSPHRASE -> PassphraseStep(viewModel)
                SetupStep.SHOW_RECOVERY_KEY -> ShowRecoveryKey(state, viewModel)
                SetupStep.CONFIRM_RECOVERY_KEY -> ConfirmRecoveryKey(state, viewModel)
                SetupStep.ACKNOWLEDGE -> Acknowledge(state, viewModel)
                SetupStep.WORKING -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Preparing encryption. Measuring key derivation speed on this device…")
                }

                SetupStep.DONE -> {
                    SectionTitle("Encrypted backup is on")
                    Text("Everything is encrypted on this device before it is uploaded.")
                    state.calibrationMs?.let { Text("Passphrase key derivation takes about $it ms on this device.") }
                    Button(onClick = onDone, Modifier.fillMaxWidth().testTag("encryption-done")) { Text("Done") }
                }
            }
        }
    }
}

@Composable
private fun ChooseMode(state: EncryptionUiState, viewModel: EncryptionViewModel, onDone: () -> Unit) {
    if (state.vault.isConfigured) {
        SectionTitle("Current protection")
        Text(
            when (state.vault.mode) {
                ProtectionMode.DEVICE_BOUND ->
                    "Device-bound. Only this installation can decrypt your backup. Add a recovery passphrase so you can " +
                        "restore on another device or after reinstalling."

                ProtectionMode.RECOVERABLE ->
                    "Recoverable with your passphrase" + if (state.vault.hasRecoveryKey) " or recovery key." else "."

                null -> ""
            },
        )
        state.vault.kdf?.let {
            Text(
                "Argon2id: ${it.memoryKiB / 1024} MiB, ${it.iterations} iterations",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!state.cloudBackupEnabled) {
            Text("Cloud backup is off on this device. This protection was recovered from your existing backup.")
            Button(
                onClick = viewModel::enableWithExistingVault,
                modifier = Modifier.fillMaxWidth().testTag("enable-existing-vault"),
            ) { Text("Turn on backup with this protection") }
        }
        Button(onClick = viewModel::chooseRecoverable, Modifier.fillMaxWidth()) {
            Text(if (state.vault.mode == ProtectionMode.RECOVERABLE) "Change passphrase and recovery key" else "Add recovery passphrase")
        }
        if (state.vault.mode == ProtectionMode.RECOVERABLE) {
            Text(
                "Changing the passphrase updates the backup index. Files uploaded earlier still carry the old " +
                    "passphrase's key slot; delete and re-upload them if the old passphrase was exposed.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        TextButton(onClick = onDone) { Text("Keep current settings") }
        return
    }
    Text("Choose how your backup key is protected. Telegram only ever receives encrypted data.")
    ModeCard(
        "Recoverable backup (recommended)",
        "A passphrase, plus an optional recovery key, lets you restore on a new device.",
        "Choose recoverable", viewModel::chooseRecoverable, "mode-recoverable",
    )
    ModeCard(
        "Device-bound only",
        "The key never leaves this device. If you uninstall the app or lose the device, the backup can't be recovered.",
        "Choose device-bound", viewModel::chooseDeviceBound, "mode-device",
    )
}

@Composable
private fun ModeCard(title: String, description: String, action: String, onClick: () -> Unit, tag: String) {
    Card(Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description)
            Button(onClick = onClick, Modifier.testTag(tag)) { Text(action) }
        }
    }
}

@Composable
private fun DeviceWarning(viewModel: EncryptionViewModel) {
    var understood by remember { mutableStateOf(false) }
    SectionTitle("Device-bound backup")
    Text(
        "The encryption key is sealed by this device's secure hardware and is never exported.\n\n" +
            "If you reinstall the app, clear its data, factory reset or lose this device, your Telegram backup " +
            "will be permanently unreadable, unless you add a recovery passphrase beforehand.",
    )
    CheckRow("I understand the backup may be unrecoverable", understood, { understood = it }, Modifier.testTag("device-ack"))
    Button(
        onClick = { viewModel.finish(deviceBound = true) },
        enabled = understood,
        modifier = Modifier.fillMaxWidth().testTag("create-device-vault"),
    ) { Text("Turn on encrypted backup") }
    TextButton(onClick = viewModel::backToStart) { Text("Back") }
}

@Composable
private fun PassphraseStep(viewModel: EncryptionViewModel) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var withKey by remember { mutableStateOf(true) }
    val assessment = remember(first) { viewModel.assess(first) }

    SectionTitle("Create a backup passphrase")
    Text(
        "Use at least 12 characters, for example four or more unrelated words. Anyone with your encrypted files " +
            "could try to guess it, so make it long and unique. It's never stored.",
    )
    SecretField(first, { first = it }, "Backup passphrase", "passphrase")
    if (first.isNotEmpty()) {
        LinearProgressIndicator(
            progress = { assessment.score / 4f },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Passphrase strength ${assessment.score} of 4" },
        )
        assessment.problems.forEach {
            Text(
                when (it) {
                    PassphraseProblem.TOO_SHORT -> "Use at least 12 characters"
                    PassphraseProblem.TOO_COMMON -> "Avoid common words and sequences"
                    PassphraseProblem.TOO_REPETITIVE -> "Use more different characters"
                    PassphraseProblem.TOO_SIMPLE -> "Add more words or mix character types"
                },
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
    SecretField(second, { second = it }, "Repeat passphrase", "passphrase-repeat")
    if (second.isNotEmpty() && first != second) {
        Text("The passphrases don't match", color = MaterialTheme.colorScheme.error)
    }
    CheckRow("Also create a recovery key (recommended)", withKey, { withKey = it }, Modifier.testTag("with-recovery-key"))
    Button(
        onClick = { viewModel.submitPassphrase(first, second, withKey) },
        enabled = assessment.acceptable && first == second,
        modifier = Modifier.fillMaxWidth().testTag("passphrase-continue"),
    ) { Text("Continue") }
    TextButton(onClick = viewModel::backToStart) { Text("Back") }
}

@Composable
private fun SecretField(value: String, onChange: (String) -> Unit, label: String, tag: String) {
    OutlinedTextField(
        value, onChange, label = { Text(label) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth().testTag(tag),
    )
}

@Composable
private fun ShowRecoveryKey(state: EncryptionUiState, viewModel: EncryptionViewModel) {
    val context = LocalContext.current
    SectionTitle("Your recovery key")
    Text("Write it down or keep it in a password manager. It's shown only now and is never stored by the app.")
    Card(Modifier.fillMaxWidth()) {
        androidx.compose.foundation.layout.Column(Modifier.padding(16.dp)) {
            state.recoveryKeyGroups.chunked(3).forEachIndexed { row, groups ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    groups.forEachIndexed { column, group ->
                        val number = row * 3 + column + 1
                        Text(
                            "$number. $group",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(vertical = 6.dp).testTag("recovery-group-$number").semantics {
                                contentDescription = "Group $number: ${group.toList().joinToString(" ")}"
                            },
                        )
                    }
                }
            }
        }
    }
    OutlinedButton(onClick = { copySensitive(context, viewModel.recoveryKeyText()) }) { Text("Copy to clipboard") }
    Text(
        "Other apps may be able to read the clipboard. Paste it somewhere safe, then clear the clipboard.",
        style = MaterialTheme.typography.bodySmall,
    )
    Button(
        onClick = { viewModel.proceedToConfirmation() },
        modifier = Modifier.fillMaxWidth().testTag("recovery-saved"),
    ) { Text("I've saved it") }
    TextButton(onClick = viewModel::backToStart) { Text("Start over") }
}

@Composable
private fun ConfirmRecoveryKey(state: EncryptionUiState, viewModel: EncryptionViewModel) {
    val answers = remember(state.challenge) { mutableStateListOf(*Array(state.challenge.size) { "" }) }
    SectionTitle("Confirm your recovery key")
    Text("Type the requested groups to show you saved the key.")
    state.challenge.forEachIndexed { position, index ->
        OutlinedTextField(
            answers[position], { answers[position] = it.take(6) }, label = { Text("Group ${index + 1}") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().testTag("confirm-group-$position"),
        )
    }
    if (state.confirmationFailed) Text("Those groups don't match. Check your saved key.", color = MaterialTheme.colorScheme.error)
    Button(
        onClick = { viewModel.confirmRecoveryKey(answers.toList()) },
        enabled = answers.all { it.isNotBlank() },
        modifier = Modifier.fillMaxWidth().testTag("confirm-recovery"),
    ) { Text("Confirm") }
    TextButton(onClick = viewModel::showRecoveryKeyAgain) { Text("Show the key again") }
}

@Composable
private fun Acknowledge(state: EncryptionUiState, viewModel: EncryptionViewModel) {
    var understood by remember { mutableStateOf(false) }
    SectionTitle("One last thing")
    Text(
        "Neither Telegram nor the developer of this app can recover your photos or videos if you lose your " +
            if (state.useRecoveryKey) "passphrase and recovery key." else "passphrase.",
    )
    CheckRow("I understand that lost recovery secrets can't be recovered", understood, { understood = it }, Modifier.testTag("final-ack"))
    Button(
        onClick = { viewModel.finish(deviceBound = false) },
        enabled = understood,
        modifier = Modifier.fillMaxWidth().testTag("create-recoverable-vault"),
    ) { Text("Turn on encrypted backup") }
    TextButton(onClick = viewModel::backToStart) { Text("Start over") }
}

/** Marked sensitive so that Android 13+ hides it from clipboard previews. */
private fun copySensitive(context: Context, text: String) {
    val clip = ClipData.newPlainText("Recovery key", text)
    clip.description.extras = PersistableBundle().apply {
        val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ClipDescription.EXTRA_IS_SENSITIVE
        } else {
            "android.content.extra.IS_SENSITIVE"
        }
        putBoolean(key, true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

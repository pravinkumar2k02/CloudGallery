package app.ptgallery.ui.auth

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import app.ptgallery.data.telegram.CredentialSource
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SecureScreen

@Composable
fun ApiSetupScreen(
    state: AuthUiState,
    onSave: (String, String) -> Boolean,
    onClear: () -> Unit,
    onContinue: () -> Unit,
    onBack: () -> Unit,
) {
    SecureScreen()
    var apiId by remember { mutableStateOf("") }
    var apiHash by remember { mutableStateOf("") }
    ScreenScaffold("Telegram API setup", onBack) { padding ->
        FormColumn(padding) {
            Text(
                "Telegram requires every client to identify itself with API credentials. " +
                    "Use your own; this app doesn't ship any.",
            )
            SectionTitle("How to get them")
            Text(
                "1. In a browser, open my.telegram.org and sign in with your phone number.\n" +
                    "2. Choose \"API development tools\".\n" +
                    "3. Create an application (any title and short name; platform \"Android\").\n" +
                    "4. Copy the App api_id and App api_hash shown there.\n\n" +
                    "Follow Telegram's API terms, and keep these values private.",
            )
            when (state.credentialSource) {
                CredentialSource.ENTERED_IN_APP -> {
                    Text("Credentials are saved on this device, sealed with the device key.")
                    TextButton(onClick = onClear) { Text("Remove saved credentials") }
                }

                CredentialSource.BUILD_CONFIGURATION ->
                    Text("Credentials were provided when this build was made. Values entered below override them.")

                CredentialSource.NONE -> Unit
            }
            state.error?.let { ErrorCard(it) }
            OutlinedTextField(
                apiId, { value -> apiId = value.filter(Char::isDigit).take(10) }, label = { Text("API ID") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("api-id"),
            )
            OutlinedTextField(
                apiHash, { value -> apiHash = value.trim().take(32) }, label = { Text("API hash (32 characters)") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth().testTag("api-hash"),
            )
            Button(
                onClick = { if (onSave(apiId, apiHash)) onContinue() },
                enabled = apiId.isNotBlank() && apiHash.length == 32,
                modifier = Modifier.fillMaxWidth().testTag("save-api"),
            ) { Text("Save and continue") }
            if (state.credentialSource != CredentialSource.NONE) {
                TextButton(onClick = onContinue) { Text("Continue with existing credentials") }
            }
        }
    }
}

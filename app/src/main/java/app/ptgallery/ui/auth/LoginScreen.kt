package app.ptgallery.ui.auth

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.ptgallery.common.error.RecoveryAction
import app.ptgallery.common.telegram.CodeDelivery
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.UnsupportedLogin
import app.ptgallery.data.telegram.CredentialSource
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.FormColumn
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen

class LoginActions(
    val submitPhone: (String, String) -> Unit,
    val submitCode: (String) -> Unit,
    val resend: () -> Unit,
    val submitPassword: (String) -> Unit,
    val submitEmail: (String) -> Unit,
    val submitEmailCode: (String) -> Unit,
    val retry: () -> Unit,
    val openApiSetup: () -> Unit,
    val logOut: () -> Unit,
    val done: () -> Unit,
)

@Composable
fun LoginScreen(state: AuthUiState, actions: LoginActions, onBack: () -> Unit) {
    SecureScreen()
    ScreenScaffold("Sign in to Telegram", onBack) { padding ->
        FormColumn(padding) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("login-busy"))
            state.error?.let { error ->
                val recover: (() -> Unit)? = when (error.action) {
                    RecoveryAction.CONFIGURE_API -> actions.openApiSetup
                    RecoveryAction.SIGN_IN, RecoveryAction.RESET_DEVICE_KEY -> actions.retry
                    // Other errors are fixed by correcting the field and submitting again.
                    else -> null
                }
                ErrorCard(error, Modifier.testTag("login-error"), recover)
            }
            if (state.waitSeconds > 0) {
                Text("You can try again in ${Formats.waitTime(state.waitSeconds.toLong())}.")
            }
            when (val auth = state.auth) {
                TelegramAuthState.Initializing, TelegramAuthState.LoggingOut -> {
                    CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                    Text(if (auth == TelegramAuthState.LoggingOut) "Signing out…" else "Connecting…")
                    OutlinedButton(onClick = actions.openApiSetup) { Text("API setup") }
                }

                TelegramAuthState.NeedsApiCredentials -> {
                    Text("Before signing in, add your own Telegram API ID and API hash.")
                    Button(onClick = actions.openApiSetup, Modifier.fillMaxWidth()) { Text("Set up API credentials") }
                }

                TelegramAuthState.WaitingForPhoneNumber -> PhoneForm(state, actions, expired = false)
                TelegramAuthState.SessionExpired -> {
                    PhoneForm(state, actions, expired = true)
                    TextButton(onClick = actions.retry) { Text("Reconnect") }
                }

                is TelegramAuthState.WaitingForCode -> CodeForm(state, auth, actions)
                is TelegramAuthState.WaitingForPassword -> PasswordForm(state, auth, actions)
                TelegramAuthState.WaitingForEmailAddress -> SingleFieldForm(
                    "Telegram asks for a login email address", "Email address", KeyboardType.Email, state.canSubmit,
                    actions.submitEmail,
                )

                is TelegramAuthState.WaitingForEmailCode -> SingleFieldForm(
                    "Enter the code Telegram emailed to ${auth.emailPattern}", "Email code", KeyboardType.Number,
                    state.canSubmit, actions.submitEmailCode,
                )

                is TelegramAuthState.Authorized -> {
                    Text("You're signed in.", style = MaterialTheme.typography.headlineSmall)
                    Text("This session is stored only in the app's private storage on this device.")
                    Button(onClick = actions.done, Modifier.fillMaxWidth()) { Text("Continue") }
                    OutlinedButton(onClick = actions.logOut, Modifier.fillMaxWidth(), enabled = state.canSubmit) {
                        Text("Log out of Telegram")
                    }
                }

                is TelegramAuthState.Unsupported -> Text(
                    when (auth.reason) {
                        UnsupportedLogin.ACCOUNT_NOT_REGISTERED ->
                            "There is no Telegram account for this number. Create one in an official Telegram app first."

                        UnsupportedLogin.PREMIUM_PURCHASE_REQUIRED ->
                            "Telegram requires a purchase for this sign-in, which this app doesn't support."

                        UnsupportedLogin.OTHER_DEVICE_CONFIRMATION ->
                            "Confirm this sign-in from another Telegram device."
                    },
                )

                is TelegramAuthState.Failed -> Button(onClick = actions.retry) { Text("Try again") }
            }
        }
    }
}

@Composable
private fun PhoneForm(state: AuthUiState, actions: LoginActions, expired: Boolean) {
    var region by rememberSaveable { mutableStateOf(PhoneNumbers.defaultRegion()) }
    // Deliberately not saveable: the number is never written into saved instance state.
    var number by remember { mutableStateOf("") }
    var picking by rememberSaveable { mutableStateOf(false) }
    val countries = remember { PhoneNumbers.countries() }
    val selected = countries.firstOrNull { it.region == region }

    if (expired) Text("Your previous session ended. Sign in again to continue backing up.")
    Text(
        "Your phone number and the login code are sent to Telegram to sign in to your own account. " +
            "This app doesn't save or log them.",
    )
    if (state.credentialSource != CredentialSource.NONE) {
        TextButton(onClick = actions.openApiSetup) { Text("API setup") }
    }
    OutlinedButton(onClick = { picking = true }, Modifier.fillMaxWidth().testTag("country-picker")) {
        Text(selected?.let { "${it.name}  +${it.dialCode}" } ?: "Choose country")
        Icon(Icons.Default.ArrowDropDown, contentDescription = "Change country")
    }
    OutlinedTextField(
        value = number,
        onValueChange = { value -> number = value.filter { it.isDigit() || it in "+ -()" }.take(24) },
        label = { Text("Phone number") },
        prefix = { selected?.let { if (!number.startsWith("+")) Text("+${it.dialCode} ") } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.submitPhone(region, number) }),
        modifier = Modifier.fillMaxWidth().testTag("phone-field"),
    )
    Button(
        onClick = { actions.submitPhone(region, number) },
        enabled = state.canSubmit && number.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag("send-code"),
    ) { Text("Send code") }

    if (picking) {
        CountryDialog(countries, onDismiss = { picking = false }) {
            region = it.region
            picking = false
        }
    }
}

@Composable
private fun CountryDialog(countries: List<Country>, onDismiss: () -> Unit, onPick: (Country) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val matches = remember(query, countries) {
        countries.filter {
            it.name.contains(query, ignoreCase = true) || it.dialCode.toString().startsWith(query.removePrefix("+"))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Country") },
        text = {
            androidx.compose.foundation.layout.Column {
                OutlinedTextField(query, { query = it }, label = { Text("Search") }, singleLine = true)
                // Takes whatever height is left, so the dialog also fits a phone in landscape.
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 360.dp)) {
                    items(matches, key = { it.region }) { country ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(country) }.heightIn(min = 48.dp).padding(8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(country.name, Modifier.weight(1f))
                            Text("+${country.dialCode}")
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CodeForm(state: AuthUiState, auth: TelegramAuthState.WaitingForCode, actions: LoginActions) {
    var code by remember { mutableStateOf("") }
    Text(
        when (auth.delivery) {
            CodeDelivery.TELEGRAM_APP -> "Telegram sent a code to the Telegram app on your other device."
            CodeDelivery.SMS -> "Telegram sent a code by SMS."
            CodeDelivery.PHONE_CALL -> "Telegram will call you with a code."
            CodeDelivery.FLASH_CALL -> "Telegram will place a short call; enter the code from the caller's number."
            CodeDelivery.FRAGMENT -> "Get the code from Fragment."
            CodeDelivery.EMAIL, CodeDelivery.OTHER -> "Enter the code Telegram sent you."
        },
    )
    OutlinedTextField(
        value = code,
        onValueChange = { code = it.filter(Char::isLetterOrDigit).take(32) },
        label = { Text("Login code") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.submitCode(code) }),
        modifier = Modifier.fillMaxWidth().testTag("code-field"),
    )
    Button(
        onClick = { actions.submitCode(code) },
        enabled = state.canSubmit && code.isNotBlank(),
        modifier = Modifier.fillMaxWidth().testTag("submit-code"),
    ) { Text("Verify") }
    if (auth.canResend) {
        TextButton(
            onClick = actions.resend,
            enabled = state.canSubmit && state.resendSeconds == 0,
            modifier = Modifier.testTag("resend-code"),
        ) {
            Text(if (state.resendSeconds > 0) "Resend code in ${state.resendSeconds}s" else "Resend code")
        }
    }
}

@Composable
private fun PasswordForm(state: AuthUiState, auth: TelegramAuthState.WaitingForPassword, actions: LoginActions) {
    var password by remember { mutableStateOf("") }
    Text("This account has two-step verification. Enter your Telegram password.")
    if (auth.hint.isNotBlank()) Text("Hint: ${auth.hint}")
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("Two-step verification password") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { actions.submitPassword(password) }),
        modifier = Modifier.fillMaxWidth().testTag("password-field"),
    )
    Button(
        onClick = { actions.submitPassword(password) },
        enabled = state.canSubmit && password.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().testTag("submit-password"),
    ) { Text("Continue") }
}

@Composable
private fun SingleFieldForm(
    explanation: String,
    label: String,
    keyboard: KeyboardType,
    enabled: Boolean,
    onSubmit: (String) -> Unit,
) {
    var value by remember { mutableStateOf("") }
    Text(explanation)
    OutlinedTextField(
        value, { value = it }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth(),
    )
    Button(onClick = { onSubmit(value) }, enabled = enabled && value.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
        Text("Continue")
    }
}

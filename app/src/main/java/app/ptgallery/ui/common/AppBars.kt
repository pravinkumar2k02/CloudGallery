package app.ptgallery.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

/**
 * Opens Settings from wherever the user is. Provided once by the app's navigation, which
 * returns to the same screen on Back and never stacks a second Settings screen.
 */
val LocalOpenSettings = staticCompositionLocalOf<(() -> Unit)?> { null }

/** The one Settings button used by every main screen: same icon, place and behaviour. */
@Composable
fun SettingsAction() {
    val open = LocalOpenSettings.current ?: return
    IconButton(onClick = open, modifier = Modifier.testTag(SETTINGS_ACTION_TAG)) {
        Icon(Icons.Default.Settings, contentDescription = "Settings")
    }
}

const val SETTINGS_ACTION_TAG = "open-settings"

/** The standard top bar; main screens end it with [SettingsAction]. */
@Composable
fun AppTopBar(
    title: String,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable () -> Unit = {},
    showSettings: Boolean = false,
) {
    TopAppBar(
        title = { Text(title, Modifier.semantics { heading() }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        navigationIcon = navigationIcon,
        actions = {
            actions()
            if (showSettings) SettingsAction()
        },
    )
}

package app.ptgallery.ui.lock

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.ptgallery.ui.common.EmptyState

/**
 * Shown instead of content until authentication succeeds. The protected screens are not
 * composed at all while locked, so nothing is drawn or exposed to accessibility services.
 */
@Composable
fun LockScreen(title: String, message: String?, onUnlock: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { onUnlock() }
    EmptyState(
        Icons.Default.Lock,
        title,
        message ?: "Authenticate to continue.",
        modifier = modifier.testTag("lock-screen"),
        actionLabel = "Unlock",
        onAction = onUnlock,
    )
}

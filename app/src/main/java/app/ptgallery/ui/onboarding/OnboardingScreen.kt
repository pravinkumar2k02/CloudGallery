package app.ptgallery.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EnhancedEncryption
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

private data class Page(val icon: ImageVector, val title: String, val body: String)

private val pages = listOf(
    Page(
        Icons.Default.EnhancedEncryption, "Encrypted before it leaves",
        "Back up photos and videos to your own Telegram account. Each file is encrypted on this device with " +
            "AES-256-GCM first. Face grouping, if you turn it on, also happens only on this device.",
    ),
    Page(
        Icons.Default.Visibility, "What Telegram can see",
        "Telegram can't read your media, file names, dates, places, albums or people. It can see that your account " +
            "stored encrypted files, roughly how large they are, whether each is part of a photo or video, and when.\n\n" +
            "Signing in uses your phone number and a login code, which are processed by Telegram.",
    ),
    Page(
        Icons.Default.Key, "You hold the keys",
        "Nobody else can recover your backup. If you lose your recovery secret (or, in device-bound mode, this " +
            "installation), your backup can't be opened by Telegram, the developer or anyone.\n\n" +
            "This app hasn't had a professional security audit. Keep another copy of irreplaceable memories.",
    ),
    Page(
        Icons.Default.PhotoLibrary, "Choose what to share with the app",
        "To show your gallery, the app needs access to photos and videos. You can allow all, only selected items, " +
            "or none and pick items one at a time. Allowing location metadata keeps the places stored in your own " +
            "photos intact inside the encrypted backup.",
    ),
)

@Composable
fun OnboardingScreen(onAllowAccess: () -> Unit, onFinish: () -> Unit) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    val page = pages[index]
    val last = index == pages.lastIndex
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxSize().padding(24.dp)) {
            LinearProgressIndicator(
                progress = { (index + 1f) / pages.size },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Step ${index + 1} of ${pages.size}" },
            )
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(page.icon, null, Modifier.size(72.dp).padding(top = 8.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    page.title, Modifier.padding(vertical = 20.dp).semantics { heading() }.testTag("onboarding-title"),
                    style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center,
                )
                Text(page.body, style = MaterialTheme.typography.bodyLarge)
            }
            if (last) {
                Button(onClick = { onAllowAccess(); onFinish() }, Modifier.fillMaxWidth().testTag("allow-access")) {
                    Text("Allow access")
                }
                TextButton(onClick = onFinish, Modifier.fillMaxWidth().testTag("skip-access")) { Text("Not now") }
            } else {
                Button(onClick = { index++ }, Modifier.fillMaxWidth().testTag("onboarding-next")) { Text("Continue") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                if (index > 0) TextButton(onClick = { index-- }) { Text("Back") }
            }
        }
    }
}

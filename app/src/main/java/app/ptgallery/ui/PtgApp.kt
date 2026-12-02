package app.ptgallery.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRailDefaults
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.ptgallery.lock.LockState
import app.ptgallery.ui.common.SecureScreen
import app.ptgallery.ui.gallery.rememberMediaPermissionRequest
import app.ptgallery.ui.lock.LockScreen
import app.ptgallery.ui.nav.AppNavHost
import app.ptgallery.ui.nav.Routes
import app.ptgallery.ui.onboarding.OnboardingScreen
import app.ptgallery.ui.theme.PtgTheme
import app.ptgallery.ui.viewer.LocalVideoPreferences
import app.ptgallery.ui.viewer.VideoPreferences

/** Lets screens announce that they are about to open a system screen, for the app lock. */
fun interface SystemScreens {
    fun expect()
}

val LocalSystemScreens = staticCompositionLocalOf { SystemScreens {} }

private data class Tab(val route: String, val label: String, val icon: ImageVector)

/** Android's "compact height" boundary. */
private val SHORT_WINDOW_HEIGHT = 480.dp
private const val MAX_TAB_LABEL_FONT_SCALE = 1.3f
private val COMPACT_ITEM_HEIGHT = 48.dp

private val tabs = listOf(
    Tab(Routes.PHOTOS, "Photos", Icons.Default.Photo),
    Tab(Routes.ALBUMS, "Albums", Icons.Default.PhotoAlbum),
    Tab(Routes.PEOPLE, "People", Icons.Default.People),
    Tab(Routes.VIDEOS, "Videos", Icons.Default.Movie),
    Tab(Routes.BACKUP, "Backup", Icons.Default.CloudSync),
)

@Composable
fun PtgApp(root: RootViewModel = hiltViewModel()) {
    val state by root.state.collectAsStateWithLifecycle()
    // Created above the lock gate so the back stack survives locking and unlocking.
    val navigation = rememberNavController()
    val systemScreens = remember(root) { SystemScreens { root.expectSystemScreen() } }
    val current = state.settings
    PtgTheme(
        themeMode = current?.themeMode ?: app.ptgallery.data.settings.ThemeMode.SYSTEM,
        dynamicColor = current?.dynamicColor ?: true,
    ) {
        val videoPreferences = current?.let { VideoPreferences(it.videoAspect, root::setVideoAspect) }
        CompositionLocalProvider(
            LocalSystemScreens provides systemScreens,
            LocalVideoPreferences provides videoPreferences,
        ) {
            Surface(Modifier.fillMaxSize()) {
                if (current == null || state.lock == LockState.UNKNOWN) return@Surface
                if (current.appLockEnabled && current.blockScreenshots) SecureScreen()
                when {
                    state.lock == LockState.LOCKED -> LockScreen("App locked", state.lockMessage, root::unlock)
                    !current.onboardingComplete -> {
                        val requestAccess = rememberMediaPermissionRequest(root::onPermissionResult)
                        OnboardingScreen(onAllowAccess = requestAccess, onFinish = root::completeOnboarding)
                    }

                    else -> MainContent(navigation, root, state)
                }
            }
        }
    }
}

@Composable
private fun MainContent(navigation: NavHostController, root: RootViewModel, state: RootUiState) {
    val entry by navigation.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val topLevel = tabs.any { it.route == route }
    LaunchedEffect(Unit) { root.checkIndexReset() }
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    // A phone held sideways has too little height for a bottom bar, so it gets a compact rail.
    val compactRail = windowHeight < SHORT_WINDOW_HEIGHT && (topLevel || route == null)
    val open: (Tab) -> Unit = { tab ->
        navigation.navigate(tab.route) {
            popUpTo(navigation.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (state.fakeTelegram) FakeModeBanner()
        // The banner already covers the status bar, so nothing below should pad for it again.
        val belowBanner = if (state.fakeTelegram) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier
        Row(Modifier.weight(1f).then(belowBanner)) {
            if (compactRail) CompactNavigationRail(route, open)
            // Always at this place in the tree, so rotating or folding keeps the screens' state.
            NavigationSuiteScaffold(
                modifier = Modifier.weight(1f).then(
                    // The rail has already made room for whatever is at the start edge.
                    if (compactRail) {
                        Modifier.consumeWindowInsets(NavigationRailDefaults.windowInsets.only(WindowInsetsSides.Start))
                    } else {
                        Modifier
                    },
                ),
                layoutType = if (!compactRail && (topLevel || route == null)) {
                    // Bottom bar on phones, rail on wider windows such as tablets and unfolded devices.
                    NavigationSuiteScaffoldDefaults.calculateFromAdaptiveInfo(currentWindowAdaptiveInfo())
                } else {
                    NavigationSuiteType.None
                },
                navigationSuiteItems = {
                    tabs.forEach { tab ->
                        item(
                            selected = route == tab.route,
                            onClick = { open(tab) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { TabLabel(tab.label) },
                            modifier = Modifier.testTag("tab-${tab.route}"),
                        )
                    }
                },
            ) {
                AppNavHost(navigation, root, state)
            }
        }
    }
    if (state.showIndexResetNotice) {
        AlertDialog(
            onDismissRequest = root::dismissResetNotice,
            title = { Text("The local index was rebuilt") },
            text = {
                Text(
                    "The device key protecting the local index was no longer available, so a new index was created. " +
                        "Your photos and your Telegram backup are untouched. Use Restore to reload the backup index.",
                )
            },
            confirmButton = { TextButton(onClick = root::dismissResetNotice) { Text("OK") } },
        )
    }
}

/**
 * Icon-only rows of the minimum touch size, so that five destinations fit a phone held sideways.
 * It scrolls, so none can become unreachable however short the window is.
 */
@Composable
private fun CompactNavigationRail(route: String?, onOpen: (Tab) -> Unit) {
    Surface(color = NavigationRailDefaults.ContainerColor) {
        Column(
            Modifier.fillMaxHeight().windowInsetsPadding(NavigationRailDefaults.windowInsets)
                .verticalScroll(rememberScrollState()).selectableGroup(),
            verticalArrangement = Arrangement.Top,
        ) {
            tabs.forEach { tab ->
                NavigationRailItem(
                    selected = route == tab.route,
                    onClick = { onOpen(tab) },
                    icon = { Icon(tab.icon, contentDescription = tab.label) },
                    modifier = Modifier.height(COMPACT_ITEM_HEIGHT).testTag("tab-${tab.route}"),
                )
            }
        }
    }
}

/**
 * Five labels can't fit across a phone at the largest text sizes without breaking words, so
 * their growth is capped and they stay on one line. Screen readers still get the full name.
 */
@Composable
private fun TabLabel(text: String) {
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, minOf(density.fontScale, MAX_TAB_LABEL_FONT_SCALE)),
    ) {
        Text(text, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

/** Impossible to miss, so a fake upload can never be mistaken for a real backup. */
@Composable
fun FakeModeBanner() {
    Surface(color = MaterialTheme.colorScheme.error, modifier = Modifier.fillMaxWidth().testTag("fake-banner")) {
        Text(
            "FAKE TELEGRAM MODE: nothing is uploaded or backed up",
            Modifier.statusBarsPadding().padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.onError,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

package app.ptgallery.ui.nav

import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import app.ptgallery.common.model.MediaKind
import app.ptgallery.ui.RootUiState
import app.ptgallery.ui.RootViewModel
import app.ptgallery.ui.auth.ApiSetupScreen
import app.ptgallery.ui.auth.AuthViewModel
import app.ptgallery.ui.auth.LoginActions
import app.ptgallery.ui.auth.LoginScreen
import app.ptgallery.ui.backup.BackupViewModel
import app.ptgallery.ui.backup.DashboardNavigation
import app.ptgallery.ui.backup.DashboardScreen
import app.ptgallery.ui.backup.HistoryScreen
import app.ptgallery.ui.backup.QueueScreen
import app.ptgallery.ui.common.LocalOpenSettings
import app.ptgallery.ui.encryption.EncryptionScreen
import app.ptgallery.ui.encryption.EncryptionViewModel
import app.ptgallery.ui.gallery.AlbumsScreen
import app.ptgallery.ui.gallery.GalleryCallbacks
import app.ptgallery.ui.gallery.GalleryUiState
import app.ptgallery.ui.gallery.GalleryViewModel
import app.ptgallery.ui.gallery.MediaCollectionScreen
import app.ptgallery.ui.gallery.SearchScreen
import app.ptgallery.ui.gallery.SmartAlbum
import app.ptgallery.ui.gallery.SortScope
import app.ptgallery.ui.gallery.TimelineScreen
import app.ptgallery.ui.gallery.rememberDeviceDelete
import app.ptgallery.ui.gallery.rememberMediaPermissionRequest
import app.ptgallery.ui.gallery.rememberPhotoPicker
import app.ptgallery.ui.lock.LockScreen
import app.ptgallery.ui.people.FaceSettingsScreen
import app.ptgallery.ui.people.PeopleScreen
import app.ptgallery.ui.people.PeopleViewModel
import app.ptgallery.ui.people.PersonScreen
import app.ptgallery.ui.restore.RecoveryCallbacks
import app.ptgallery.ui.restore.RecoveryScreen
import app.ptgallery.ui.restore.RecoveryViewModel
import app.ptgallery.ui.restore.RestoreAlbumScreen
import app.ptgallery.ui.restore.RestoreAlbumViewModel
import app.ptgallery.ui.restore.RestoreCallbacks
import app.ptgallery.ui.restore.RestoreScreen
import app.ptgallery.ui.restore.RestoreViewModel
import app.ptgallery.ui.restore.RestoreViewerActions
import app.ptgallery.ui.restore.RestoreViewerScreen
import app.ptgallery.ui.restore.RestoreViewerViewModel
import app.ptgallery.ui.restore.TaskCardActions
import app.ptgallery.ui.restore.browserCallbacks
import app.ptgallery.ui.settings.AboutScreen
import app.ptgallery.ui.settings.AccountScreen
import app.ptgallery.ui.settings.DiagnosticsScreen
import app.ptgallery.ui.settings.DiagnosticsViewModel
import app.ptgallery.ui.settings.NetworkSettingsScreen
import app.ptgallery.ui.settings.PrivacyScreen
import app.ptgallery.ui.settings.SecuritySettingsScreen
import app.ptgallery.ui.settings.SettingsHubScreen
import app.ptgallery.ui.settings.SettingsNavigation
import app.ptgallery.ui.settings.SettingsViewModel
import app.ptgallery.ui.settings.UpdatesScreen
import app.ptgallery.ui.settings.UpdatesViewModel
import app.ptgallery.ui.viewer.ViewerPlaylist
import app.ptgallery.ui.viewer.ViewerScreen
import app.ptgallery.ui.viewer.ViewerViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

object Routes {
    const val PHOTOS = "photos"
    const val ALBUMS = "albums"
    const val PEOPLE = "people"
    const val VIDEOS = "videos"
    const val BACKUP = "backup"
    const val SEARCH = "search"
    const val ALBUM = "album/{id}"
    const val PERSON = "person/{id}"
    const val VIEWER = "viewer/{scope}?key={key}&arg={arg}"
    const val SETTINGS = "settings"
    const val NETWORK = "settings/network"
    const val SECURITY = "settings/security"
    const val ACCOUNT = "settings/account"
    const val FACES = "settings/faces"
    const val PRIVACY = "settings/privacy"
    const val DIAGNOSTICS = "settings/diagnostics"
    const val ABOUT = "settings/about"
    const val UPDATES = "settings/updates"
    const val API_SETUP = "api-setup"
    const val LOGIN = "login"
    const val ENCRYPTION = "encryption"
    const val QUEUE = "queue"
    const val HISTORY = "history"
    const val RESTORE = "restore"
    const val RESTORE_ALBUM = "restore/album/{${RestoreAlbumViewModel.ARGUMENT}}"
    const val RESTORE_VIEW = "restore/view/{${RestoreViewerViewModel.ARGUMENT}}"
    const val RECOVERY = "recovery"

    fun album(id: String) = "album/${Uri.encode(id)}"
    fun person(id: Long) = "person/$id"
    fun restoreAlbum(albumId: String) = "restore/album/${Uri.encode(albumId)}"
    fun restoreView(objectId: String) = "restore/view/${Uri.encode(objectId)}"
    fun viewer(scope: String, key: String, argument: String = "") =
        "viewer/$scope?key=${Uri.encode(key)}&arg=${Uri.encode(argument)}"
}

/**
 * Opens Settings from anywhere: Back returns to the exact screen it was opened from, and an
 * existing Settings screen is returned to instead of a second one being stacked.
 */
fun openSettings(navigation: NavHostController) {
    if (navigation.currentDestination?.route == Routes.SETTINGS) return
    if (!navigation.popBackStack(Routes.SETTINGS, inclusive = false)) {
        navigation.navigate(Routes.SETTINGS) { launchSingleTop = true }
    }
}

/** Opens [route] only from a screen that is in front, so a double tap can't open it twice. */
fun openFrom(navigation: NavHostController, from: NavBackStackEntry, route: String) {
    if (from.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        navigation.navigate(route) { launchSingleTop = true }
    }
}

/** Gives navigation access to the singleton that carries search results to the viewer. */
@HiltViewModel
class PlaylistViewModel @Inject constructor(val playlist: ViewerPlaylist) : ViewModel()

@Composable
private fun galleryCallbacks(viewModel: GalleryViewModel, onOpen: (String) -> Unit): GalleryCallbacks {
    val requestAccess = rememberMediaPermissionRequest(viewModel::refresh)
    val pick = rememberPhotoPicker(viewModel::addPicked)
    val deleteFromDevice = rememberDeviceDelete(viewModel::deleteFromDevice, viewModel::afterDeviceDelete)
    return GalleryCallbacks(
        open = { onOpen(it.mediaKey) },
        toggle = viewModel::toggle,
        toggleAll = viewModel::toggleAll,
        clearSelection = viewModel::clearSelection,
        backup = viewModel::backupNow,
        favorite = viewModel::setFavorite,
        exclude = viewModel::setExcluded,
        deleteFromBackup = viewModel::deleteFromBackup,
        deleteFromDevice = deleteFromDevice,
        refresh = viewModel::refresh,
        requestAccess = requestAccess,
        pick = pick,
        messageShown = viewModel::messageShown,
        restore = viewModel::restoreToDevice,
        needPreview = viewModel::needPreview,
        brokenPreview = viewModel::brokenPreview,
    )
}

@Composable
fun AppNavHost(navigation: NavHostController, root: RootViewModel, rootState: RootUiState) {
    val openSettings = remember(navigation) { { openSettings(navigation) } }
    CompositionLocalProvider(LocalOpenSettings provides openSettings) {
        AppGraph(navigation, root, rootState)
    }
}

@Composable
private fun AppGraph(navigation: NavHostController, root: RootViewModel, rootState: RootUiState) {
    val back: () -> Unit = { navigation.popBackStack() }
    val go: (String) -> Unit = { navigation.navigate(it) { launchSingleTop = true } }

    /** Backup contents are shown only after authentication when the user asked for that. */
    @Composable
    fun Protected(content: @Composable () -> Unit) {
        val until = rootState.restoreAuthorizedUntil
        if (rootState.settings?.requireAuthForRestore == true && !remember(until) { root.isRestoreSessionValid(until) }) {
            LockScreen("Restore is protected", rootState.lockMessage, root::authorizeRestore)
        } else {
            content()
        }
    }

    NavHost(navigation, startDestination = Routes.PHOTOS) {
        composable(Routes.PHOTOS) {
            val viewModel: GalleryViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            TimelineScreen(
                state, galleryCallbacks(viewModel) { go(Routes.viewer("all", it)) }, viewModel::setGrouping,
                onSearch = { go(Routes.SEARCH) },
                onSort = { viewModel.setSort(SortScope.PHOTOS, it) },
            )
        }
        composable(Routes.VIDEOS) {
            val viewModel: GalleryViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            val videos = remember(state.timeline) { state.timeline.filter { it.kind == MediaKind.VIDEO } }
            MediaCollectionScreen(
                "Videos", state, videos, state.grouping, galleryCallbacks(viewModel) { go(Routes.viewer("videos", it)) },
                emptyTitle = "No videos", emptyDescription = "Videos on this device and in your backup appear here.",
                sort = state.videoSort, onSort = { viewModel.setSort(SortScope.VIDEOS, it) },
                onGrouping = viewModel::setGrouping,
            )
        }
        composable(Routes.ALBUMS) {
            val viewModel: GalleryViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            AlbumsScreen(state) { go(Routes.album(it)) }
        }
        composable(Routes.ALBUM) { entry ->
            val viewModel: GalleryViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            val id = entry.arguments?.getString("id").orEmpty()
            AlbumDetail(id, viewModel, state, galleryCallbacks(viewModel) { go(Routes.viewer("album", it, id)) }, back)
        }
        composable(Routes.SEARCH) {
            val viewModel: GalleryViewModel = hiltViewModel()
            val playlist: PlaylistViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            val names by viewModel.personNames.collectAsStateWithLifecycle()
            SearchScreen(
                state, names, galleryCallbacks(viewModel) { go(Routes.viewer("search", it)) },
                onResults = { playlist.playlist.keys = it }, onBack = back,
            )
        }
        composable(Routes.VIEWER) {
            val viewModel: ViewerViewModel = hiltViewModel()
            val gallery: GalleryViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            val galleryState by gallery.state.collectAsStateWithLifecycle()
            ViewerScreen(viewModel, state, gallery, galleryState.message, back)
        }
        composable(Routes.PEOPLE) {
            val viewModel: PeopleViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            PeopleScreen(viewModel, state, { go(Routes.person(it)) }, { go(Routes.FACES) })
        }
        composable(Routes.PERSON) { entry ->
            val viewModel: PeopleViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            val id = entry.arguments?.getString("id")?.toLongOrNull() ?: 0
            PersonScreen(viewModel, state, id, { go(Routes.viewer("person", it, id.toString())) }, back)
        }
        composable(Routes.FACES) {
            val viewModel: PeopleViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            FaceSettingsScreen(viewModel, state, back)
        }
        composable(Routes.BACKUP) {
            val viewModel: BackupViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            DashboardScreen(
                state,
                DashboardNavigation(
                    apiSetup = { go(Routes.API_SETUP) }, signIn = { go(Routes.LOGIN) },
                    encryption = { go(Routes.ENCRYPTION) }, queue = { go(Routes.QUEUE) },
                    history = { go(Routes.HISTORY) }, restore = { go(Routes.RESTORE) },
                    networkSettings = { go(Routes.NETWORK) },
                ),
                viewModel::backupNow, viewModel::setPaused, viewModel::retryFailed, viewModel::messageShown,
            )
        }
        composable(Routes.QUEUE) {
            val viewModel: BackupViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            QueueScreen(
                state, viewModel::setPaused, viewModel::pause, viewModel::resume, viewModel::remove,
                viewModel::messageShown, viewModel::reevaluateSkipped, back,
            )
        }
        composable(Routes.HISTORY) {
            val viewModel: BackupViewModel = hiltViewModel()
            val events by viewModel.history.collectAsStateWithLifecycle()
            HistoryScreen(events, back)
        }
        composable(Routes.RESTORE) { entry ->
            Protected {
                val viewModel: RestoreViewModel = hiltViewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()
                val callbacks = remember(viewModel, entry) {
                    restoreCallbacks(viewModel, { openFrom(navigation, entry, it) }, { go(Routes.LOGIN) })
                }
                RestoreScreen(state, callbacks, back)
            }
        }
        composable(Routes.RESTORE_ALBUM) { entry ->
            Protected {
                val viewModel: RestoreAlbumViewModel = hiltViewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()
                val callbacks = remember(viewModel, entry) {
                    viewModel.browserCallbacks { openFrom(navigation, entry, Routes.restoreView(it)) }
                }
                RestoreAlbumScreen(state, callbacks, viewModel::clearSelection, back)
            }
        }
        composable(Routes.RESTORE_VIEW) {
            Protected {
                val viewModel: RestoreViewerViewModel = hiltViewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()
                val callbacks = remember(viewModel) { viewModel.browserCallbacks {} }
                val actions = remember(viewModel) {
                    RestoreViewerActions(
                        retry = viewModel::open, useThisConnection = viewModel::useThisConnection,
                        cancel = viewModel::cancel, removeDownload = viewModel::removeDownload,
                    )
                }
                RestoreViewerScreen(state, callbacks, actions, back)
            }
        }
        composable(Routes.RECOVERY) { entry ->
            Protected {
                val viewModel: RecoveryViewModel = hiltViewModel()
                val state by viewModel.state.collectAsStateWithLifecycle()
                val callbacks = remember(viewModel, entry) {
                    recoveryCallbacks(viewModel, { openFrom(navigation, entry, it) }, { go(Routes.LOGIN) })
                }
                RecoveryScreen(state, callbacks, back)
            }
        }
        composable(Routes.LOGIN) {
            val viewModel: AuthViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            LoginScreen(
                state,
                LoginActions(
                    submitPhone = viewModel::submitPhone, submitCode = viewModel::submitCode,
                    resend = viewModel::resendCode, submitPassword = viewModel::submitPassword,
                    submitEmail = viewModel::submitEmail, submitEmailCode = viewModel::submitEmailCode,
                    retry = viewModel::connect, openApiSetup = { go(Routes.API_SETUP) }, logOut = viewModel::logOut,
                    done = back,
                ),
                back,
            )
        }
        composable(Routes.API_SETUP) {
            val viewModel: AuthViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            ApiSetupScreen(
                state, viewModel::saveCredentials, viewModel::clearCredentials,
                onContinue = {
                    navigation.popBackStack()
                    go(Routes.LOGIN)
                },
                back,
            )
        }
        composable(Routes.ENCRYPTION) {
            val viewModel: EncryptionViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            EncryptionScreen(viewModel, state, back, back)
        }
        composable(Routes.SETTINGS) {
            val viewModel: SettingsViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            SettingsHubScreen(
                viewModel, state,
                SettingsNavigation(
                    network = { go(Routes.NETWORK) }, security = { go(Routes.SECURITY) },
                    encryption = { go(Routes.ENCRYPTION) }, account = { go(Routes.ACCOUNT) },
                    faces = { go(Routes.FACES) }, privacy = { go(Routes.PRIVACY) },
                    diagnostics = { go(Routes.DIAGNOSTICS) }, about = { go(Routes.ABOUT) },
                    updates = { go(Routes.UPDATES) },
                ),
                back,
            )
        }
        composable(Routes.NETWORK) {
            val viewModel: SettingsViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            NetworkSettingsScreen(viewModel, state, back)
        }
        composable(Routes.SECURITY) {
            val viewModel: SettingsViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            SecuritySettingsScreen(viewModel, state, { go(Routes.ENCRYPTION) }, back)
        }
        composable(Routes.ACCOUNT) {
            val viewModel: SettingsViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            AccountScreen(viewModel, state, { go(Routes.LOGIN) }, { go(Routes.API_SETUP) }, back)
        }
        composable(Routes.PRIVACY) {
            val viewModel: SettingsViewModel = hiltViewModel()
            val state by viewModel.state.collectAsStateWithLifecycle()
            PrivacyScreen(viewModel, state, back)
        }
        composable(Routes.DIAGNOSTICS) {
            val viewModel: DiagnosticsViewModel = hiltViewModel()
            DiagnosticsScreen(viewModel, back)
        }
        composable(Routes.ABOUT) { AboutScreen(back) }
        composable(Routes.UPDATES) {
            val viewModel: UpdatesViewModel = hiltViewModel()
            UpdatesScreen(viewModel, back)
        }
    }
}

fun restoreCallbacks(viewModel: RestoreViewModel, open: (String) -> Unit, signIn: () -> Unit) = RestoreCallbacks(
    browser = viewModel.browserCallbacks { open(Routes.restoreView(it)) },
    sync = TaskCardActions(
        start = viewModel::load, unlock = viewModel::unlock, resume = viewModel::resumeSync,
        useThisConnection = viewModel::useThisConnection, cancel = viewModel::cancelSync, signIn = signIn,
    ),
    confirmSync = viewModel::confirmSync,
    dismissSync = viewModel::dismissSync,
    openRecovery = { open(Routes.RECOVERY) },
    openAlbum = { open(Routes.restoreAlbum(it)) },
    clearSelection = viewModel::clearSelection,
    clearPreviews = viewModel::clearPreviews,
)

fun recoveryCallbacks(viewModel: RecoveryViewModel, open: (String) -> Unit, signIn: () -> Unit) = RecoveryCallbacks(
    browser = viewModel.browserCallbacks { open(Routes.restoreView(it)) },
    scan = TaskCardActions(
        start = viewModel::scan, unlock = viewModel::unlock, resume = viewModel::resume,
        useThisConnection = viewModel::useThisConnection, cancel = viewModel::cancelScan, signIn = signIn,
    ),
    confirmStart = viewModel::confirmStart,
    dismissStart = viewModel::dismissStart,
    openLocal = { open(Routes.viewer("all", it)) },
    backUp = viewModel::backUp,
    removeEntries = viewModel::removeEntries,
    clearSelection = viewModel::clearSelection,
)

@Composable
private fun AlbumDetail(
    id: String,
    viewModel: GalleryViewModel,
    state: GalleryUiState,
    callbacks: GalleryCallbacks,
    onBack: () -> Unit,
) {
    val items = remember(state.items, id) { SmartAlbum.itemsOf(id, state.items) }
    val smart = SmartAlbum.entries.firstOrNull { it.id == id }
    val album = state.albums.firstOrNull { it.bucketId == id }
    val title = smart?.title ?: album?.name ?: "Album"
    MediaCollectionScreen(
        title, state, items, state.grouping, callbacks,
        emptyTitle = "This album is empty", emptyDescription = "There is nothing here any more.",
        sort = state.albumSort, onSort = { viewModel.setSort(SortScope.ALBUMS, it) },
        onGrouping = viewModel::setGrouping,
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        actions = {
            // Only real device folders can be chosen for automatic backup.
            if (album != null && state.cloudBackupEnabled) {
                val included = state.autoBackupBuckets.isEmpty() || id in state.autoBackupBuckets
                Switch(
                    checked = included,
                    onCheckedChange = { viewModel.setAlbumAutoBackup(id, it, state.albums.map { a -> a.bucketId }) },
                    modifier = androidx.compose.ui.Modifier.semantics { contentDescription = "Back up this album automatically" },
                )
            }
        },
    )
}

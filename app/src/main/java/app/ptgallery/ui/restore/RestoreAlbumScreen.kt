package app.ptgallery.ui.restore

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.ptgallery.crypto.CatalogAlbum
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn

sealed interface AlbumContent {
    data object Loading : AlbumContent

    /** No such album: nothing is shown, and the user is taken back. */
    data object Missing : AlbumContent

    data class Loaded(val name: String, val items: List<BackupItem>) : AlbumContent
}

data class RestoreAlbumUiState(
    val content: AlbumContent = AlbumContent.Loading,
    val browser: BrowserUiState = BrowserUiState(),
)

/** One backed-up album, identified only by its stable id from the navigation arguments. */
@HiltViewModel
class RestoreAlbumViewModel @Inject constructor(
    saved: SavedStateHandle,
    services: BrowserServices,
    source: BackupItemSource,
    database: PtgDatabase,
) : BackupBrowserViewModel(saved, services) {

    val albumId: String = saved.get<String>(ARGUMENT).orEmpty()

    private val content: Flow<AlbumContent> = if (!CatalogAlbum.isValidId(albumId)) {
        flowOf(AlbumContent.Missing)
    } else {
        combine(
            database.backupAlbums().observe(albumId),
            // A join on this album's id: never the whole library.
            source.observe(database.backupAlbums().observeMembers(albumId)),
        ) { album, items ->
            if (album == null) AlbumContent.Missing else AlbumContent.Loaded(album.displayName, items)
        }
    }.shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    val state: StateFlow<RestoreAlbumUiState> = combine(
        content,
        browserState(
            content.map { current ->
                (current as? AlbumContent.Loaded)?.items?.mapTo(HashSet()) { it.objectId } ?: emptySet()
            },
        ),
    ) { current, browser -> RestoreAlbumUiState(current, browser) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RestoreAlbumUiState())

    companion object {
        const val ARGUMENT = "albumId"
    }
}

@Composable
fun RestoreAlbumScreen(
    state: RestoreAlbumUiState,
    callbacks: BrowserCallbacks,
    onClearSelection: () -> Unit,
    onBack: () -> Unit,
) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.browser.message, snackbar, callbacks.messageShown)
    var restoring by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    var deleting by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    val selection = state.browser.selection
    BackHandler(enabled = selection.isNotEmpty()) { onClearSelection() }
    val loaded = state.content as? AlbumContent.Loaded

    ScreenScaffold(loaded?.name ?: "Album", onBack, snackbar, showSettings = true) { padding ->
        when (val content = state.content) {
            AlbumContent.Loading -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }

            AlbumContent.Missing -> AlertDialog(
                onDismissRequest = onBack,
                title = { Text("Album not found") },
                text = { Text("This album isn't in the loaded backup. Nothing else is shown in its place.") },
                confirmButton = {
                    TextButton(onClick = onBack, Modifier.testTag("album-missing-back")) { Text("Back") }
                },
            )

            is AlbumContent.Loaded -> if (content.items.isEmpty()) {
                Box(Modifier.padding(padding)) {
                    EmptyState(Icons.Default.PhotoAlbum, "This album is empty", "It has no backed-up items.")
                }
            } else {
                LazyVerticalGrid(
                    GridCells.Adaptive(112.dp), Modifier.fillMaxSize().padding(padding).testTag("album-grid"),
                    contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    fullWidth("header") {
                        Text(
                            if (content.items.size == 1) "1 item" else "${content.items.size} items",
                            Modifier.padding(horizontal = 12.dp).testTag("album-count"),
                        )
                    }
                    state.browser.error?.let { error -> fullWidth("error") { ErrorCard(error) } }
                    if (selection.isNotEmpty()) {
                        fullWidth("selection") {
                            BrowserSelectionBar(
                                selection,
                                onDownload = { callbacks.download(selection.toList()) },
                                onRestoreToDevice = { restoring = selection.toList() },
                                onDelete = { deleting = selection.toList() },
                                onClear = onClearSelection,
                            )
                        }
                    } else {
                        fullWidth("select-all") {
                            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                                TextButton(onClick = { callbacks.select(content.items.map { it.objectId }) }) {
                                    Text("Select all")
                                }
                            }
                        }
                    }
                    backupTiles(content.items, selection, callbacks)
                }
            }
        }
    }
    BrowserDialogs(state.browser, restoring, deleting, callbacks) {
        restoring = emptyList()
        deleting = emptyList()
    }
}

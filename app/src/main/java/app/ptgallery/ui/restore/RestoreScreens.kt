package app.ptgallery.ui.restore

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Healing
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.BackupAlbumSummary
import app.ptgallery.data.db.RemoteTaskStatus
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.ErrorCard
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.NavigationRow
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SecureScreen
import coil.compose.AsyncImage

class RestoreCallbacks(
    val browser: BrowserCallbacks,
    val sync: TaskCardActions,
    val confirmSync: () -> Unit,
    val dismissSync: () -> Unit,
    val openRecovery: () -> Unit,
    val openAlbum: (String) -> Unit,
    val clearSelection: () -> Unit,
    val clearPreviews: () -> Unit,
)

enum class RestoreTab(val title: String) {
    TIMELINE("Timeline"), PHOTOS("Photos"), VIDEOS("Videos"), ALBUMS("Albums"), PEOPLE("People")
}

/** Dialogs remember which items they're about across rotation. */
internal val IdListSaver = listSaver<List<String>, String>(save = { it }, restore = { it })

/** Name, album and person-name search of the loaded backup. */
fun searchBackups(items: List<BackupItem>, people: Map<String, Set<String>>, query: String): List<BackupItem> {
    val text = query.trim()
    if (text.isEmpty()) return emptyList()
    val named = people.filterKeys { it.contains(text, ignoreCase = true) }.values.flatten().toSet()
    return items.filter {
        it.name.contains(text, ignoreCase = true) || it.albumName.contains(text, ignoreCase = true) ||
            it.objectId in named
    }
}

@Composable
fun RestoreScreen(state: RestoreUiState, callbacks: RestoreCallbacks, onBack: () -> Unit) {
    SecureScreen()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.browser.message, snackbar, callbacks.browser.messageShown)
    var tab by rememberSaveable { mutableStateOf(RestoreTab.TIMELINE) }
    var person by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var restoring by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    var deleting by rememberSaveable(stateSaver = IdListSaver) { mutableStateOf(emptyList<String>()) }
    // Deliberately not saveable: recovery secrets never go into saved instance state.
    var secret by remember { mutableStateOf("") }
    LaunchedEffect(state.sync?.status) { if (state.sync?.status == RemoteTaskStatus.COMPLETED) secret = "" }
    val selection = state.browser.selection
    BackHandler(enabled = person != null) { person = null }
    // Composed last, so Back leaves selection mode before anything else.
    BackHandler(enabled = selection.isNotEmpty()) { callbacks.clearSelection() }

    val searching = query.isNotBlank()
    val visible = remember(state.items, state.people, tab, person, query) {
        if (query.isNotBlank()) {
            searchBackups(state.items, state.people, query)
        } else {
            when (tab) {
                RestoreTab.TIMELINE -> state.items
                RestoreTab.PHOTOS -> state.items.filter { it.kind == MediaKind.PHOTO }
                RestoreTab.VIDEOS -> state.items.filter { it.kind == MediaKind.VIDEO }
                RestoreTab.ALBUMS -> emptyList()
                RestoreTab.PEOPLE -> person?.let { name -> state.items.filter { it.objectId in state.people[name].orEmpty() } }
                    .orEmpty()
            }
        }
    }
    val showsTiles = searching || tab == RestoreTab.TIMELINE || tab == RestoreTab.PHOTOS ||
        tab == RestoreTab.VIDEOS || (tab == RestoreTab.PEOPLE && person != null)

    ScreenScaffold("Restore", onBack, snackbar, showSettings = true) { padding ->
        if (!state.signedIn && !state.loading) {
            Box(Modifier.padding(padding)) {
                EmptyState(
                    Icons.Default.Lock, "Sign in to Telegram", "Sign in to find and download your encrypted backup.",
                    actionLabel = "Sign in", onAction = callbacks.sync.signIn,
                )
            }
            return@ScreenScaffold
        }
        // One list for the whole screen: in landscape or with large text the controls are taller
        // than the window, so they must scroll away to reach the items below.
        LazyVerticalGrid(
            GridCells.Adaptive(112.dp),
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().testTag("restore-grid"),
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            fullWidth("sync") {
                Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.browser.error?.let { ErrorCard(it, Modifier.testTag("browser-error")) }
                    SyncCard(state.sync, secret, { secret = it }, callbacks.sync)
                    NavigationRow(
                        "Recovery scan", "Compare this phone, the backup and Telegram, and repair what's missing",
                        Icons.Default.Healing, callbacks.openRecovery,
                    )
                }
            }
            fullWidth("search") {
                OutlinedTextField(
                    query, { query = it }, label = { Text("Search by name, album or person") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("backup-search"),
                )
            }
            if (!searching) {
                fullWidth("tabs") {
                    SecondaryScrollableTabRow(selectedTabIndex = tab.ordinal, edgePadding = 8.dp) {
                        RestoreTab.entries.forEach {
                            Tab(
                                it == tab,
                                onClick = {
                                    tab = it
                                    person = null
                                },
                                text = { Text(it.title) },
                                modifier = Modifier.testTag("restore-tab-${it.name}"),
                            )
                        }
                    }
                }
            }
            if (selection.isNotEmpty()) {
                fullWidth("selection") {
                    BrowserSelectionBar(
                        selection,
                        onDownload = { callbacks.browser.download(selection.toList()) },
                        onRestoreToDevice = { restoring = selection.toList() },
                        onDelete = { deleting = selection.toList() },
                        onClear = callbacks.clearSelection,
                    )
                }
            } else if (showsTiles && visible.isNotEmpty()) {
                fullWidth("select-all") {
                    FlowRow(Modifier.padding(horizontal = 8.dp)) {
                        TextButton(onClick = { callbacks.browser.select(visible.map { it.objectId }) }) { Text("Select all") }
                        if (state.items.any { it.isDownloaded }) {
                            TextButton(onClick = callbacks.clearPreviews) { Text("Clear decrypted previews") }
                        }
                    }
                }
            }
            when {
                state.loading -> fullWidth("loading") {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                searching -> {
                    fullWidth("results") {
                        Text(
                            if (visible.size == 1) "1 result" else "${visible.size} results",
                            Modifier.padding(horizontal = 12.dp).testTag("search-count"),
                        )
                    }
                    backupTiles(visible, selection, callbacks.browser)
                }

                state.items.isEmpty() && tab != RestoreTab.ALBUMS -> fullWidth("no-index") {
                    EmptyState(
                        Icons.Default.CloudDownload, "No backup loaded",
                        "Load it from Telegram. On a new device you'll need your passphrase or recovery key.",
                        fillAndScroll = false,
                    )
                }

                tab == RestoreTab.ALBUMS -> albumRows(state.albums, state.items, callbacks.openAlbum)

                tab == RestoreTab.PEOPLE && person == null -> personRows(state.people) { person = it }

                visible.isEmpty() -> fullWidth("empty") {
                    EmptyState(
                        Icons.Default.Image, "Nothing here", "This backup has nothing in this view.",
                        fillAndScroll = false,
                    )
                }

                else -> backupTiles(visible, selection, callbacks.browser)
            }
        }
    }

    state.confirmSync?.let { need ->
        ConnectionDialog(need, "Loading your backup", callbacks.confirmSync, callbacks.dismissSync)
    }
    BrowserDialogs(state.browser, restoring, deleting, callbacks.browser) {
        restoring = emptyList()
        deleting = emptyList()
    }
}

internal fun LazyGridScope.fullWidth(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
}

private fun LazyGridScope.albumRows(albums: List<BackupAlbumSummary>, items: List<BackupItem>, onOpen: (String) -> Unit) {
    if (albums.isEmpty()) {
        fullWidth("no-albums") {
            EmptyState(
                Icons.Default.PhotoAlbum, "No albums", "Albums appear once your backup is loaded.", fillAndScroll = false,
            )
        }
        return
    }
    val byId = items.associateBy { it.objectId }
    items(albums, key = { "album:${it.backupAlbumId}" }, span = { GridItemSpan(maxLineSpan) }) { album ->
        val cover = album.coverObjectId?.let(byId::get)
        Column {
            ListItem(
                headlineContent = { Text(album.displayName) },
                supportingContent = { Text(if (album.itemCount == 1) "1 item" else "${album.itemCount} items") },
                leadingContent = {
                    val picture: Any? = cover?.localUri ?: cover?.thumbnail
                    if (picture != null) {
                        AsyncImage(
                            picture, null, Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Icon(Icons.Default.PhotoAlbum, null, Modifier.size(40.dp))
                    }
                },
                modifier = Modifier.clickable(onClickLabel = "Open album") { onOpen(album.backupAlbumId) }
                    .testTag("backup-album-${album.backupAlbumId}"),
            )
            HorizontalDivider()
        }
    }
}

private fun LazyGridScope.personRows(people: Map<String, Set<String>>, onOpen: (String) -> Unit) {
    if (people.isEmpty()) {
        fullWidth("no-people") {
            EmptyState(
                Icons.Default.Image, "No people", "This backup index has no person names.", fillAndScroll = false,
            )
        }
        return
    }
    items(people.keys.sorted(), key = { "person:$it" }, span = { GridItemSpan(maxLineSpan) }) { name ->
        Column {
            ListItem(
                headlineContent = { Text(name) },
                supportingContent = { Text("${people[name].orEmpty().size} photos") },
                modifier = Modifier.clickable { onOpen(name) },
            )
            HorizontalDivider()
        }
    }
}

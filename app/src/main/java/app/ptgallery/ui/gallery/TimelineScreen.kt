package app.ptgallery.ui.gallery

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.ptgallery.common.gallery.MediaSort
import app.ptgallery.common.gallery.TimelineGrouping
import app.ptgallery.common.model.MediaKind
import app.ptgallery.data.db.LocalMediaEntity
import app.ptgallery.data.media.MediaAccess
import app.ptgallery.ui.common.AppTopBar
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.MessageEffect
import app.ptgallery.ui.common.SkeletonGrid

class GalleryCallbacks(
    val open: (LocalMediaEntity) -> Unit,
    val toggle: (String) -> Unit,
    val toggleAll: (List<String>) -> Unit,
    val clearSelection: () -> Unit,
    val backup: (List<String>) -> Unit,
    val favorite: (List<String>, Boolean) -> Unit,
    val exclude: (List<String>, Boolean) -> Unit,
    val deleteFromBackup: (List<String>) -> Unit,
    val deleteFromDevice: (List<LocalMediaEntity>) -> Unit,
    val refresh: () -> Unit,
    val requestAccess: () -> Unit,
    val pick: () -> Unit,
    val messageShown: () -> Unit,
    /** Saves cloud-only items back to the phone. */
    val restore: (List<String>) -> Unit = {},
    val needPreview: (LocalMediaEntity) -> Unit = {},
    val brokenPreview: (LocalMediaEntity) -> Unit = {},
)

/**
 * The shared body of the Photos, Videos and album screens: selection bar, permission
 * states, pull to refresh, skeleton and empty states, and the grid.
 */
@Composable
fun MediaCollectionScreen(
    title: String,
    state: GalleryUiState,
    items: List<LocalMediaEntity>,
    grouping: TimelineGrouping?,
    callbacks: GalleryCallbacks,
    emptyTitle: String,
    emptyDescription: String,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable () -> Unit = {},
    header: (@Composable () -> Unit)? = null,
    gridState: LazyGridState = rememberLazyGridState(),
    sort: MediaSort = MediaSort.NEWEST,
    onSort: ((MediaSort) -> Unit)? = null,
    onGrouping: ((TimelineGrouping) -> Unit)? = null,
) {
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, callbacks.messageShown)
    BackHandler(enabled = state.selection.isNotEmpty(), onBack = callbacks.clearSelection)
    val selected = items.filter { it.mediaKey in state.selection }
    val order = sort.forItems(items)
    val sorted = remember(items, order) { order.apply(items) }
    val videoOrders = remember(items) { items.isNotEmpty() && items.all { it.kind == MediaKind.VIDEO } }
    // A newly chosen order starts at the top. Coming back to the screen keeps the scroll position.
    var scrolledFor by rememberSaveable { mutableStateOf(order) }
    LaunchedEffect(order, state.loading) {
        if (!state.loading && scrolledFor != order) {
            scrolledFor = order
            gridState.scrollToItem(0)
        }
    }
    Scaffold(
        topBar = {
            if (state.selection.isNotEmpty()) {
                SelectionTopBar(
                    selected = selected,
                    onClose = callbacks.clearSelection,
                    onSelectAll = { callbacks.toggleAll(items.map { it.mediaKey }) },
                    onBackup = callbacks.backup,
                    onFavorite = callbacks.favorite,
                    onExclude = callbacks.exclude,
                    onDeleteFromBackup = callbacks.deleteFromBackup,
                    onDeleteFromDevice = callbacks.deleteFromDevice,
                    onRestore = callbacks.restore,
                )
            } else {
                AppTopBar(
                    title, navigationIcon,
                    actions = {
                        actions()
                        if (onSort != null) SortMenu(order, videoOrders, onSort, grouping, onGrouping)
                    },
                    showSettings = true,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (state.access == MediaAccess.PARTIAL) LimitedAccessBanner(callbacks.requestAccess)
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = callbacks.refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    state.loading -> SkeletonGrid()
                    items.isEmpty() && state.access == MediaAccess.NONE -> PermissionRequired(callbacks)
                    items.isEmpty() -> EmptyState(
                        Icons.Default.Photo, emptyTitle, emptyDescription,
                        actionLabel = "Refresh", onAction = callbacks.refresh,
                    )

                    else -> MediaGrid(
                        sorted, grouping.takeIf { order.byDate }, state.selection, callbacks.open, callbacks.toggle,
                        callbacks.toggleAll,
                        contentPadding = PaddingValues(bottom = 24.dp), header = header, state = gridState,
                        showSize = order == MediaSort.LARGEST || order == MediaSort.SMALLEST,
                        onNeedPreview = callbacks.needPreview, onBrokenPreview = callbacks.brokenPreview,
                        scrollLabel = order::placeOf,
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionRequired(callbacks: GalleryCallbacks) {
    Box(Modifier.fillMaxSize().testTag("permission-required")) {
        Column {
            Box(Modifier.weight(1f)) {
                EmptyState(
                    Icons.Default.Lock,
                    "Photo access is off",
                    "Allow access to photos and videos to see your gallery and back it up. Nothing leaves your " +
                        "device without being encrypted first. You can also pick individual items without granting access.",
                    actionLabel = "Allow access",
                    onAction = callbacks.requestAccess,
                )
            }
            TextButton(onClick = callbacks.pick, Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
                Text("Choose specific photos instead")
            }
        }
    }
}

@Composable
private fun LimitedAccessBanner(onChange: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 8.dp)) {
            Text("Limited access: only the photos and videos you allowed are shown and backed up.")
            TextButton(onClick = onChange) { Text("Change access") }
        }
    }
}

@Composable
fun TimelineScreen(
    state: GalleryUiState,
    callbacks: GalleryCallbacks,
    onGrouping: (TimelineGrouping) -> Unit,
    onSearch: () -> Unit,
    onSort: (MediaSort) -> Unit = {},
) {
    MediaCollectionScreen(
        title = "Photos",
        state = state,
        items = state.timeline,
        grouping = state.grouping,
        callbacks = callbacks,
        emptyTitle = "No photos or videos yet",
        emptyDescription = "Media on this device and in your backup will appear here.",
        actions = {
            IconButton(onClick = onSearch) { Icon(Icons.Default.Search, "Search") }
            IconButton(onClick = callbacks.pick) { Icon(Icons.Default.AddPhotoAlternate, "Choose photos to add") }
        },
        sort = state.photoSort,
        onSort = onSort,
        onGrouping = onGrouping,
    )
}

package app.ptgallery.ui.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ptgallery.ui.common.EmptyState
import app.ptgallery.ui.common.Formats
import app.ptgallery.ui.common.ScreenScaffold
import app.ptgallery.ui.common.SectionTitle
import app.ptgallery.ui.common.SkeletonGrid
import coil.compose.AsyncImage

private data class AlbumTile(val id: String, val title: String, val count: Int, val coverUri: String?, val detail: String)

@Composable
fun AlbumsScreen(state: GalleryUiState, onOpen: (String) -> Unit) {
    val smart = remember(state.items) {
        val now = System.currentTimeMillis()
        SmartAlbum.entries.mapNotNull { album ->
            val members = state.items.filter { album.matches(it, now) }
            if (members.isEmpty()) null else AlbumTile(album.id, album.title, members.size, members.first().uri, "")
        }
    }
    val folders = remember(state.albums) {
        state.albums.map { AlbumTile(it.bucketId, it.name, it.itemCount, it.coverUri, it.relativePath) }
    }
    ScreenScaffold("Albums", showSettings = true) { padding ->
        when {
            state.loading -> SkeletonGrid(Modifier.padding(padding))
            folders.isEmpty() -> Box(Modifier.padding(padding)) {
                EmptyState(Icons.Default.PhotoAlbum, "No albums yet", "Folders containing photos or videos appear here.")
            }

            else -> LazyVerticalGrid(
                GridCells.Adaptive(150.dp),
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("Collections") }
                items(smart, key = { it.id }) { AlbumCard(it, onOpen) }
                item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle("On this device") }
                items(folders, key = { it.id }) { AlbumCard(it, onOpen) }
            }
        }
    }
}

@Composable
private fun AlbumCard(album: AlbumTile, onOpen: (String) -> Unit) {
    Column(Modifier.clickable(role = Role.Button, onClickLabel = "Open album") { onOpen(album.id) }) {
        AsyncImage(
            model = album.coverUri, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Text(album.title, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            Formats.counted(album.count, "item"), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

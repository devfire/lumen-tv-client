package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.tv.material3.Button
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.lumen.tv.R
import com.lumen.tv.data.Album
import com.lumen.tv.data.LumenApi

/** Grid key of the "All photos" card; album ids are never negative. */
private const val ALL_PHOTOS_KEY = -1L

/** Album picker: D-pad grid, "All photos" first, then one card per album. */
@Composable
fun AlbumPickerScreen(vm: AlbumPickerViewModel, api: LumenApi, lastAlbumId: Long?, onOpenSettings: () -> Unit = {}) {
    val state by vm.state.collectAsState()
    val retryFocus = remember { FocusRequester() }
    val grid = rememberLazyGridState()
    val gridFocus = rememberGridFocus(initialKey = lastAlbumId ?: ALL_PHOTOS_KEY)
    val sortedAlbums = remember(state.albums, state.sort) { sortAlbums(state.albums, state.sort) }

    LifecycleResumeEffect(vm) {
        vm.refresh()
        onPauseOrDispose {}
    }
    LaunchedEffect(state.loading) {
        if (state.loading) return@LaunchedEffect
        if (state.error == null) {
            // "All photos" comes before the albums.
            gridFocus.restore(grid, sortedAlbums.size + 1) {
                if (it == 0) ALL_PHOTOS_KEY else sortedAlbums[it - 1].id
            }
        } else {
            try {
                retryFocus.requestFocus()
            } catch (_: IllegalStateException) {
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 36.dp)
            .onKeyEvent { event ->
                if (event.nativeKeyEvent.action == android.view.KeyEvent.ACTION_DOWN && event.key == Key.Menu) {
                    onOpenSettings(); true
                } else {
                    false
                }
            },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Pick an album", style = MaterialTheme.typography.headlineMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = vm::cycleSort) { Text("Sort: ${state.sort.label}") }
                Spacer(Modifier.width(12.dp))
                Button(onClick = onOpenSettings) { Text("Settings") }
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            state.error != null -> {
                Text(state.error!!, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(8.dp))
                Button(onClick = vm::refresh, modifier = Modifier.focusRequester(retryFocus)) { Text("Retry") }
            }
            state.loading -> Text(if (state.reconnecting) "Reconnecting…" else "Loading albums…")
            else -> {
                if (state.reconnecting) Text("Reconnecting…")
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = grid,
                    contentPadding = PaddingValues(vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = ALL_PHOTOS_KEY) {
                        AlbumCard(
                            title = "All photos",
                            subtitle = "Whole library",
                            coverUrl = null,
                            selected = lastAlbumId == null,
                            modifier = gridFocus.cell(ALL_PHOTOS_KEY),
                            onClick = { vm.pick(null, "All photos") },
                        )
                    }
                    items(sortedAlbums, key = { it.id }) { album ->
                        AlbumCard(
                            title = album.displayTitle,
                            subtitle = pluralStringResource(
                                R.plurals.item_count,
                                album.item_count.toInt(),
                                album.item_count,
                            ),
                            coverUrl = album.cover_image_url?.let { api.resolve(it) },
                            selected = lastAlbumId == album.id,
                            modifier = gridFocus.cell(album.id),
                            onClick = { vm.pick(album.id, album.displayTitle) },
                        )
                    }
                    if (sortedAlbums.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text("No albums yet — “All photos” plays the whole library.")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumCard(
    title: String,
    subtitle: String,
    coverUrl: String?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(224.dp),
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(16.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            focusedContainerColor = MaterialTheme.colorScheme.onSurface,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            focusedContentColor = MaterialTheme.colorScheme.background,
        ),
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
            if (coverUrl != null) {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(8.dp)),
                )
                Spacer(Modifier.height(8.dp))
            }
            Text(if (selected) "● $title" else title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Card and grid header text for an album. */
private val Album.displayTitle: String
    get() = title?.takeIf { it.isNotBlank() } ?: "Untitled album"

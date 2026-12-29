package com.lumen.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.lumen.tv.R
import com.lumen.tv.data.LumenApi
import coil3.compose.AsyncImage
import com.lumen.tv.data.MAX_PEEK_N
import com.lumen.tv.data.MediaKind
import com.lumen.tv.data.SlideItem
import com.lumen.tv.data.mediaKind

/** Pages fetched per scroll trigger; keeps the D-pad from reaching an unloaded row. */
private const val SCROLL_AHEAD = MAX_PEEK_N

internal fun showsVideoBadge(item: SlideItem): Boolean = item.mediaKind() == MediaKind.Video

/**
 * Pick a photo: D-pad grid of thumbnails in slideshow order. Selecting a
 * cell opens the slideshow at that photo's position.
 */
@Composable
fun PhotoGridScreen(
    vm: PhotoGridViewModel,
    api: LumenApi,
    title: String,
    onBack: () -> Unit,
    onPick: (position: Long) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val state by vm.state.collectAsState()
    val buttonFocus = remember { FocusRequester() }
    val grid = rememberLazyGridState()
    val gridFocus = rememberGridFocus(initialKey = 0)
    val showsGrid = state.entries.isNotEmpty()

    LaunchedEffect(Unit) { vm.start() }
    // Also keyed on the error: a fast Retry can clear it without `loading` ever being seen.
    LaunchedEffect(state.loading, showsGrid, state.error == null) {
        if (state.loading) return@LaunchedEffect
        if (showsGrid) {
            gridFocus.restore(grid, state.entries.size) { state.entries[it].position }
        } else {
            try {
                buttonFocus.requestFocus()
            } catch (_: IllegalStateException) {
            }
        }
    }
    // Stay ahead of the D-pad: fetch more pages as the last visible cell nears
    // the end of the loaded entries.
    LaunchedEffect(grid) {
        snapshotFlow { grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect {
                if (!state.exhausted && it >= state.entries.size - SCROLL_AHEAD) vm.requestMore()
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
            Column {
                Text(title, style = MaterialTheme.typography.headlineMedium)
                state.total?.let {
                    Text(
                        pluralStringResource(R.plurals.item_count, it.toInt(), it),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Button(onClick = onOpenSettings) { Text("Settings") }
        }
        Spacer(Modifier.height(8.dp))
        when {
            showsGrid -> {
                // A later page failing keeps the photos already loaded.
                state.error?.let { error ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(error, color = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(12.dp))
                        Button(onClick = vm::retry) { Text("Retry") }
                    }
                }
                if (state.reconnecting) Text("Reconnecting…")
                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    state = grid,
                    contentPadding = PaddingValues(vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(state.entries, key = { it.position }) { entry ->
                        PhotoCell(
                            url = api.resolve(entry.item.image_url),
                            position = entry.position,
                            showVideoBadge = showsVideoBadge(entry.item),
                            modifier = gridFocus.cell(entry.position),
                            onClick = { onPick(entry.position) },
                        )
                    }
                }
            }
            state.error != null -> {
                Text(state.error!!, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(8.dp))
                Button(onClick = vm::retry, modifier = Modifier.focusRequester(buttonFocus)) { Text("Retry") }
            }
            state.loading -> Text("Loading photos…")
            state.reconnecting -> Text("Reconnecting…")
            else -> {
                Text("No photos here yet — sync in admin UI")
                Spacer(Modifier.height(8.dp))
                Button(onClick = onBack, modifier = Modifier.focusRequester(buttonFocus)) { Text("Back to albums") }
            }
        }
    }
}

@Composable
private fun PhotoCell(
    url: String?,
    position: Long,
    showVideoBadge: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(shape = RoundedCornerShape(12.dp)),
        // The cell is a full-bleed photo, so focus is shown by a border, not colors.
        border = ClickableSurfaceDefaults.border(
            focusedBorder = androidx.tv.material3.Border(
                border = BorderStroke(3.dp, MaterialTheme.colorScheme.onSurface),
            ),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
            AsyncImage(
                model = url,
                contentDescription = if (showVideoBadge) "Video ${position + 1}" else "Photo ${position + 1}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (showVideoBadge) {
                Text(
                    text = "▶",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .background(
                            color = Color.Black.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

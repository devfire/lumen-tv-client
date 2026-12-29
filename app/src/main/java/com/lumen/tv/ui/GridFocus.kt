package com.lumen.tv.ui

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.flow.first

/** Keeps a lazy grid's focused cell across navigation; see [rememberGridFocus]. */
internal class GridFocus(private val lastKey: MutableLongState) {
    /** The cell [restore] wants focused, as soon as it is composed. */
    private var pending by mutableStateOf<Long?>(null)

    /** Modifier for the cell holding [key]; every focusable cell needs it. */
    @Composable
    fun cell(key: Long): Modifier {
        val requester = remember { FocusRequester() }
        val wanted = pending == key
        LaunchedEffect(wanted) {
            if (wanted) {
                requester.requestFocus()
                pending = null
            }
        }
        return Modifier.focusRequester(requester).onFocusChanged { if (it.isFocused) lastKey.longValue = key }
    }

    /** Scroll to and focus the cell last focused, or the first one if it is gone. */
    suspend fun restore(grid: LazyGridState, count: Int, keyAt: (Int) -> Long) {
        // Read before the first layout: until then no cell can take focus and overwrite it.
        val last = lastKey.longValue
        val index = (0 until count).firstOrNull { keyAt(it) == last } ?: 0
        val key = keyAt(index)
        val visible = snapshotFlow { grid.layoutInfo.visibleItemsInfo }.first { it.isNotEmpty() }
        if (visible.none { it.index == index }) grid.scrollToItem(index)
        pending = key
    }
}

/** [initialKey] is the cell to focus when the screen has not had focus before. */
@Composable
internal fun rememberGridFocus(initialKey: Long): GridFocus {
    val lastKey = rememberSaveable { mutableLongStateOf(initialKey) }
    return remember(lastKey) { GridFocus(lastKey) }
}

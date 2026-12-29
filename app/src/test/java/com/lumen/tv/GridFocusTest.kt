package com.lumen.tv

import android.os.Looper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Surface
import com.lumen.tv.ui.rememberGridFocus
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GridFocusTest {
    @Test
    fun returningToAGridFocusesTheCellThatHadFocus() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val shown = mutableStateOf(true)
        val clicked = mutableListOf<Long>()
        activity.setContent {
            val saved = rememberSaveableStateHolder()
            if (shown.value) {
                saved.SaveableStateProvider("grid") {
                    val grid = rememberLazyGridState()
                    // 150 stands for the cell the user left; it starts far off screen.
                    val focus = rememberGridFocus(initialKey = 150)
                    LaunchedEffect(Unit) { focus.restore(grid, 200) { it.toLong() } }
                    LazyVerticalGrid(columns = GridCells.Fixed(4), state = grid) {
                        items(200, key = { it.toLong() }) { index ->
                            Surface(
                                onClick = { clicked += index.toLong() },
                                modifier = focus.cell(index.toLong()).size(80.dp),
                            ) {}
                        }
                    }
                }
            }
        }
        fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        fun press(code: Int) {
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                activity.window.decorView.dispatchKeyEvent(KeyEvent(action, code))
                idle()
            }
        }
        idle()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)

        shown.value = false
        idle()
        shown.value = true
        idle()
        press(KeyEvent.KEYCODE_DPAD_CENTER)

        assertEquals(listOf(150L, 151L), clicked)
    }
}

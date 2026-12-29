package com.lumen.tv.ui

import android.view.KeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent

/**
 * Focus request that tolerates a target that is not composed yet. Every
 * screen wants the first control focused as soon as it appears; calling
 * [FocusRequester.requestFocus] before then throws [IllegalStateException].
 */
/** Returns false when the target is not composed yet, so callers can retry later. */
fun FocusRequester.requestFocusSafely(): Boolean =
    try {
        requestFocus()
        true
    } catch (_: IllegalStateException) {
        false
    }

/**
 * Menu key opens Settings. Key repeat is ignored: a held remote would
 * otherwise push Settings once per repeat (the slideshow's handler already
 * behaved this way; the grid screens did not).
 */
fun Modifier.onMenuKey(onMenu: () -> Unit): Modifier = onKeyEvent { event ->
    if (event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN && event.key == Key.Menu) {
        if (event.nativeKeyEvent.repeatCount == 0) onMenu()
        true
    } else {
        false
    }
}

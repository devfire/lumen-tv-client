package com.lumen.tv

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.darkColorScheme
import com.lumen.tv.ui.NavGraph

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as LumenApp
        setContent {
            // TV is watched in the dark: pin the dark scheme (the tv-material
            // default is light). Surface paints its background and sets
            // LocalContentColor to onBackground: without it every Text falls
            // back to black on the dark window background.
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    NavGraph(app = app)
                }
            }
        }
    }
}

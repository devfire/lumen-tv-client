package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.lumen.tv.BuildConfig
import com.lumen.tv.LumenApp
@Composable
fun SettingsScreen(app: LumenApp, onSignedOut: () -> Unit, onBack: () -> Unit) {
    val vm: SettingsViewModel = viewModel(
        factory = SettingsViewModel.factory(app, onSignedOut),
    )
    SettingsContent(vm = vm, onBack = onBack)
}


@Composable
private fun SettingsContent(vm: SettingsViewModel, onBack: () -> Unit) {
    val state by vm.state.collectAsState()
    val focus = remember { FocusRequester() }

    Column(
        modifier = Modifier.fillMaxSize().padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        BasicTextField(
            value = state.serverUrl,
            onValueChange = vm::onUrlChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            decorationBox = { inner ->
                Column {
                    Text("Server URL")
                    Spacer(Modifier.height(4.dp))
                    inner()
                }
            },
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Advance every ${state.intervalSecs}s")
            Button(onClick = { vm.stepInterval(-5) }) { Text("−") }
            Button(onClick = { vm.stepInterval(5) }) { Text("+") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("720p", "1080p").forEach { bucket ->
                Button(onClick = { vm.selectSize(bucket) }) {
                    Text(if (state.sizeBucket == bucket) "● $bucket" else bucket)
                }
            }
            if (state.canOffer4k) {
                Button(onClick = { vm.selectSize("4k") }) {
                    Text(if (state.sizeBucket == "4k") "● 4k" else "4k")
                }
            }
        }

        state.error?.let { Text(it) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = vm::save, enabled = !state.saving) {
                Text(if (state.saving) "Saving…" else "Save")
            }
            Button(onClick = { vm.savePrefsOnly(); onBack() }) { Text("Done") }
            Button(onClick = vm::signOut) { Text("Sign out (clear token)") }
        }

        Text("Lumen TV ${BuildConfig.VERSION_NAME}")
    }
}

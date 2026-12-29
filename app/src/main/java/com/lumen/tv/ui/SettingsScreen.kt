package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.lumen.tv.data.LumenApi
import com.lumen.tv.data.SizeBucket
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

    LaunchedEffect(Unit) { focus.requestFocusSafely() }

    Column(
        modifier = Modifier.fillMaxSize().padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)

        ServerUrlField(
            label = "Server URL",
            value = state.serverUrl,
            onValueChange = vm::onUrlChange,
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )

        if (LumenApi.isCleartextUrl(state.serverUrl)) {
            Text(
                "Unencrypted (HTTP) connection — the token and photos can be read by others on this network. Use https:// if your server supports it.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Advance every ${state.intervalSecs}s")
            Button(onClick = { vm.stepInterval(-5) }) { Text("−") }
            Button(onClick = { vm.stepInterval(5) }) { Text("+") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(SizeBucket.P720, SizeBucket.P1080).forEach { bucket ->
                Button(onClick = { vm.selectSize(bucket) }) {
                    Text(if (state.sizeBucket == bucket) "● ${bucket.wire}" else bucket.wire)
                }
            }
            if (state.canOffer4k) {
                Button(onClick = { vm.selectSize(SizeBucket.K4) }) {
                    Text(if (state.sizeBucket == SizeBucket.K4) "● 4k" else "4k")
                }
            }
        }

        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        state.pendingMigrationUrl?.let { targetUrl ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Server address changed to $targetUrl. Is this the same server at a new address?",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = vm::confirmMigrateToken, enabled = !state.saving) {
                        Text("Same server — keep pairing")
                    }
                    Button(onClick = vm::switchServerAndRepair, enabled = !state.saving) {
                        Text("New server — re-pair")
                    }
                    Button(onClick = vm::cancelMigration, enabled = !state.saving) {
                        Text("Cancel")
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = vm::save, enabled = !state.saving) {
                Text(if (state.saving) "Saving…" else "Save")
            }
            Button(onClick = { vm.savePrefsOnly(onSaved = onBack) }, enabled = !state.saving) { Text("Done") }
            Button(onClick = vm::signOut) { Text("Sign out (clear token)") }
        }

        Text(
            "Sign-out and re-pairing revoke this TV's token on the server when possible. " +
                "On an older server the token stays valid until this TV is removed in the server admin page.",
            style = MaterialTheme.typography.bodyMedium,
        )

        Text("Lumen TV ${BuildConfig.VERSION_NAME}")
    }
}

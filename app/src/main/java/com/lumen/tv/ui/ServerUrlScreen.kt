package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.lumen.tv.data.LumenApi

/** Discovery-first setup; manual URL is the guaranteed fallback. */
@Composable
fun ServerUrlScreen(vm: ServerUrlViewModel) {
    val state by vm.state.collectAsState()
    val firstFocus = remember { FocusRequester() }
    // Auto-focus the first server once, and never while the user is typing an address.
    var interacted by remember { mutableStateOf(false) }
    var autoFocused by remember { mutableStateOf(false) }

    // Fresh scan on every entry (e.g. returning from the pairing screen).
    LaunchedEffect(Unit) { vm.rescan() }

    LaunchedEffect(state.servers) {
        if (!autoFocused && !interacted && state.servers.isNotEmpty()) {
            try {
                firstFocus.requestFocus()
                autoFocused = true
            } catch (_: IllegalStateException) {
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(48.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Choose your Lumen server", style = MaterialTheme.typography.headlineMedium)

        if (state.servers.isEmpty() && state.scanned) {
            Text("No servers found — enter address manually")
        } else if (state.servers.isEmpty()) {
            Text("Scanning for servers…")
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.servers, key = { it.url }) { server ->
                val modifier = if (state.servers.firstOrNull()?.url == server.url) {
                    Modifier.focusRequester(firstFocus)
                } else {
                    Modifier
                }
                Button(
                    onClick = { vm.connect(server.url) },
                    enabled = server.ready && !state.connecting,
                    modifier = modifier,
                ) {
                    val label = when {
                        !server.ready && LumenApi.isCleartextUrl(server.url) ->
                            "${server.url} (not ready, unencrypted)"
                        !server.ready -> "${server.url} (not ready)"
                        LumenApi.isCleartextUrl(server.url) -> "${server.url} (unencrypted)"
                        else -> server.url
                    }
                    Text(label)
                }
            }
        }

        Button(onClick = { vm.rescan() }) {
            Text("Rescan for servers")
        }

        ServerUrlField(
            label = "Server address (e.g. 192.168.x.x:8080 or https://…)",
            value = state.manualUrl,
            onValueChange = {
                interacted = true
                vm.onManualUrlChange(it)
            },
            modifier = Modifier.fillMaxWidth(),
        )

        if (LumenApi.isCleartextUrl(state.manualUrl)) {
            Text(
                "Unencrypted (HTTP) connection — the pairing code, token and photos can be read by others on this network. Use https:// if your server supports it.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        Button(
            onClick = { vm.connect(state.manualUrl) },
            enabled = !state.connecting,
        ) {
            Text(if (state.connecting) "Connecting…" else "Connect")
        }

        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

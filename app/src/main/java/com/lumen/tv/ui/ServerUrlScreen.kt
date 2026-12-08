package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text

/** Discovery-first setup; manual URL is the guaranteed fallback. */
@Composable
fun ServerUrlScreen(vm: ServerUrlViewModel) {
    val state by vm.state.collectAsState()
    val firstFocus = remember { FocusRequester() }

    LaunchedEffect(state.servers) {
        if (state.servers.isNotEmpty()) {
            try {
                firstFocus.requestFocus()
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
                    Text(if (server.ready) server.url else "${server.url} (not ready)")
                }
            }
        }

        BasicTextField(
            value = state.manualUrl,
            onValueChange = vm::onManualUrlChange,
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Column {
                    Text("Server address (http://192.168.x.x:8080)")
                    Spacer(Modifier.height(4.dp))
                    inner()
                }
            },
        )

        Button(
            onClick = { vm.connect(state.manualUrl) },
            enabled = !state.connecting,
        ) {
            Text(if (state.connecting) "Connecting…" else "Connect")
        }

        state.error?.let { Text(it) }
    }
}

package com.lumen.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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

/** Device-code pairing: code as displayed (never reformatted), verify URL, QR, countdown. */
@Composable
fun PairingScreen(
    vm: PairingViewModel,
    onChangeServer: () -> Unit = {},
) {
    val state by vm.state.collectAsState()
    val retryFocus = remember { FocusRequester() }
    val changeServerFocus = remember { FocusRequester() }

    LaunchedEffect(state.statusMessage != null) {
        try {
            if (state.statusMessage != null) {
                retryFocus.requestFocus()
            } else {
                changeServerFocus.requestFocus()
            }
        } catch (_: IllegalStateException) {
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 48.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Pair this TV", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))

        if (state.loading) {
            Text("Requesting code…")
        } else if (state.userCode.isNotEmpty()) {
            Text(state.userCode, style = MaterialTheme.typography.displayMedium)
            Spacer(Modifier.height(4.dp))
            Text("Scan to approve • expires in ${formatCountdown(state.expiresInSecs)}")
            if (state.verifyUrl.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text("Or open ${state.verifyUrl}", style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(12.dp))
            if (state.qrContent.isNotEmpty()) {
                QrCode(state.qrContent, modifier = Modifier.size(240.dp))
            }
        }

        Spacer(Modifier.height(16.dp))

        if (state.reconnecting) Text("Reconnecting…")
        state.retryCountdownSecs?.let { Text("Rate limited — retrying in ${it}s") }
        state.statusMessage?.let {
            Text(it)
            Spacer(Modifier.height(8.dp))
        }

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (state.statusMessage != null) {
                Button(onClick = vm::getNewCode, modifier = Modifier.focusRequester(retryFocus)) {
                    Text("Get new code")
                }
            }
            Button(
                onClick = onChangeServer,
                modifier = Modifier.focusRequester(changeServerFocus),
            ) {
                Text("Change server")
            }
        }
    }
}

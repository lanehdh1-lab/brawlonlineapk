// SPDX-License-Identifier: GPL-2.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.dolphinemu.dolphinemu.ui.theme.DolphinScaffold

@Composable
fun BrawlSetupScreen(
    state: SetupUiState,
    onBack: () -> Unit,
    onInstall: () -> Unit,
    onInstallPlugin: () -> Unit,
    onCancel: () -> Unit,
    onPickDisc: () -> Unit,
    onSaveReport: () -> Unit,
    onPhoneGraphics: () -> Unit = {},
) {
    val s = state.status
    val busy = state.running != null
    DolphinScaffold(
        title = { Text("Game setup") },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Brawl Online needs Project+'s game files and your own Brawl ISO. Do the steps in " +
                    "order and keep the app open while they run.",
                style = MaterialTheme.typography.bodyMedium,
            )

            StepCard(
                title = "1. Project+ files",
                done = s.filesInstalled,
                text = if (s.filesInstalled) "Installed (Project+ ${PplusRelease.VERSION})."
                else "Downloads Project+'s SD card, save template and launcher (about 2 GB of free space; " +
                    "use Wi-Fi).",
            ) {
                if (!s.filesInstalled && !busy)
                    Button(onClick = onInstall) { Text("Download and install") }
            }

            StepCard(
                title = "2. Brawl ISO",
                done = s.discOk,
                text = when {
                    state.discMessage != null -> state.discMessage
                    s.discOk -> "Using: ${s.discPath?.let { android.net.Uri.decode(it).substringAfterLast(':').substringAfterLast("primary/") } ?: ""}"
                    else -> "Choose your NTSC-U Super Smash Bros. Brawl ISO (WBFS and RVZ work too)."
                },
            ) {
                if (!busy)
                    OutlinedButton(onClick = onPickDisc) { Text(if (s.discOk) "Choose another" else "Choose ISO") }
            }

            StepCard(
                title = "Phone graphics",
                done = state.phoneGraphics != null,
                text = state.phoneGraphics
                    ?: ("Picks the graphics settings that suit this phone for smooth online play: Vulkan " +
                        "or OpenGL depending on its GPU, the game's own resolution, and shaders prepared " +
                        "in the background so the game doesn't hitch the first time something appears."),
                showStatus = state.phoneGraphics != null,
            ) {
                OutlinedButton(onClick = onPhoneGraphics) { Text("Use phone graphics settings") }
            }

            StepCard(
                title = "Game does not start?",
                done = false,
                text = "Start the game once, come back here and save the report. It holds the setup " +
                    "state and the emulator's log; send me the file.",
                showStatus = false,
            ) {
                OutlinedButton(onClick = onSaveReport) { Text("Save diagnostic report") }
            }

            if (busy) {
                val p = state.progress
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (state.running == "plugin") "Installing the game plugin…"
                            else p?.label?.let { "$it…" } ?: "Starting…",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (p != null && p.total > 0) {
                            LinearProgressIndicator(progress = { p.done.toFloat() / p.total }, Modifier.fillMaxWidth())
                            Text("${p.done / (1024 * 1024)} of ${p.total / (1024 * 1024)} MB", style = MaterialTheme.typography.bodySmall)
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        OutlinedButton(onClick = onCancel) { Text("Cancel") }
                    }
                }
            }

            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            state.notice?.let {
                Text(it, color = MaterialTheme.colorScheme.primary)
            }
            // The game plugin installs with step 1 (and again before a launch if it is missing).
            if (s.filesInstalled && s.discOk) {
                Text(
                    "All set. Go back and open Brawl Online to sign in and play.",
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}

@Composable
private fun StepCard(
    title: String,
    done: Boolean,
    text: String,
    showStatus: Boolean = true,
    action: @Composable () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (showStatus)
                    Text(if (done) "Done" else "To do", style = MaterialTheme.typography.labelLarge)
            }
            Text(text, style = MaterialTheme.typography.bodyMedium)
            action()
        }
    }
}

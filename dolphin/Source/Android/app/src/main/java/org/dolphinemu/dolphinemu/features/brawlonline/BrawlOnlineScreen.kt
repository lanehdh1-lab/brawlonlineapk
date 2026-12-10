// SPDX-License-Identifier: GPL-2.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package org.dolphinemu.dolphinemu.features.brawlonline

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.dolphinemu.dolphinemu.ui.theme.DolphinScaffold

class GameChoice(val title: String, val path: String)

@Composable
fun BrawlOnlineScreen(
    state: OnlineUiState,
    games: List<GameChoice>,
    onBack: () -> Unit,
    vm: BrawlOnlineViewModel,
) {
    DolphinScaffold(
        title = {
            Column {
                Text("Brawl Online")
                Text(BrawlVersion.label(), style = MaterialTheme.typography.bodySmall)
            }
        },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        },
    ) { padding ->
        Column(Modifier.padding(padding).padding(horizontal = 16.dp)) {
            if (state.busy)
                CircularProgressIndicator(Modifier.size(24.dp))
            state.error?.let { Message(it, MaterialTheme.colorScheme.error, vm) }
            state.notice?.let { Message(it, MaterialTheme.colorScheme.primary, vm) }

            val account = state.account
            when {
                account == null -> LoginForm(state.busy, vm)
                account.userJson == null -> ConnectCodeForm(account, state.busy, vm)
                else -> Home(state, account, games, vm)
            }
        }
    }
}

@Composable
private fun Message(text: String, color: androidx.compose.ui.graphics.Color, vm: BrawlOnlineViewModel) {
    Text(text, color = color, modifier = Modifier.padding(vertical = 8.dp).clickable { vm.dismissMessages() })
}

@Composable
private fun LoginForm(busy: Boolean, vm: BrawlOnlineViewModel) {
    var signUp by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (signUp) "Create an account" else "Sign in", style = MaterialTheme.typography.titleLarge)
        if (signUp)
            OutlinedTextField(name, { name = it }, label = { Text("Display name") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
        OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth())
        Button(
            onClick = { if (signUp) vm.signUp(email, password, name) else vm.login(email, password) },
            enabled = !busy && email.isNotBlank() && password.isNotEmpty() && (!signUp || name.isNotBlank()),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (signUp) "Sign up" else "Sign in") }
        TextButton(onClick = { signUp = !signUp }) {
            Text(if (signUp) "I already have an account" else "Create an account")
        }
    }
}

@Composable
private fun ConnectCodeForm(account: Account, busy: Boolean, vm: BrawlOnlineViewModel) {
    var letters by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Welcome, ${account.displayName}", style = MaterialTheme.typography.titleLarge)
        if (account.emailVerificationRequired && !account.emailVerified) {
            Text("Verify your email first: open the link we sent to ${account.email}.")
            OutlinedButton(onClick = vm::resendVerification, enabled = !busy) { Text("Resend email") }
        }
        Text("Pick the letters of your connect code (2 to 4, like SARA). A number is added.")
        OutlinedTextField(
            letters, { letters = it.filter(Char::isLetter).uppercase().take(4) },
            label = { Text("Connect code letters") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { vm.chooseConnectCode(letters) },
            enabled = !busy && letters.length in 2..4,
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Continue") }
        TextButton(onClick = vm::logout) { Text("Sign out") }
    }
}

@Composable
private fun Home(state: OnlineUiState, account: Account, games: List<GameChoice>, vm: BrawlOnlineViewModel) {
    var pickGame by remember { mutableStateOf(false) }
    var pickDelay by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    val rooms = state.rooms

    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { ReadyToPlay(state.readiness, vm) }
        item {
            Text(account.displayName, style = MaterialTheme.typography.titleLarge)
            Text(
                "${account.userJson?.connectCode}  ·  ${rooms?.online ?: "?"} online",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Touch controls", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "On-screen buttons in the game. A controller connected before Start is used " +
                            "instead and hides them. Applies the next time the game starts " +
                            "(in the game: menu, Toggle Controls).",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = state.touchControls, onCheckedChange = vm::setTouchControls)
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Input delay", style = MaterialTheme.typography.titleSmall)
                    Text(
                        BrawlInputDelay.label(state.inputDelay) + ". More delay means fewer rollbacks " +
                            "(less stutter and teleporting) on a slow connection.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = { pickDelay = true }) { Text("Change") }
            }
        }
        item {
            val game = games.firstOrNull { it.path == state.gamePath }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "Brawl ISO: " + (game?.title
                        ?: state.gamePath?.takeIf { it.endsWith(".dol", true) }?.let { "the one from Game setup" }
                        ?: state.gamePath ?: "the one from Game setup"),
                    Modifier.weight(1f).padding(top = 8.dp),
                )
                TextButton(onClick = { pickGame = true }) { Text("Choose") }
            }
            if (state.gameRunning)
                Text("The game is running.", style = MaterialTheme.typography.bodySmall)
            Button(vm::startGame, Modifier.fillMaxWidth().padding(top = 8.dp), enabled = !state.busy) {
                Text(if (state.gameRunning) "Back to the game" else "Start Project+")
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ vm.queue("unranked") }, Modifier.weight(1f)) {
                    Text("Unranked" + (rooms?.let { " (${it.queuedUnranked})" } ?: ""))
                }
                Button({ vm.queue("ranked") }, Modifier.weight(1f)) {
                    Text("Ranked" + (rooms?.let { " (${it.queuedRanked})" } ?: ""))
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ vm.queue("twos") }, Modifier.weight(1f)) { Text("2v2") }
                OutlinedButton({ vm.createRoom(false) }, Modifier.weight(1f)) { Text("Create room") }
                OutlinedButton({ vm.createRoom(true) }, Modifier.weight(1f)) { Text("Private") }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    code, { code = it.uppercase().take(8) },
                    label = { Text("Room or connect code") }, singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button({ vm.joinCode(code) }, enabled = code.isNotBlank(), modifier = Modifier.padding(top = 8.dp)) {
                    Text("Join")
                }
            }
        }
        item {
            HorizontalDivider()
            Text("Public rooms", style = MaterialTheme.typography.titleMedium)
            if (rooms != null && rooms.rooms.isEmpty())
                Text("No public rooms right now.")
        }
        items(rooms?.rooms ?: emptyList(), key = { it.code }) { room -> RoomCard(room, vm) }
        item { TextButton(onClick = vm::logout) { Text("Sign out") } }
    }

    if (pickDelay) {
        AlertDialog(
            onDismissRequest = { pickDelay = false },
            confirmButton = { TextButton({ pickDelay = false }) { Text("Cancel") } },
            title = { Text("Input delay") },
            text = {
                LazyColumn {
                    items(BrawlInputDelay.OPTIONS, key = { it.setting }) { o ->
                        Column(
                            Modifier.fillMaxWidth().clickable { vm.setInputDelay(o.setting); pickDelay = false }
                                .padding(vertical = 10.dp),
                        ) {
                            Text(
                                (if (o.setting == state.inputDelay) "✓ " else "") + o.label,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            if (o.detail.isNotEmpty())
                                Text(o.detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
        )
    }
    if (pickGame) {
        AlertDialog(
            onDismissRequest = { pickGame = false },
            confirmButton = { TextButton({ pickGame = false }) { Text("Cancel") } },
            title = { Text("Choose the Brawl ISO") },
            text = {
                if (games.isEmpty()) {
                    Text("No games found. Open Brawl Online game setup from the main menu first.")
                } else {
                    LazyColumn {
                        items(games, key = { it.path }) { g ->
                            Text(
                                g.title,
                                Modifier.fillMaxWidth().clickable { vm.setGame(g.path); pickGame = false }
                                    .padding(vertical = 12.dp),
                            )
                        }
                    }
                }
            },
        )
    }
}

/** What a match needs, each with a mark: ✓ ready, ! worth a look, ✗ missing, ? not known. */
@Composable
private fun ReadyToPlay(lines: List<BrawlReadiness.Line>?, vm: BrawlOnlineViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text("Ready to play", style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = vm::refreshReadiness) { Text("Check again") }
            }
            if (lines == null) {
                Text("Checking…", style = MaterialTheme.typography.bodySmall)
            } else {
                for (line in lines) {
                    val (mark, color) = when (line.level) {
                        BrawlReadiness.Level.OK -> "✓" to MaterialTheme.colorScheme.primary
                        BrawlReadiness.Level.WARN -> "!" to MaterialTheme.colorScheme.tertiary
                        BrawlReadiness.Level.BAD -> "✗" to MaterialTheme.colorScheme.error
                        BrawlReadiness.Level.UNKNOWN -> "?" to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(mark, color = color, style = MaterialTheme.typography.bodyMedium)
                        Column {
                            Text(line.title, style = MaterialTheme.typography.bodyMedium)
                            Text(line.detail, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoomCard(room: Room, vm: BrawlOnlineViewModel) {
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(room.name ?: "${room.host}'s room", style = MaterialTheme.typography.titleSmall)
                Text(
                    "${room.code} · ${room.mode} · ${room.players}/${room.openSlots}" +
                        if (room.inGame) " · in game" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (room.names.isNotEmpty())
                    Text(room.names.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
            Button({ vm.joinRoom(room.code) }, enabled = room.joinable) { Text("Join") }
        }
    }
}

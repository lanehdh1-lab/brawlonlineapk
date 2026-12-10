// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.livedata.observeAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.onEach
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSetupNative
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.main.ThemeProvider
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme
import org.dolphinemu.dolphinemu.utils.ThemeHelper

/** Sign in, queue, create or join a room; the game itself does the rest (docs/rooms-protocol.md). */
class BrawlOnlineActivity : AppCompatActivity(), ThemeProvider {
    override var themeId: Int = 0
    private var viewModel: BrawlOnlineViewModel? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // The updated app, after an update started from here: straight into the game. Taken first,
        // so a start that fails cannot leave it set and send every later open of the app here again.
        val updated = BrawlUpdater.consumeLaunchAfterUpdate(this)

        val viewModel = ViewModelProvider(this)[BrawlOnlineViewModel::class.java]
        this.viewModel = viewModel

        viewModel.launchGame
            .flowWithLifecycle(lifecycle, Lifecycle.State.STARTED)
            .onEach { path ->
                if (NativeLibrary.IsRunning()) {
                    // The game is still running behind this screen: show it, with the request waiting.
                    startActivity(
                        Intent(this, EmulationActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    )
                } else if (path.isNotEmpty()) {
                    EmulationActivity.launch(this, path, false)
                }
            }
            .launchIn(lifecycleScope)

        if (savedInstanceState == null && (updated || intent.getBooleanExtra(EXTRA_START_GAME, false))) {
            // A fresh process (the updated app) may not have Dolphin's folders ready yet.
            org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner().runWithLifecycle(this) {
                viewModel.skipUpdateCheck = true
                viewModel.startGame()
            }
        }

        setContent {
            DolphinTheme {
                val games = GameFileCacheManager.getGameFiles().observeAsState(emptyArray()).value
                    .map { GameChoice(it.getTitle(), it.getPath()) }
                BrawlOnlineScreen(
                    state = viewModel.state.collectAsState().value,
                    games = games,
                    onBack = { finish() },
                    vm = viewModel,
                )
            }
        }
    }

    override fun setTheme(themeId: Int) {
        super.setTheme(themeId)
        this.themeId = themeId
    }

    override fun onResume() {
        ThemeHelper.setCorrectTheme(this)
        super.onResume()
        keepGameAlive()
        // The "Ready to play" checklist: a controller or the network may have changed meanwhile.
        viewModel?.refreshReadiness()
    }

    /**
     * Opening this screen over a running game pauses it (Dolphin pauses without its surface), and
     * the server takes a game that stops beating for 30 s as gone: the room or the connection
     * went with it (2026-12-09 report). While this screen is in front, the paused game counts as
     * running, on its menus and in rooms only (a match or a search waits on this player for real),
     * for at most KEEP_ALIVE_MAX_MS.
     */
    private fun keepGameAlive() {
        val store = BrawlOnlineStore(this)
        lifecycleScope.launch {
            val until = System.currentTimeMillis() + KEEP_ALIVE_MAX_MS
            while (isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                System.currentTimeMillis() < until
            ) {
                val screen = withContext(Dispatchers.IO) { store.readGameStatus()?.screen }
                if (NativeLibrary.IsRunning() && screen != "match" && screen != "searching")
                    runCatching { BrawlSetupNative.keepAlive() }
                delay(1000)
            }
        }
    }

    companion object {
        private const val KEEP_ALIVE_MAX_MS = 5 * 60 * 1000L
        const val EXTRA_START_GAME = "start_game"

        @JvmStatic
        fun launch(context: Context) {
            context.startActivity(Intent(context, BrawlOnlineActivity::class.java))
        }
    }
}

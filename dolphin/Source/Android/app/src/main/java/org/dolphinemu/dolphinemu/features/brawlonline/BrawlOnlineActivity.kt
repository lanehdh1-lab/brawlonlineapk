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
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.activities.EmulationActivity
import org.dolphinemu.dolphinemu.services.GameFileCacheManager
import org.dolphinemu.dolphinemu.ui.main.ThemeProvider
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme
import org.dolphinemu.dolphinemu.utils.ThemeHelper

/** Sign in, queue, create or join a room; the game itself does the rest (docs/rooms-protocol.md). */
class BrawlOnlineActivity : AppCompatActivity(), ThemeProvider {
    override var themeId: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val viewModel = ViewModelProvider(this)[BrawlOnlineViewModel::class.java]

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
                    BrawlBootAssist.start(lifecycleScope, BrawlOnlineStore(this))
                }
            }
            .launchIn(lifecycleScope)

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
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) {
            context.startActivity(Intent(context, BrawlOnlineActivity::class.java))
        }
    }
}

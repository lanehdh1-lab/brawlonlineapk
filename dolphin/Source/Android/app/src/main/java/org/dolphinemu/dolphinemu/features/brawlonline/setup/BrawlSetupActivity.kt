// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.ViewModelProvider
import org.dolphinemu.dolphinemu.ui.main.ThemeProvider
import org.dolphinemu.dolphinemu.ui.theme.DolphinTheme
import org.dolphinemu.dolphinemu.utils.ThemeHelper

/** First-run game setup: Project+'s files (with the online plugin) and the Brawl ISO. */
class BrawlSetupActivity : AppCompatActivity(), ThemeProvider {
    override var themeId: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.setTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val viewModel = ViewModelProvider(this)[BrawlSetupViewModel::class.java]

        setContent {
            DolphinTheme {
                val state = viewModel.state.collectAsState().value

                // The screen stays on while a download runs, so the phone does not sleep mid-way.
                LaunchedEffect(state.running != null) {
                    if (state.running != null)
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }

                val pickDisc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        viewModel.discPicked(uri.toString())
                    }
                }

                val saveReport = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("text/plain")
                ) { uri -> if (uri != null) viewModel.saveReport(uri) }

                BrawlSetupScreen(
                    state = state,
                    onBack = { finish() },
                    onInstall = viewModel::installAll,
                    onInstallPlugin = viewModel::installPlugin,
                    onCancel = viewModel::cancel,
                    onPickDisc = { pickDisc.launch(arrayOf("*/*")) },
                    onSaveReport = { saveReport.launch("brawl-online-report.txt") },
                    onPhoneGraphics = { viewModel.usePhoneGraphics() },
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
        ViewModelProvider(this)[BrawlSetupViewModel::class.java].refresh()
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) {
            context.startActivity(Intent(context, BrawlSetupActivity::class.java))
        }
    }
}

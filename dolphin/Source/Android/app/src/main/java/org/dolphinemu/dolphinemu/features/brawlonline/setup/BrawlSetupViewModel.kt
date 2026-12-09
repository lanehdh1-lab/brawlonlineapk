// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline.setup

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dolphinemu.dolphinemu.features.brawlonline.BrawlOnlineStore
import org.dolphinemu.dolphinemu.services.GameFileCacheManager

data class SetupUiState(
    val status: SetupStatus = SetupStatus(),
    /** "files" or "plugin" while a step runs. */
    val running: String? = null,
    val progress: SetupProgress? = null,
    val error: String? = null,
    val notice: String? = null,
    val discMessage: String? = null,
    val discGood: Boolean = false,
)

class BrawlSetupViewModel(app: Application) : AndroidViewModel(app) {
    private val installer = BrawlSetupInstaller(app)
    private val store = BrawlOnlineStore(app)

    private val _state = MutableStateFlow(SetupUiState())
    val state = _state.asStateFlow()

    @Volatile
    private var cancelRequested = false
    private var job: Job? = null

    init {
        // The emulator's log is the way to see why a game does not start.
        runCatching { BrawlDiagnostics.enableLogging() }
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val status = withContext(Dispatchers.IO) { runCatching { installer.status() }.getOrNull() }
            if (status != null)
                _state.value = _state.value.copy(status = status)
        }
    }

    /** Steps A and B: Project+'s files, then the plugin on the card. */
    fun installAll() = run("files") {
        if (!installer.status().filesInstalled)
            installer.installFiles({ cancelRequested }) { p -> _state.value = _state.value.copy(progress = p) }
        _state.value = _state.value.copy(running = "plugin", progress = null)
        installer.installPlugin()
        "Project+ and the game plugin are installed."
    }

    /** Step B alone (for a new plugin in an updated app). */
    fun installPlugin() = run("plugin") {
        installer.installPlugin()
        "The game plugin is installed."
    }

    fun cancel() {
        cancelRequested = true
    }

    /** Step C: a disc the person picked (a content URI), checked and made the default disc. */
    fun discPicked(path: String) {
        viewModelScope.launch {
            _state.value = _state.value.copy(discMessage = "Checking the disc…", discGood = false, error = null)
            val check = withContext(Dispatchers.IO) { runCatching { installer.checkDisc(path) }.getOrNull() }
            if (check == null || !check.ok) {
                _state.value = _state.value.copy(
                    discMessage = check?.message ?: "Could not read this file.",
                    discGood = false,
                )
                return@launch
            }
            withContext(Dispatchers.IO) { installer.useDisc(path) }
            _state.value = _state.value.copy(discMessage = check.message, discGood = true)
            finish()
        }
    }

    /** Writes the diagnostic report (setup state and the emulator's log) to the file the person chose. */
    fun saveReport(uri: android.net.Uri) {
        viewModelScope.launch {
            val message = withContext(Dispatchers.IO) {
                try {
                    val text = BrawlDiagnostics.report(getApplication(), installer)
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")!!.use {
                        it.write(text.toByteArray(Charsets.UTF_8))
                    }
                    "Report saved. Send that file."
                } catch (e: Exception) {
                    "Could not save the report: ${e.message}"
                }
            }
            _state.value = _state.value.copy(notice = message)
        }
    }

    fun dismissMessages() {
        _state.value = _state.value.copy(error = null, notice = null)
    }

    private fun run(step: String, block: () -> String) {
        if (job?.isActive == true)
            return
        cancelRequested = false
        _state.value = _state.value.copy(running = step, progress = null, error = null, notice = null)
        job = viewModelScope.launch {
            try {
                val message = withContext(Dispatchers.IO) { block() }
                _state.value = _state.value.copy(notice = message)
                finish()
            } catch (_: SetupCancelled) {
                _state.value = _state.value.copy(notice = "Cancelled.")
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.message ?: e.javaClass.simpleName)
            } finally {
                _state.value = _state.value.copy(running = null, progress = null)
                refresh()
            }
        }
    }

    /** When the launcher file is there, it is the game the Brawl Online screen starts. */
    private suspend fun finish() {
        val launcher = withContext(Dispatchers.IO) { runCatching { installer.status().launcherPath }.getOrNull() }
        if (launcher != null) {
            if (store.gamePath == null)
                store.gamePath = launcher
            GameFileCacheManager.startRescan()
        }
        refresh()
    }
}

// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSave
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class OnlineUiState(
    val busy: Boolean = false,
    val account: Account? = null,
    val rooms: RoomList? = null,
    val error: String? = null,
    val notice: String? = null,
    val gamePath: String? = null,
    val gameRunning: Boolean = false,
)

class BrawlOnlineViewModel(app: Application) : AndroidViewModel(app) {
    private val api = BrawlOnlineApi()
    private val store = BrawlOnlineStore(app)

    private val _state = MutableStateFlow(OnlineUiState(gamePath = store.gamePath))
    val state = _state.asStateFlow()

    /** The activity starts the emulator (it needs an Activity) with this game file. */
    private val _launchGame = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val launchGame: SharedFlow<String> = _launchGame.asSharedFlow()

    private var poller: Job? = null

    init {
        // The emulator's log (saved from Game setup) is how a game that does not start is looked into.
        runCatching { org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlDiagnostics.enableLogging() }
        store.sessionToken?.let { restore(it) }
        refreshPlugin()
    }

    /**
     * An app update brings a newer game plugin: put it on the SD card now, without a screen to
     * open (Game setup does the same by hand). Not while the game runs: it has the card open.
     */
    private fun refreshPlugin() = viewModelScope.launch(Dispatchers.IO) {
        runCatching {
            val installer = org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSetupInstaller(getApplication())
            val status = installer.status()
            if (status.filesInstalled && status.pluginAvailable && !status.pluginInstalled && !store.isGameRunning() &&
                !org.dolphinemu.dolphinemu.NativeLibrary.IsRunning())
                installer.installPlugin()
        }
    }

    private fun restore(token: String) = launchIo {
        val account = api.me(token)
        publishLogin(account)
    }

    fun login(email: String, password: String) =
        launchIo { startSession(api.login(email.trim(), password)) }

    fun signUp(email: String, password: String, displayName: String) =
        launchIo { startSession(api.signUp(email.trim(), password, displayName.trim())) }

    /** The first sign-in of an account picks its connect code's letters (2-4). */
    fun chooseConnectCode(codeStart: String) = launchIo {
        val token = requireToken()
        publishLogin(api.initNetplay(token, codeStart.trim().uppercase()))
    }

    fun resendVerification() = launchIo {
        api.resendVerification(requireToken())
        _state.value = _state.value.copy(notice = "Verification email sent.")
    }

    fun logout() {
        val token = store.sessionToken
        poller?.cancel()
        store.clearLogin()
        _state.value = OnlineUiState(gamePath = store.gamePath)
        if (token != null)
            viewModelScope.launch(Dispatchers.IO) { runCatching { api.logout(token) } }
    }

    fun refreshRooms() = viewModelScope.launch {
        val token = store.sessionToken ?: return@launch
        try {
            val list = withContext(Dispatchers.IO) { api.rooms(token) }
            _state.value = _state.value.copy(
                rooms = list,
                gameRunning = withContext(Dispatchers.IO) { store.isGameRunning() },
            )
        } catch (e: ApiException) {
            if (e.code == "unauthorized")
                logout()
        }
    }

    fun setGame(path: String) {
        store.gamePath = path
        _state.value = _state.value.copy(gamePath = path)
    }

    fun queue(kind: String) = handOff(HandOff.Queue(kind))
    fun createRoom(isPrivate: Boolean) = handOff(HandOff.Create(isPrivate))

    /** A room code (4 letters) or a connect code (`ABCD#123`, a Direct invite). */
    fun joinCode(input: String) {
        val code = input.trim().uppercase()
        when {
            ROOM_CODE.matches(code) -> handOff(HandOff.JoinRoom(code))
            CONNECT_CODE.matches(code) -> handOff(HandOff.Direct(code))
            else -> _state.value = _state.value.copy(error = "Enter a room code (KFQB) or a connect code (ABCD#123).")
        }
    }

    fun joinRoom(code: String) = handOff(HandOff.JoinRoom(code))

    fun dismissMessages() {
        _state.value = _state.value.copy(error = null, notice = null)
    }

    /**
     * Writes the request where Dolphin reads it. A running game takes it at once; otherwise the
     * game is started and reads it when it reaches the menus.
     */
    private fun handOff(request: HandOff) = launchIo {
        val running = store.isGameRunning()
        val game = store.gamePath
        if (!running && game == null)
            throw ApiException("no_game", "Choose the Brawl game file first.")
        val status = store.readGameStatus()
        if (running && status?.busy == true)
            throw ApiException("busy", "The game is busy (a match or a search). Go back to its menus first.")
        store.writeHandOff(request)
        if (!running)
            runCatching { BrawlControls.apply() }
        if (!running)
            runCatching { BrawlSave.ensure(java.io.File(DirectoryInitialization.getUserDirectory())) }
        // The activity opens the game: a running one is brought to the front, else it is started.
        _launchGame.tryEmit(game ?: "")
        if (running)
            _state.value = _state.value.copy(notice = "Sent to the game.")
    }

    private fun startSession(login: Login) {
        store.sessionToken = login.sessionToken
        publishLogin(login.account)
    }

    private fun publishLogin(account: Account) {
        account.userJson?.let { store.writeUserJson(it) }
        _state.value = _state.value.copy(account = account)
        if (account.userJson != null)
            startPolling()
    }

    private fun startPolling() {
        poller?.cancel()
        poller = viewModelScope.launch {
            while (isActive) {
                refreshRooms().join()
                delay(POLL_MS)
            }
        }
    }

    private fun requireToken() = store.sessionToken ?: throw ApiException("unauthorized", "Sign in first.")

    private fun launchIo(block: () -> Unit) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true, error = null, notice = null)
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: ApiException) {
                _state.value = _state.value.copy(error = e.message)
                if (e.code == "unauthorized" && store.sessionToken != null)
                    logout()
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.message ?: e.javaClass.simpleName)
            } finally {
                _state.value = _state.value.copy(busy = false)
            }
        }
    }

    companion object {
        private const val POLL_MS = 5000L
        private val ROOM_CODE = Regex("^[BCDFGHJKLMNPQRSTVWXZ]{4}$")
        private val CONNECT_CODE = Regex("^[A-Z]{2,4}#[1-9][0-9]{0,3}$")
    }
}

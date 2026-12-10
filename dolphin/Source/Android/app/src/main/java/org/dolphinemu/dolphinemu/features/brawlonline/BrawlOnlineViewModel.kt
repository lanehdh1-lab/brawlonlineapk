// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.brawlonline

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlSave
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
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
    val touchControls: Boolean = true,
    val inputDelay: Int = BrawlInputDelay.NORMAL,
    /** The "Ready to play" checklist; null until the first check finishes. */
    val readiness: List<BrawlReadiness.Line>? = null,
)

class BrawlOnlineViewModel(app: Application) : AndroidViewModel(app) {
    private val api = BrawlOnlineApi()
    private val store = BrawlOnlineStore(app)

    private val _state = MutableStateFlow(OnlineUiState(gamePath = store.gamePath, touchControls = store.touchControls, inputDelay = store.inputDelay))
    val state = _state.asStateFlow()

    /** The activity starts the emulator (it needs an Activity) with this game file. */
    private val _launchGame = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val launchGame: SharedFlow<String> = _launchGame.asSharedFlow()

    private var poller: Job? = null

    init {
        // The emulator's log (saved from Game setup) is how a game that does not start is looked into.
        // Only once Dolphin's folders and config are set up: right after an install or update the app
        // copies its Sys folder first, and a config write before that ends (NativeConfig with no
        // config loaded yet) crashed the app at every start (null pointer in NativeConfig.setBoolean).
        org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner().runWithoutLifecycle {
            runCatching { org.dolphinemu.dolphinemu.features.brawlonline.setup.BrawlDiagnostics.enableLogging() }
        }
        store.sessionToken?.let { restore(it) }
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
        _state.value = OnlineUiState(gamePath = store.gamePath, touchControls = store.touchControls, inputDelay = store.inputDelay)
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

    /** The on-screen controls on or off; the game takes it at its next start (its own menu has Toggle Controls). */
    private var readinessJob: Job? = null

    /** The checklist, again (the screen opening or coming back: a controller may have connected). */
    fun refreshReadiness() {
        if (readinessJob?.isActive == true) return
        val app = getApplication<Application>()
        org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner().runWithoutLifecycle {
            readinessJob = viewModelScope.launch {
                val lines = withContext(Dispatchers.IO) { BrawlReadiness.check(app) }
                _state.value = _state.value.copy(readiness = lines)
            }
        }
    }

    /** Saved for the next start of the game; a running game takes it from its next frame. */
    fun setInputDelay(setting: Int) {
        store.inputDelay = setting
        _state.value = _state.value.copy(inputDelay = setting)
        viewModelScope.launch(Dispatchers.IO) {
            if (store.isGameRunning())
                runCatching { store.writeInputDelayRequest(setting) }
        }
    }

    fun setTouchControls(enabled: Boolean) {
        store.touchControls = enabled
        _state.value = _state.value.copy(touchControls = enabled)
        viewModelScope.launch(Dispatchers.IO) {
            if (!store.isGameRunning())
                runCatching { BrawlControls.apply(enabled) }
        }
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
        val status = store.readGameStatus()
        if (running && status?.busy == true)
            throw ApiException("busy", "The game is busy (a match or a search). Go back to its menus first.")
        // Checked before the request is written, so a game that cannot start leaves none behind.
        if (!running && updateFirst()) return@launchIo
        val boot = if (running) "" else prepareLaunch() ?: return@launchIo
        store.writeHandOff(request)
        // The activity opens the game: a running one is brought to the front, else it is started.
        _launchGame.tryEmit(boot)
        _state.value = _state.value.copy(
            notice = if (running) "Sent to the game." else "Starting Project+. The room opens when the game reaches its menus.",
        )
    }

    /** Starts Project+ with no request: the game's own menus. */
    fun startGame() = launchIo {
        if (store.isGameRunning() || org.dolphinemu.dolphinemu.NativeLibrary.IsRunning()) {
            _launchGame.tryEmit("")
            return@launchIo
        }
        if (!skipUpdateCheck && updateFirst()) return@launchIo
        skipUpdateCheck = false
        val boot = prepareLaunch() ?: return@launchIo
        _launchGame.tryEmit(boot)
    }

    /** Set by the updated app's automatic start: the check already ran before the update. */
    var skipUpdateCheck = false

    /**
     * Before Brawl Online starts: when the desktop is on a newer Brawl Online than this app (the
     * servers turn away older clients), install the matching APK first. True when an update is
     * being installed: the game starts from the updated app instead.
     */
    private fun updateFirst(): Boolean {
        val app = getApplication<Application>()
        when (val check = BrawlUpdater.check()) {
            is BrawlUpdater.Check.Ready -> {
                if (!BrawlUpdater.canInstall(app)) {
                    _state.value = _state.value.copy(
                        error = "Brawl Online ${check.desktop} is out. Allow this app to install updates " +
                            "(Android's setting just opened: turn on \"Allow from this source\"), then tap Start again.",
                    )
                    return true
                }
                _state.value = _state.value.copy(notice = "Updating to Brawl Online ${check.desktop}: downloading…")
                val apk = BrawlUpdater.download(app, check.apkUrl) { pct ->
                    _state.value = _state.value.copy(notice = "Updating to Brawl Online ${check.desktop}: downloading $pct%")
                }
                try {
                    BrawlUpdater.verify(app, apk, check.desktop)
                } catch (e: BrawlUpdater.UpdateFailed) {
                    apk.delete()
                    throw e
                }
                BrawlUpdater.install(app, apk, check.desktop)
                _state.value = _state.value.copy(
                    notice = "Confirm the update. Brawl Online ${check.desktop} then opens and starts the game " +
                        "(if it doesn't, open the app once and it goes straight in).",
                )
                return true
            }
            is BrawlUpdater.Check.Building -> _state.value = _state.value.copy(
                notice = "Desktop is on Brawl Online ${check.desktop}; the phone update for it is being built " +
                    "(usually within the hour). Until then the servers may ask you to update.",
            )
            else -> Unit
        }
        return false
    }

    /** The file to boot, or null (with the reason shown) when the game setup is not finished. */
    private fun prepareLaunch(): String? = try {
        BrawlLaunch.prepare(getApplication(), store)
    } catch (e: BrawlLaunch.NotReady) {
        _state.value = _state.value.copy(error = e.message)
        null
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

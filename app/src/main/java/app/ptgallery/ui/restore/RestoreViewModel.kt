package app.ptgallery.ui.restore

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.ptgallery.common.telegram.TelegramAuthState
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.crypto.RecoverySecret
import app.ptgallery.data.db.BackupAlbumSummary
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.db.RemoteTaskEntity
import app.ptgallery.data.db.RemoteTaskKind
import app.ptgallery.data.db.RestoredPersonEntity
import app.ptgallery.sync.ConnectionNeed
import app.ptgallery.sync.RemoteTaskStarter
import app.ptgallery.sync.SyncEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class RestoreUiState(
    val loading: Boolean = true,
    val signedIn: Boolean = false,
    val items: List<BackupItem> = emptyList(),
    val albums: List<BackupAlbumSummary> = emptyList(),
    /** Person name to the ids of their backed-up photos, from the loaded index. */
    val people: Map<String, Set<String>> = emptyMap(),
    val sync: RemoteTaskEntity? = null,
    /** A sync waiting for the user to agree to use this connection. */
    val confirmSync: ConnectionNeed? = null,
    val browser: BrowserUiState = BrowserUiState(),
)

@HiltViewModel
class RestoreViewModel @Inject constructor(
    saved: SavedStateHandle,
    services: BrowserServices,
    source: BackupItemSource,
    database: PtgDatabase,
    private val starter: RemoteTaskStarter,
    private val syncEngine: SyncEngine,
    gateway: TelegramGateway,
) : BackupBrowserViewModel(saved, services) {

    /** Held in memory only, so a secret never reaches saved instance state. */
    private data class PendingSync(val need: ConnectionNeed, val resume: Boolean, val secret: RecoverySecret?)

    private val pendingSync = MutableStateFlow<PendingSync?>(null)

    private val items = source.observe(database.backup().observeComplete())
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    private data class Library(
        val items: List<BackupItem>,
        val albums: List<BackupAlbumSummary>,
        val people: List<RestoredPersonEntity>,
    )

    private val library = combine(
        items, database.backupAlbums().observeSummaries(), database.restoredPeople().observe(),
    ) { list, albums, people -> Library(list, albums, people) }

    private data class Session(val signedIn: Boolean, val sync: RemoteTaskEntity?, val confirm: ConnectionNeed?)

    private val session = combine(
        gateway.authState, services.settings.settings, syncEngine.observe(), pendingSync,
    ) { auth, current, task, waiting ->
        val signedIn = auth is TelegramAuthState.Authorized ||
            (auth == TelegramAuthState.Initializing && current.telegramWasAuthorized)
        Session(signedIn, task, waiting?.need)
    }

    val state: StateFlow<RestoreUiState> = combine(
        library, session, browserState(items.map { list -> list.mapTo(HashSet()) { it.objectId } }),
    ) { data, current, browser ->
        RestoreUiState(
            loading = false,
            signedIn = current.signedIn,
            items = data.items,
            albums = data.albums,
            people = data.people.groupBy({ it.name }, { it.objectId }).mapValues { it.value.toSet() },
            sync = current.sync,
            confirmSync = current.confirm,
            browser = browser,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RestoreUiState())

    /** "Load from Telegram". */
    fun load(secretText: String) = startSync(resume = false, recoverySecretOf(secretText))

    /** A passphrase or recovery key for a run that asked for one; its connection stays agreed. */
    fun unlock(secretText: String) {
        viewModelScope.launch {
            starter.launch(RemoteTaskKind.SYNC, true, recoverySecretOf(secretText), allowedOnce())
        }
    }

    fun resumeSync() = startSync(resume = true, secret = null)

    fun useThisConnection() {
        viewModelScope.launch { starter.launch(RemoteTaskKind.SYNC, true, null, allowOnce = true) }
    }

    fun cancelSync() {
        viewModelScope.launch { starter.cancel(RemoteTaskKind.SYNC) }
    }

    private suspend fun allowedOnce() = syncEngine.current()?.allowOnce == true

    private fun startSync(resume: Boolean, secret: RecoverySecret?) {
        viewModelScope.launch {
            val need = starter.connectionNeed()
            if (need == ConnectionNeed.NONE) {
                starter.launch(RemoteTaskKind.SYNC, resume, secret, allowOnce = false)
            } else {
                pendingSync.value = PendingSync(need, resume, secret)
            }
        }
    }

    fun confirmSync() {
        val waiting = pendingSync.value ?: return
        pendingSync.value = null
        viewModelScope.launch {
            starter.launch(RemoteTaskKind.SYNC, waiting.resume, waiting.secret, waiting.need == ConnectionNeed.OVERRIDE)
        }
    }

    fun dismissSync() {
        pendingSync.value = null
    }
}

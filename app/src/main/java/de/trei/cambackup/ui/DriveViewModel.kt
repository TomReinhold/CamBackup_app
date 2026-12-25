package de.trei.cambackup.ui

import android.app.Application
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.trei.cambackup.R
import de.trei.cambackup.cloud.CloudAccount
import de.trei.cambackup.cloud.CloudAccountStore
import de.trei.cambackup.cloud.CloudItem
import de.trei.cambackup.cloud.CloudOAuthCredentials
import de.trei.cambackup.cloud.CloudOAuthManager
import de.trei.cambackup.cloud.CloudProviderType
import de.trei.cambackup.cloud.CloudStorageFactory
import de.trei.cambackup.cloud.CloudStorageNode
import de.trei.cambackup.cloud.WebDavClient
import de.trei.cambackup.storage.BackupFolder
import de.trei.cambackup.storage.DetectResult
import de.trei.cambackup.storage.DeviceRecord
import de.trei.cambackup.storage.DeviceRegistry
import de.trei.cambackup.storage.DeviceRelation
import de.trei.cambackup.storage.DriveDetector
import de.trei.cambackup.storage.DriveInfo
import de.trei.cambackup.storage.DriveRepository
import de.trei.cambackup.storage.DriveStatus
import de.trei.cambackup.storage.FolderCheck
import de.trei.cambackup.storage.LocalIdentityStore
import de.trei.cambackup.storage.RemovableVolume
import de.trei.cambackup.storage.SafStorageNode
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.storage.sanitizeFolderName
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.L10n
import de.trei.cambackup.util.toMsg
import de.trei.cambackup.settings.SettingsRepository
import de.trei.cambackup.cloud.CloudNetworkGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface DriveState {
    data object Loading : DriveState
    /**
     * Kein erreichbarer Backup-Ordner. [hadFolder]: es gab schon einmal einen (Medium nicht eingesteckt).
     * [newVolume]: ein eingestecktes, noch unbekanntes Medium – dort kann die Auswahl direkt starten.
     */
    data class NoFolder(val hadFolder: Boolean, val newVolume: RemovableVolume?) : DriveState
    data class Ready(val info: DriveInfo, val record: DeviceRecord) : DriveState
    data class Error(val message: String) : DriveState
}

/** Rückfragen nach der Auswahl eines Ordners (USB/SD oder Cloud). */
sealed interface PickDialog {
    data object Checking : PickDialog
    data class Rejected(val title: String, val message: String) : PickDialog
    /** Gleiches Modell, aber keine passende Kennung: nur verwenden, wenn es wirklich dieses Smartphone ist. */
    data class ConfirmSameModel(val folder: BackupFolder) : PickDialog
    /** Im gewählten Ordner liegt der Backup-Ordner dieses Smartphones. */
    data class FoundInside(val folder: BackupFolder, val parentName: String) : PickDialog
    /** Noch kein Backup-Ordner: hier einrichten oder Unterordner anlegen. */
    data class Setup(
        val dir: StorageNode,
        val isEmpty: Boolean,
        val otherDevices: List<BackupFolder>,
        val existingNames: Set<String>,
        val suggestion: String,
    ) : PickDialog
}

/** Zustand des integrierten Cloud-Browsers / Login-Flows (Keepass-Stil). */
sealed interface CloudFlowState {
    /** Anbieterauswahl (USB/SAF + Google Drive, OneDrive, Dropbox, WebDAV + verbundene Konten). */
    data object SourcePicker : CloudFlowState
    /** Login / Konfiguration für einen Cloud-Anbieter. */
    data class Connect(
        val provider: CloudProviderType,
        val busy: Boolean = false,
        val error: String? = null,
    ) : CloudFlowState
    /** Ordner-Browser innerhalb eines verbundenen Cloud-Kontos. */
    data class Browser(
        val account: CloudAccount,
        val stack: List<CloudItem>,
        val items: List<CloudItem>,
        val loading: Boolean,
        val error: String? = null,
    ) : CloudFlowState {
        val current: CloudItem get() = stack.last()
    }
}

class DriveViewModel(app: Application) : AndroidViewModel(app) {

    private val drives = DriveRepository(app)
    private val identities = LocalIdentityStore(app)
    private val detector = DriveDetector(app)
    private val registry = DeviceRegistry(app, DeviceRegistry.appVersion(app))
    private val cloudStore = CloudAccountStore.get(app)
    private val settingsRepo = SettingsRepository(app)

    val cloudStorageEnabled: StateFlow<Boolean> = settingsRepo.settings
        .map { it.cloudStorageEnabled }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, CloudNetworkGate.isEnabled(app))

    private val _state = MutableStateFlow<DriveState>(DriveState.Loading)
    val state: StateFlow<DriveState> = _state.asStateFlow()

    private val _pick = MutableStateFlow<PickDialog?>(null)
    val pick: StateFlow<PickDialog?> = _pick.asStateFlow()

    private val _cloudFlow = MutableStateFlow<CloudFlowState?>(null)
    val cloudFlow: StateFlow<CloudFlowState?> = _cloudFlow.asStateFlow()

    val cloudAccounts: StateFlow<List<CloudAccount>> = cloudStore.accounts

    /** Hinweis, wenn der Backup-Ordner automatisch gefunden wurde. */
    private val _autoFound = MutableStateFlow<String?>(null)
    val autoFound: StateFlow<String?> = _autoFound.asStateFlow()

    /** Zuletzt gewählter (noch nicht übernommener) SAF-Ordner – wird bei Abbruch wieder freigegeben. */
    private var pendingTree: Uri? = null

    private var refreshJob: Job? = null
    private var cloudJob: Job? = null

    init {
        viewModelScope.launch {
            cloudStorageEnabled.collect { enabled ->
                CloudNetworkGate.setEnabled(enabled)
                if (!enabled && _cloudFlow.value != null) {
                    closeCloudFlow()
                }
            }
        }
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _state.value = try {
                when (val r = detector.detect()) {
                    is DetectResult.Active -> ready(r.folder)
                    is DetectResult.Activated -> {
                        _autoFound.value = L10n.str(R.string.auto_found, r.folder.record.displayName, r.volumeLabel)
                        ready(r.folder)
                    }
                    is DetectResult.NotFound -> DriveState.NoFolder(hadFolder = drives.activeFolder != null, newVolume = r.newVolume)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DriveState.Error(e.toMsg().ui)
            }
            DriveStatus.set(_state.value is DriveState.Ready)
        }
    }

    fun dismissAutoFound() {
        _autoFound.value = null
    }

    private suspend fun ready(folder: BackupFolder): DriveState.Ready =
        withContext(Dispatchers.IO) { DriveState.Ready(drives.info(folder.dir.uri), folder.record) }

    // ─── Keepass-artiger Cloud- & Speicher-Picker ─────────────────────────────

    fun openStoragePicker() {
        _cloudFlow.value = CloudFlowState.SourcePicker
    }

    fun closeCloudFlow() {
        cloudJob?.cancel()
        CloudOAuthManager.cancelPendingAuth()
        _cloudFlow.value = null
    }

    fun openConnectProvider(provider: CloudProviderType) {
        _cloudFlow.value = CloudFlowState.Connect(provider)
    }

    fun effectiveOAuthClientId(provider: CloudProviderType): String = cloudStore.effectiveClientId(provider)

    fun effectiveGDriveSecret(): String = cloudStore.effectiveGDriveClientSecret()

    fun saveOAuthClientId(provider: CloudProviderType, clientId: String, gdriveSecret: String = "") {
        val current = cloudStore.oauthCredentials()
        val updated = when (provider) {
            CloudProviderType.GOOGLE_DRIVE -> current.copy(
                gdriveClientId = clientId.trim(),
                gdriveClientSecret = gdriveSecret.trim(),
            )
            CloudProviderType.ONEDRIVE -> current.copy(onedriveClientId = clientId.trim())
            CloudProviderType.DROPBOX -> current.copy(dropboxClientId = clientId.trim())
            CloudProviderType.WEBDAV -> current
        }
        cloudStore.saveOAuthCredentials(updated)
    }

    /** Startet OAuth 2.0 PKCE im Browser und öffnet danach direkt den Cloud-Ordner-Browser. */
    fun signInOAuth(provider: CloudProviderType, clientId: String, clientSecret: String = "") {
        cloudJob?.cancel()
        saveOAuthClientId(provider, clientId, clientSecret)
        _cloudFlow.value = CloudFlowState.Connect(provider, busy = true, error = null)
        cloudJob = viewModelScope.launch {
            try {
                val account = CloudOAuthManager.signIn(getApplication(), provider, clientId, clientSecret)
                openCloudBrowser(account)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cloudFlow.value = CloudFlowState.Connect(provider, busy = false, error = e.toMsg().ui)
            }
        }
    }

    /** Testet eine WebDAV-Verbindung (Nextcloud/ownCloud/MagentaCLOUD/NAS), speichert sie verschlüsselt und öffnet den Browser. */
    fun connectWebDav(displayName: String, url: String, username: String, password: String) {
        cloudJob?.cancel()
        _cloudFlow.value = CloudFlowState.Connect(CloudProviderType.WEBDAV, busy = true, error = null)
        cloudJob = viewModelScope.launch {
            try {
                val normalized = WebDavClient.normalizeBaseUrl(url).toString().trimEnd('/')
                val label = username.trim().ifBlank { Uri.parse(normalized).host.orEmpty() }
                val cleanName = displayName.trim().ifBlank { "WebDAV" }
                val existing = cloudStore.list().firstOrNull {
                    it.provider == CloudProviderType.WEBDAV &&
                        it.webDavUrl.equals(normalized, ignoreCase = true) &&
                        it.webDavUsername == username.trim()
                }
                val candidate = (existing ?: CloudAccount(
                    provider = CloudProviderType.WEBDAV,
                    displayName = cleanName,
                    accountLabel = label,
                )).copy(
                    displayName = cleanName,
                    accountLabel = label,
                    webDavUrl = normalized,
                    webDavUsername = username.trim(),
                    webDavPassword = password,
                )
                withContext(Dispatchers.IO) {
                    WebDavClient(getApplication(), candidate).testConnection()
                }
                cloudStore.upsert(candidate)
                openCloudBrowser(candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cloudFlow.value = CloudFlowState.Connect(CloudProviderType.WEBDAV, busy = false, error = e.toMsg().ui)
            }
        }
    }

    fun removeCloudAccount(accountId: String) {
        cloudStore.remove(accountId)
        drives.clearActiveIfAccount(accountId)
        refresh()
    }

    /** Öffnet den Ordner-Browser im Stammverzeichnis des gewählten Cloud-Kontos. */
    fun openCloudBrowser(account: CloudAccount) {
        val client = CloudStorageFactory.clientFor(getApplication(), account)
        val root = client.rootItem()
        loadCloudFolder(account, listOf(root))
    }

    fun enterCloudFolder(folder: CloudItem) {
        val current = _cloudFlow.value as? CloudFlowState.Browser ?: return
        if (!folder.isDirectory) return
        loadCloudFolder(current.account, current.stack + folder)
    }

    fun navigateCloudUp() {
        val current = _cloudFlow.value as? CloudFlowState.Browser ?: return
        if (current.stack.size <= 1) return
        loadCloudFolder(current.account, current.stack.dropLast(1))
    }

    fun createCloudSubfolder(name: String) {
        val current = _cloudFlow.value as? CloudFlowState.Browser ?: return
        val clean = sanitizeFolderName(name)
        if (clean.isBlank()) return
        cloudJob?.cancel()
        _cloudFlow.value = current.copy(loading = true, error = null)
        cloudJob = viewModelScope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    val client = CloudStorageFactory.clientFor(getApplication(), current.account)
                    client.createDirectory(current.current.id, current.current.displayPath, clean)
                }
                loadCloudFolder(current.account, current.stack + created)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cloudFlow.value = current.copy(loading = false, error = e.toMsg().ui)
            }
        }
    }

    private fun loadCloudFolder(account: CloudAccount, stack: List<CloudItem>) {
        cloudJob?.cancel()
        _cloudFlow.value = CloudFlowState.Browser(account, stack, emptyList(), loading = true, error = null)
        cloudJob = viewModelScope.launch {
            try {
                val target = stack.last()
                val items = withContext(Dispatchers.IO) {
                    val client = CloudStorageFactory.clientFor(getApplication(), account)
                    client.listChildren(target.id, target.displayPath)
                }
                _cloudFlow.value = CloudFlowState.Browser(account, stack, items, loading = false, error = null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _cloudFlow.value = CloudFlowState.Browser(account, stack, emptyList(), loading = false, error = e.toMsg().ui)
            }
        }
    }

    /** Wählt den aktuell im Cloud-Browser geöffneten Ordner als Backup-Ziel aus. */
    fun selectCurrentCloudFolder() {
        val browser = _cloudFlow.value as? CloudFlowState.Browser ?: return
        val account = browser.account
        val folderItem = browser.current
        _cloudFlow.value = null
        viewModelScope.launch {
            _pick.value = PickDialog.Checking
            _pick.value = try {
                val client = CloudStorageFactory.clientFor(getApplication(), account)
                val node = CloudStorageNode(client, folderItem)
                inspectPickedFolder(node, isInternal = false)
            } catch (e: Exception) {
                reject(L10n.str(R.string.pick_unusable), e.toMsg().ui)
            }
        }
    }

    // ─── SAF-Ordnerauswahl & gemeinsame Ordnerprüfung ─────────────────────────

    /** Prüft den per Android SAF gewählten Ordner, bevor er verwendet wird. */
    fun onTreePicked(tree: Uri?) {
        if (tree == null) return
        viewModelScope.launch {
            _pick.value = PickDialog.Checking
            _pick.value = try {
                drives.takePermission(tree)
                pendingTree = tree
                val doc = DocumentFile.fromTreeUri(getApplication(), tree) ?: throw AppError(R.string.err_folder_unreadable)
                val node = SafStorageNode(getApplication(), getApplication<Application>().contentResolver, doc)
                val isInternal = withContext(Dispatchers.IO) { drives.info(tree).isInternal }
                inspectPickedFolder(node, isInternal)
            } catch (e: Exception) {
                reject(L10n.str(R.string.pick_unusable), e.toMsg().ui)
            }
        }
    }

    private suspend fun inspectPickedFolder(dir: StorageNode, isInternal: Boolean): PickDialog? {
        val identity = identities.get()
        if (isInternal) {
            return reject(L10n.str(R.string.pick_internal_title), L10n.str(R.string.pick_internal_text))
        }
        return when (val c = registry.check(dir, identity)) {
            is FolderCheck.Own -> {
                use(c.folder)
                null
            }
            is FolderCheck.SameModel -> PickDialog.ConfirmSameModel(c.folder)
            is FolderCheck.Foreign -> reject(
                L10n.str(R.string.pick_foreign_title),
                L10n.str(R.string.pick_foreign_text, c.record.displayName, "${c.record.manufacturer} ${c.record.model}"),
            )
            is FolderCheck.ContainsMatch ->
                if (c.relation == DeviceRelation.SAME) PickDialog.FoundInside(c.folder, dir.name ?: "")
                else PickDialog.ConfirmSameModel(c.folder)
            is FolderCheck.Unused -> PickDialog.Setup(c.dir, c.isEmpty, c.otherDevices, c.existingNames, identity.suggestedFolderName)
        }
    }

    private fun reject(title: String, message: String): PickDialog {
        pendingTree?.let(drives::releaseIfUnused)
        pendingTree = null
        return PickDialog.Rejected(title, message)
    }

    fun confirm(folder: BackupFolder) = action { use(folder) }

    fun setupHere(dir: StorageNode, phoneName: String) = action {
        use(registry.setup(dir, identities.get(), phoneName))
    }

    fun setupSubfolder(parent: StorageNode, folderName: String, phoneName: String) = action {
        use(registry.createAndSetup(parent, folderName, identities.get(), phoneName))
    }

    fun dismissPick() {
        pendingTree?.let(drives::releaseIfUnused)
        pendingTree = null
        _pick.value = null
    }

    fun rename(phoneName: String) {
        viewModelScope.launch {
            val dir = withContext(Dispatchers.IO) { drives.openActive() } ?: return@launch
            runCatching { registry.rename(dir, phoneName) }
            refresh()
        }
    }

    private suspend fun use(folder: BackupFolder) {
        val claimed = registry.claim(folder, identities.get())
        drives.activate(claimed.dir.uri)
        pendingTree = null
        _autoFound.value = null
        _state.value = ready(claimed)
        DriveStatus.set(true)
    }

    private fun action(block: suspend () -> Unit) {
        viewModelScope.launch {
            _pick.value = PickDialog.Checking
            _pick.value = try {
                block()
                null
            } catch (e: Exception) {
                reject(L10n.str(R.string.pick_setup_failed), e.toMsg().ui)
            }
        }
    }
}

package com.example.ui.vault

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.ExternalAppHelper
import com.example.data.local.LinkedFoldersStore
import com.example.data.local.PreparedSavePayload
import com.example.data.local.SaveFileScanner
import com.example.data.model.CloudGame
import com.example.data.model.CloudSaveFile
import com.example.data.model.DiscoveredSaveFile
import com.example.data.model.GameCategory
import com.example.data.model.HiddenAppEntry
import com.example.data.model.KnownGameProfile
import com.example.data.model.LinkedFolder
import com.example.data.model.SyncDevice
import com.example.data.remote.DriveConsentOutcome
import com.example.data.remote.DriveConsentRequiredException
import com.example.data.remote.VaultRepository
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

data class RestoreAllSummary(
    val directPlacedFiles: Int,
    val directMatchedApps: List<String>,
    val extractedToFoldersFiles: Int,
    val extractedApps: List<Pair<String, String>>,
    val extractedRootPath: String?,
    val primaryDestinationHint: String?,
    val failedCount: Int
)

data class ManualScanPrompt(
    val appTitle: String,
    val folderPath: String,
    val packageHint: String?,
    val accessBlocked: Boolean,
    val folderNotFound: Boolean,
    val suggestedPaths: List<String> = emptyList()
)

sealed interface PendingDriveConsent {
    data class IntentSenderPrompt(val intentSender: IntentSender) : PendingDriveConsent
    data class ActivityIntentPrompt(val intent: Intent) : PendingDriveConsent
    data object FirebaseWebOAuthPrompt : PendingDriveConsent
}

data class GinxHubFolderEntry(
    val folderName: String,
    val displayTitle: String,
    val relativePath: String,
    val fileCount: Int,
    val packageHint: String?
)

data class ScannerUiState(
    val linkedFolders: List<LinkedFolder> = emptyList(),
    val discoveredSaves: List<DiscoveredSaveFile> = emptyList(),
    val knownGames: List<KnownGameProfile> = emptyList(),
    val hiddenApps: List<HiddenAppEntry> = emptyList(),
    val isScanning: Boolean = false,
    val syncingFileUri: String? = null,
    val isBatchSyncing: Boolean = false,
    val syncProgressText: String? = null,
    val restoringSaveId: String? = null,
    val isRestoringAll: Boolean = false,
    val statusBanner: String? = null,
    val deviceId: String = "",
    val defaultExplorerPackage: String = "",
    val defaultExplorerLabel: String = "Ask Every Time",
    val activeImportFolder: LinkedFolder? = null,
    val manualScanPrompt: ManualScanPrompt? = null,
    val ginxHubTreeUri: String? = null,
    val ginxHubRestoreMode: String = LinkedFoldersStore.RESTORE_MODE_SMART_FALLBACK,
    val ginxHubSubfolders: List<String> = emptyList(),
    val ginxHubFolderEntries: List<GinxHubFolderEntry> = emptyList(),
    val ginxHubAccessBlocked: Boolean = false,
    val ginxHubReady: Boolean = false,
    val showExplorerRecommendationPrompt: Boolean = false,
    val showUsageInstructionsPrompt: Boolean = false,
    val isDriveConnected: Boolean = false,
    val pendingDriveConsent: PendingDriveConsent? = null
)

class VaultViewModel(
    private val repository: VaultRepository,
    private val scanner: SaveFileScanner,
    private val foldersStore: LinkedFoldersStore,
    private val currentUserId: String
) : ViewModel() {

    private val importedFileUris = LinkedHashSet<String>()
    private val ginxHubFileUris = LinkedHashSet<String>()
    private val linkedFolderFileUris = LinkedHashMap<String, Set<String>>()
    private val rawGroupScopeByUri = LinkedHashMap<String, String>()
    private val savedGroupOverridesMap = LinkedHashMap<String, LinkedFoldersStore.SaveGroupOverride>()
    private val scanMutex = Mutex()
    private var lastSilentRefreshAtMs: Long = 0L
    private var pendingDriveRetryAction: (() -> Unit)? = null

    val gamesState: StateFlow<UiState<List<CloudGame>>> = repository.observeGames(currentUserId)
        .map<List<CloudGame>, UiState<List<CloudGame>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing cloud games", rootError)
            emit(UiState.Error(rootError.message ?: "Failed to load cloud vault"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    val devicesState: StateFlow<UiState<List<SyncDevice>>> = repository.observeDevices(currentUserId)
        .map<List<SyncDevice>, UiState<List<SyncDevice>>> { UiState.Success(it) }
        .catch { error ->
            val firestoreError = generateSequence(error) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            if (firestoreError == null && error is CancellationException) throw error
            val rootError = firestoreError ?: error
            Log.w(TAG, "Error observing synced devices", rootError)
            emit(UiState.Error(rootError.message ?: "Failed to load synced devices"))
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
            initialValue = UiState.Loading
        )

    private val _scannerState = MutableStateFlow(ScannerUiState())
    val scannerState: StateFlow<ScannerUiState> = _scannerState.asStateFlow()

    private val detectedAppsState = MutableStateFlow<List<KnownGameProfile>>(emptyList())

    private val _selectedCategory = MutableStateFlow<GameCategory?>(null)
    val selectedCategory: StateFlow<GameCategory?> = _selectedCategory.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    init {
        initializeDeviceAndFolders()
    }

    private fun initializeDeviceAndFolders() {
        viewModelScope.launch {
            val initialOverrides = foldersStore.saveGroupOverridesFlow.first()
            savedGroupOverridesMap.clear()
            savedGroupOverridesMap.putAll(initialOverrides)

            val idResolution = foldersStore.resolveDeviceId()
            val deviceId = idResolution.deviceId
            var pendingLegacyIdToPrune = idResolution.migratedFromLegacyId
            _scannerState.update { it.copy(deviceId = deviceId) }

            launch {
                foldersStore.saveGroupOverridesFlow.collect { overrides ->
                    savedGroupOverridesMap.clear()
                    savedGroupOverridesMap.putAll(overrides)
                }
            }

            launch {
                val detected = withContext(Dispatchers.IO) { scanner.detectInstalledGames() }
                detectedAppsState.value = detected
            }

            launch {
                combine(
                    detectedAppsState,
                    foldersStore.hiddenAppsFlow
                ) { detected, hidden ->
                    val hiddenPkgSet = hidden.map { it.packageName }.toSet()
                    detected.filter { it.packageName !in hiddenPkgSet } to hidden
                }.collect { (visibleGames, hiddenList) ->
                    _scannerState.update {
                        it.copy(
                            knownGames = visibleGames,
                            hiddenApps = hiddenList
                        )
                    }
                }
            }

            launch {
                val driveOk = repository.isDriveAuthorizedSilently()
                _scannerState.update { it.copy(isDriveConnected = driveOk) }
            }

            launch {
                combine(
                    foldersStore.explorerPromptDismissedFlow,
                    foldersStore.defaultExplorerFlow,
                    foldersStore.usageInstructionsDismissedFlow
                ) { dismissed, explorer, instructionsDismissed ->
                    Triple(dismissed, explorer, instructionsDismissed)
                }.collect { (dismissed, explorer, instructionsDismissed) ->
                    val (pkg, label) = explorer
                    val showExplorer = !dismissed && pkg.isBlank()
                    val showInstructions = !instructionsDismissed && !showExplorer
                    _scannerState.update {
                        it.copy(
                            defaultExplorerPackage = pkg,
                            defaultExplorerLabel = label,
                            showExplorerRecommendationPrompt = showExplorer,
                            showUsageInstructionsPrompt = showInstructions
                        )
                    }
                }
            }

            launch {
                foldersStore.ginxHubRestoreModeFlow.collect { mode ->
                    _scannerState.update { it.copy(ginxHubRestoreMode = mode) }
                }
            }

            launch {
                foldersStore.ginxHubTreeUriFlow.collect { uri ->
                    _scannerState.update { it.copy(ginxHubTreeUri = uri) }
                    scanGinxHubInternal(hubTreeUri = uri, explicitUserClick = false)
                }
            }

            var previousFolderUris: Set<String>? = null
            foldersStore.linkedFoldersFlow.collect { folders ->
                _scannerState.update { state ->
                    val active = state.activeImportFolder?.let { cur ->
                        folders.firstOrNull { it.uriString == cur.uriString }
                    }
                    state.copy(linkedFolders = folders, activeImportFolder = active)
                }
                repository.registerOrUpdateDevice(
                    deviceId = deviceId,
                    linkedFoldersCount = folders.size,
                    previousDeviceId = pendingLegacyIdToPrune
                )
                pendingLegacyIdToPrune = null
                val prev = previousFolderUris
                previousFolderUris = folders.map { it.uriString }.toSet()
                if (prev == null) {
                    if (folders.any { it.isSafTree || it.explorerPathHint.isNotBlank() }) {
                        rescanFolders(folders, silentIfEmpty = true)
                    }
                } else {
                    val newSafFolders = folders.filter { it.isSafTree && it.uriString !in prev }
                    if (newSafFolders.isNotEmpty()) {
                        rescanFolders(folders, silentIfEmpty = false)
                    }
                }
            }
        }
    }

    fun observeSavesForGame(gameId: String): StateFlow<UiState<List<CloudSaveFile>>> {
        return repository.observeSavesForGame(currentUserId, gameId)
            .map<List<CloudSaveFile>, UiState<List<CloudSaveFile>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                Log.w(TAG, "Error observing game saves", rootError)
                emit(UiState.Error(rootError.message ?: "Failed to load cloud saves"))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
                initialValue = UiState.Loading
            )
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectCategory(category: GameCategory?) {
        _selectedCategory.value = category
    }

    fun clearStatusBanner() {
        _scannerState.update { it.copy(statusBanner = null) }
    }

    fun hideDetectedApp(profile: KnownGameProfile) {
        if (profile.hasGameFlag) return
        viewModelScope.launch {
            foldersStore.hideApp(profile.packageName, profile.title)
            _scannerState.update {
                it.copy(statusBanner = "Hidden \"${profile.title}\". Restore anytime in Settings → Hidden Apps.")
            }
        }
    }

    fun unhideApp(packageName: String) {
        viewModelScope.launch {
            val title = _scannerState.value.hiddenApps
                .firstOrNull { it.packageName == packageName }
                ?.title ?: packageName
            foldersStore.unhideApp(packageName)
            _scannerState.update {
                it.copy(statusBanner = "Restored \"$title\" to Save Finder.")
            }
        }
    }

    fun unhideAllApps() {
        viewModelScope.launch {
            foldersStore.unhideAllApps()
            _scannerState.update {
                it.copy(statusBanner = "Restored all hidden apps to Save Finder.")
            }
        }
    }

    fun connectGoogleDrive() {
        viewModelScope.launch {
            val res = repository.ensureDriveAuthorized()
            if (res.isSuccess) {
                _scannerState.update {
                    it.copy(
                        isDriveConnected = true,
                        statusBanner = "Google Drive save storage is connected."
                    )
                }
            } else {
                val err = res.exceptionOrNull()
                if (!handleDriveConsentOrError(err) { connectGoogleDrive() }) {
                    _scannerState.update {
                        it.copy(
                            statusBanner = err?.localizedMessage
                                ?: "Unable to authorize Google Drive access."
                        )
                    }
                }
            }
        }
    }

    fun setDriveActivity(activity: Activity?) {
        repository.setDriveActivity(activity)
        if (activity != null && !_scannerState.value.isDriveConnected) {
            viewModelScope.launch {
                val driveOk = repository.isDriveAuthorizedSilently()
                if (driveOk) {
                    _scannerState.update { it.copy(isDriveConnected = true) }
                }
            }
        }
    }

    fun onDriveConsentResult(granted: Boolean, data: Intent?) {
        when (repository.evaluateDriveConsentResult(granted, data)) {
            DriveConsentOutcome.Granted -> {
                val retry = pendingDriveRetryAction
                pendingDriveRetryAction = null
                _scannerState.update {
                    it.copy(
                        pendingDriveConsent = null,
                        isDriveConnected = true
                    )
                }
                if (retry != null) {
                    retry()
                } else {
                    _scannerState.update {
                        it.copy(statusBanner = "Google Drive save storage connected.")
                    }
                }
            }
            is DriveConsentOutcome.FallbackToWebOAuth -> {
                _scannerState.update {
                    it.copy(pendingDriveConsent = PendingDriveConsent.FirebaseWebOAuthPrompt)
                }
            }
            DriveConsentOutcome.Cancelled -> {
                pendingDriveRetryAction = null
                _scannerState.update {
                    it.copy(
                        pendingDriveConsent = null,
                        statusBanner = "Google Drive access is required to sync or restore saves."
                    )
                }
            }
        }
    }

    fun onDriveConsentFallbackToWebOAuth() {
        repository.markDriveUseWebOAuthFallback()
        _scannerState.update {
            it.copy(pendingDriveConsent = PendingDriveConsent.FirebaseWebOAuthPrompt)
        }
    }

    fun onDriveWebOAuthResult(accessToken: String?, errorMessage: String?) {
        val cleanToken = accessToken?.trim()?.takeIf { it.isNotBlank() }
        if (cleanToken != null) {
            repository.setDriveWebOAuthToken(cleanToken)
            val retry = pendingDriveRetryAction
            pendingDriveRetryAction = null
            _scannerState.update {
                it.copy(
                    pendingDriveConsent = null,
                    isDriveConnected = true
                )
            }
            if (retry != null) {
                retry()
            } else {
                _scannerState.update {
                    it.copy(statusBanner = "Google Drive save storage connected.")
                }
            }
        } else {
            pendingDriveRetryAction = null
            _scannerState.update {
                it.copy(
                    pendingDriveConsent = null,
                    statusBanner = errorMessage ?: "Google Drive access is required to sync or restore saves."
                )
            }
        }
    }

    private fun handleDriveConsentOrError(err: Throwable?, retry: () -> Unit): Boolean {
        if (err is DriveConsentRequiredException) {
            val prompt = when {
                err.intentSender != null -> PendingDriveConsent.IntentSenderPrompt(err.intentSender)
                err.activityIntent != null -> PendingDriveConsent.ActivityIntentPrompt(err.activityIntent)
                err.useFirebaseWebOAuth -> PendingDriveConsent.FirebaseWebOAuthPrompt
                else -> null
            } ?: return false
            pendingDriveRetryAction = retry
            _scannerState.update { it.copy(pendingDriveConsent = prompt) }
            return true
        }
        return false
    }

    fun setDefaultExplorer(packageName: String, label: String) {
        viewModelScope.launch {
            foldersStore.setDefaultExplorer(packageName, label)
            _scannerState.update {
                it.copy(
                    showExplorerRecommendationPrompt = false,
                    statusBanner = "Default explorer set to $label"
                )
            }
        }
    }

    fun dismissExplorerRecommendationPrompt(useSystemPickerAsRooted: Boolean) {
        viewModelScope.launch {
            foldersStore.setExplorerPromptDismissed(true)
            if (useSystemPickerAsRooted) {
                foldersStore.setDefaultExplorer(
                    LinkedFoldersStore.EXPLORER_SYSTEM_PICKER,
                    "System File Picker"
                )
            }
            _scannerState.update {
                it.copy(
                    showExplorerRecommendationPrompt = false,
                    statusBanner = if (useSystemPickerAsRooted) {
                        "Using System File Picker. You can switch explorers anytime in Settings."
                    } else {
                        it.statusBanner
                    }
                )
            }
        }
    }

    fun dismissUsageInstructionsPrompt() {
        viewModelScope.launch {
            foldersStore.setUsageInstructionsDismissed(true)
            _scannerState.update { it.copy(showUsageInstructionsPrompt = false) }
        }
    }

    fun openUsageInstructionsPrompt() {
        _scannerState.update { it.copy(showUsageInstructionsPrompt = true) }
    }

    fun parseClipboardFolderCandidate(rawText: String): SaveFileScanner.FolderPathCandidate? {
        return scanner.parseClipboardFolderCandidate(rawText)
    }

    fun dismissManualScanPrompt() {
        _scannerState.update { it.copy(manualScanPrompt = null) }
    }

    fun retryManualPromptWithPath(prompt: ManualScanPrompt, newPath: String) {
        viewModelScope.launch {
            val staleLinks = _scannerState.value.linkedFolders.filter {
                !it.isSafTree && scanner.normalizeRelativeStoragePath(it.explorerPathHint)
                    .equals(scanner.normalizeRelativeStoragePath(prompt.folderPath), ignoreCase = true)
            }
            staleLinks.forEach { foldersStore.removeLinkedFolder(it.uriString) }
            linkAndScanExplorerFolder(
                appTitle = prompt.appTitle,
                pathHint = newPath,
                packageHint = prompt.packageHint,
                explicitManualScan = true
            )
        }
    }

    fun buildGinxHubInitialUri(): Uri? {
        return scanner.buildInitialDocumentTreeUri(SaveFileScanner.GINX_HUB_REL_PATH)
    }

    fun ensureGinxHubReady() {
        viewModelScope.launch {
            val ok = scanner.ensureGinxDirectoryExists(_scannerState.value.ginxHubTreeUri)
            _scannerState.update { it.copy(ginxHubReady = ok) }
        }
    }

    fun onGinxHubLinked(treeUri: Uri) {
        viewModelScope.launch {
            foldersStore.setGinxHubTreeUri(treeUri.toString())
            scanGinxHubInternal(hubTreeUri = treeUri.toString(), explicitUserClick = true)
        }
    }

    fun unlinkGinxHub() {
        viewModelScope.launch {
            foldersStore.setGinxHubTreeUri(null)
            _scannerState.update { it.copy(ginxHubTreeUri = null, statusBanner = "Unlinked Documents/Ginx SAF grant.") }
            scanGinxHubInternal(hubTreeUri = null, explicitUserClick = false)
        }
    }

    fun setGinxHubRestoreMode(mode: String) {
        viewModelScope.launch {
            foldersStore.setGinxHubRestoreMode(mode)
            val label = if (mode == LinkedFoldersStore.RESTORE_MODE_HUB_ONLY) {
                "Always restore to Documents/Ginx"
            } else {
                "Auto-restore original folder first, Documents/Ginx fallback"
            }
            _scannerState.update { it.copy(statusBanner = "Restore mode: $label") }
        }
    }

    fun scanGinxHubNow() {
        viewModelScope.launch {
            scanGinxHubInternal(
                hubTreeUri = _scannerState.value.ginxHubTreeUri,
                explicitUserClick = true
            )
        }
    }

    private suspend fun scanGinxHubInternal(
        hubTreeUri: String?,
        explicitUserClick: Boolean
    ) {
        if (explicitUserClick) {
            _scannerState.update { it.copy(isScanning = true) }
        }
        try {
            scanMutex.withLock {
                val result = scanner.scanGinxHub(
                    hubTreeUriString = hubTreeUri,
                    linkedFolders = _scannerState.value.linkedFolders
                )
                val previousHubUris = ginxHubFileUris.toSet()
                ginxHubFileUris.clear()
                result.files.forEach { ginxHubFileUris.add(it.uriString) }
                val prunedImported = pruneImportedUrisForGames(
                    gameKeys = gameKeysFromSaves(result.files),
                    existingFiles = _scannerState.value.discoveredSaves
                )
                val replacedUris = previousHubUris + prunedImported

                val folderEntries = result.subfolders.map { subName ->
                    val relPath = "${SaveFileScanner.GINX_HUB_REL_PATH}/$subName"
                    val (inferredTitle, inferredPkg) = scanner.inferTitleFromManualPath(relPath)
                    val fileCount = result.files.count { file ->
                        (!inferredPkg.isNullOrBlank() && file.packageHint.equals(inferredPkg, ignoreCase = true)) ||
                            file.sourceLabel.equals(relPath, ignoreCase = true) ||
                            file.sourceLabel.endsWith("/$subName", ignoreCase = true) ||
                            file.inferredGameTitle.equals(inferredTitle, ignoreCase = true)
                    }
                    GinxHubFolderEntry(
                        folderName = subName,
                        displayTitle = inferredTitle,
                        relativePath = relPath,
                        fileCount = fileCount,
                        packageHint = inferredPkg
                    )
                }

                _scannerState.update { state ->
                    val merged = mergeDiscoveredSaves(
                        freshFiles = result.files,
                        existingFiles = state.discoveredSaves,
                        replacedUris = replacedUris
                    )
                    val banner = if (explicitUserClick) {
                        when {
                            result.files.isNotEmpty() ->
                                "Scanned Documents/Ginx — found ${result.files.size} file(s) across ${result.subfolders.size.coerceAtLeast(1)} folder(s)."
                            result.accessBlocked ->
                                "Tap \"Grant Documents/Ginx Access\" and select \"Use this folder\" once so Ginx can scan copied folders."
                            else ->
                                "Documents/Ginx is ready! Copy any game folder into Documents/Ginx and tap Scan."
                        }
                    } else {
                        state.statusBanner
                    }
                    state.copy(
                        isScanning = false,
                        discoveredSaves = merged,
                        ginxHubSubfolders = result.subfolders,
                        ginxHubFolderEntries = folderEntries,
                        ginxHubAccessBlocked = result.accessBlocked,
                        ginxHubReady = true,
                        statusBanner = banner
                    )
                }
            }
        } finally {
            if (explicitUserClick) {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun linkDetectedGameAutoCopyToGinxHub(
        context: Context,
        profile: KnownGameProfile
    ) {
        val cleanPath = scanner.normalizeRelativeStoragePath(profile.expectedSavePathHint).take(240)
        val fullDevicePath = if (cleanPath.isNotBlank()) "/storage/emulated/0/$cleanPath" else ""
        if (fullDevicePath.isNotBlank()) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("${profile.title} save path", fullDevicePath))
        }

        val cleanTitle = profile.title.trim().take(100).ifBlank { "App Saves" }
        val pkg = profile.packageName.trim().takeIf { it.isNotBlank() }
        val explorerUri = LinkedFolder.createExplorerUri(
            appTitle = cleanTitle,
            pathHint = cleanPath,
            packageHint = pkg
        )

        viewModelScope.launch {
            _scannerState.update { it.copy(isScanning = true, manualScanPrompt = null) }
            try {
                foldersStore.addLinkedFolder(explorerUri, cleanTitle)
                val currentFolders = foldersStore.linkedFoldersFlow.first()
                val hubUri = _scannerState.value.ginxHubTreeUri
                val explorerLabel = _scannerState.value.defaultExplorerLabel

                val copyResult = scanner.copyKnownSavesFromPathToGinxHub(
                    sourceRelativePath = cleanPath,
                    appTitle = cleanTitle,
                    packageName = pkg,
                    linkedFolders = currentFolders,
                    hubTreeUriString = hubUri
                )

                scanGinxHubInternal(hubTreeUri = hubUri, explicitUserClick = false)

                val existingHubMatches = _scannerState.value.discoveredSaves.count { file ->
                    file.uriString in ginxHubFileUris && (
                        (!pkg.isNullOrBlank() && file.packageHint.equals(pkg, ignoreCase = true)) ||
                            file.inferredGameTitle.equals(cleanTitle, ignoreCase = true)
                        )
                }

                val prompt = if (copyResult.copiedFiles == 0 && existingHubMatches == 0 &&
                    (copyResult.sourceAccessBlocked || copyResult.sourceNotFound)
                ) {
                    ManualScanPrompt(
                        appTitle = cleanTitle,
                        folderPath = cleanPath,
                        packageHint = pkg,
                        accessBlocked = copyResult.sourceAccessBlocked,
                        folderNotFound = copyResult.sourceNotFound
                    )
                } else {
                    null
                }

                val banner = when {
                    copyResult.copiedFiles > 0 -> {
                        val ignoredNote = if (copyResult.ignoredNonSaveFiles > 0) {
                            " (ignored ${copyResult.ignoredNonSaveFiles} non-save file(s))"
                        } else {
                            ""
                        }
                        "Path copied! Copied ${copyResult.copiedFiles} verified save file(s) to Documents/Ginx/${copyResult.targetSubdir}$ignoredNote."
                    }
                    existingHubMatches > 0 ->
                        "Path copied & linked \"$cleanTitle\" — found $existingHubMatches verified save file(s) in Documents/Ginx/${copyResult.targetSubdir}."
                    copyResult.sourceAccessBlocked ->
                        "Path copied to clipboard! Android blocks direct read of \"$cleanPath\" — use $explorerLabel to copy verified saves into Documents/Ginx/${copyResult.targetSubdir}, or tap Grant Access & Scan."
                    copyResult.sourceNotFound ->
                        "Path copied & linked \"$cleanTitle\", but \"$cleanPath\" was not found on storage."
                    else ->
                        "Path copied & linked \"$cleanTitle\" — no Ginx verified save document types found (ignored ${copyResult.ignoredNonSaveFiles} non-save file(s))."
                }

                _scannerState.update { state ->
                    state.copy(
                        isScanning = false,
                        activeImportFolder = LinkedFolder(
                            uriString = explorerUri,
                            displayName = cleanTitle,
                            linkedAtMs = System.currentTimeMillis()
                        ),
                        manualScanPrompt = prompt,
                        statusBanner = banner
                    )
                }
            } finally {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun linkExplorerFolder(
        appTitle: String,
        pathHint: String,
        packageHint: String? = null
    ) {
        linkAndScanExplorerFolder(
            appTitle = appTitle,
            pathHint = pathHint,
            packageHint = packageHint,
            explicitManualScan = false
        )
    }

    fun linkAndScanExplorerFolder(
        appTitle: String,
        pathHint: String,
        packageHint: String? = null,
        explicitManualScan: Boolean = true
    ) {
        val cleanPath = scanner.normalizeRelativeStoragePath(pathHint).take(240)
        val (inferredTitle, inferredPkg) = if (cleanPath.isNotBlank()) {
            scanner.inferTitleFromManualPath(cleanPath)
        } else {
            "App Saves" to null
        }
        val cleanTitle = appTitle.trim().take(100).ifBlank { inferredTitle }
        val resolvedPkg = packageHint?.trim()?.takeIf { it.isNotBlank() } ?: inferredPkg
        val uriString = LinkedFolder.createExplorerUri(
            appTitle = cleanTitle,
            pathHint = cleanPath,
            packageHint = resolvedPkg
        )
        viewModelScope.launch {
            if (explicitManualScan) {
                _scannerState.update { it.copy(isScanning = true, manualScanPrompt = null) }
            }
            try {
                scanMutex.withLock {
                    foldersStore.addLinkedFolder(uriString, cleanTitle)
                    val created = LinkedFolder(
                        uriString = uriString,
                        displayName = cleanTitle,
                        linkedAtMs = System.currentTimeMillis()
                    )
                    if (cleanPath.isBlank()) {
                        _scannerState.update {
                            it.copy(
                                isScanning = false,
                                activeImportFolder = created,
                                statusBanner = "Linked \"$cleanTitle\" — enter a folder path or pick files to sync."
                            )
                        }
                        return@launch
                    }

                    val currentFolders = foldersStore.linkedFoldersFlow.first()
                    val outcome = scanner.scanFolderPathDetailed(
                        relativeFolderPath = cleanPath,
                        appTitleOverride = cleanTitle,
                        packageHintOverride = resolvedPkg,
                        linkedFolders = currentFolders,
                        includeAllAppData = true
                    )
                    val effectivePath: String = cleanPath
                    var activeFolder = created
                    if (outcome.files.isNotEmpty() && effectivePath != cleanPath) {
                        val updatedUri = LinkedFolder.createExplorerUri(
                            appTitle = cleanTitle,
                            pathHint = effectivePath,
                            packageHint = resolvedPkg
                        )
                        foldersStore.removeLinkedFolder(uriString)
                        foldersStore.addLinkedFolder(updatedUri, cleanTitle)
                        activeFolder = LinkedFolder(
                            uriString = updatedUri,
                            displayName = cleanTitle,
                            linkedAtMs = System.currentTimeMillis()
                        )
                    }
                    val previousForFolder = linkedFolderFileUris[activeFolder.uriString].orEmpty()
                    linkedFolderFileUris[activeFolder.uriString] = outcome.files.mapTo(HashSet()) { it.uriString }
                    val prunedImported = pruneImportedUrisForGames(
                        gameKeys = gameKeysFromSaves(outcome.files),
                        existingFiles = _scannerState.value.discoveredSaves
                    )
                    val replacedUris = previousForFolder + prunedImported
                    _scannerState.update { state ->
                        val merged = mergeDiscoveredSaves(
                            freshFiles = outcome.files,
                            existingFiles = state.discoveredSaves,
                            replacedUris = replacedUris
                        )
                        val prompt = if (explicitManualScan && outcome.files.isEmpty() && (outcome.accessBlocked || outcome.folderNotFound)) {
                            ManualScanPrompt(
                                appTitle = cleanTitle,
                                folderPath = effectivePath,
                                packageHint = resolvedPkg,
                                accessBlocked = outcome.accessBlocked,
                                folderNotFound = outcome.folderNotFound,
                            )
                        } else {
                            null
                        }
                        val banner = when {
                            outcome.files.isNotEmpty() ->
                                "Scanned \"$effectivePath\" — found ${outcome.files.size} app/save file(s) ready to sync."
                            outcome.accessBlocked ->
                                "Android restricted direct scanning of \"$effectivePath\". Tap Grant Access & Scan or import via explorer."
                            outcome.folderNotFound ->
                                "Folder \"$effectivePath\" was not found on shared storage."
                            else ->
                                "Scanned \"$effectivePath\" — folder is readable but contains no save/app data files yet."
                        }
                        state.copy(
                            isScanning = false,
                            activeImportFolder = activeFolder,
                            discoveredSaves = merged,
                            manualScanPrompt = prompt,
                            statusBanner = banner
                        )
                    }
                }
            } finally {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun scanLinkedFolderNow(folder: LinkedFolder) {
        viewModelScope.launch {
            _scannerState.update { it.copy(isScanning = true, activeImportFolder = folder, manualScanPrompt = null) }
            try {
                scanMutex.withLock {
                    if (folder.isSafTree) {
                        val found = scanner.scanLinkedFolder(
                            treeUriString = folder.uriString,
                            folderLabel = folder.displayName,
                            includeAllAppData = true
                        )
                        val previousForFolder = linkedFolderFileUris[folder.uriString].orEmpty()
                        linkedFolderFileUris[folder.uriString] = found.mapTo(HashSet()) { it.uriString }
                        val prunedImported = pruneImportedUrisForGames(
                            gameKeys = gameKeysFromSaves(found),
                            existingFiles = _scannerState.value.discoveredSaves
                        )
                        val replacedUris = previousForFolder + prunedImported
                        _scannerState.update { state ->
                            val merged = mergeDiscoveredSaves(
                                freshFiles = found,
                                existingFiles = state.discoveredSaves,
                                replacedUris = replacedUris
                            )
                            state.copy(
                                isScanning = false,
                                discoveredSaves = merged,
                                statusBanner = if (found.isNotEmpty()) {
                                    "Scanned \"${folder.displayName}\" — pulled ${found.size} app/save file(s) ready to sync."
                                } else {
                                    "Scanned \"${folder.displayName}\" — no app or save files found inside."
                                }
                            )
                        }
                    } else {
                        val cleanPath = scanner.normalizeRelativeStoragePath(folder.explorerPathHint)
                        if (cleanPath.isBlank()) {
                            _scannerState.update {
                                it.copy(
                                    isScanning = false,
                                    statusBanner = "\"${folder.displayName}\" has no folder path yet — tap Import or link a folder path."
                                )
                            }
                            return@launch
                        }
                        val outcome = scanner.scanFolderPathDetailed(
                            relativeFolderPath = cleanPath,
                            appTitleOverride = folder.displayName,
                            packageHintOverride = folder.explorerPackageHint,
                            linkedFolders = _scannerState.value.linkedFolders,
                            includeAllAppData = true
                        )
                        val effectivePath: String = cleanPath
                        val previousForFolder = linkedFolderFileUris[folder.uriString].orEmpty()
                        linkedFolderFileUris[folder.uriString] = outcome.files.mapTo(HashSet()) { it.uriString }
                        val prunedImported = pruneImportedUrisForGames(
                            gameKeys = gameKeysFromSaves(outcome.files),
                            existingFiles = _scannerState.value.discoveredSaves
                        )
                        val replacedUris = previousForFolder + prunedImported
                        _scannerState.update { state ->
                            val merged = mergeDiscoveredSaves(
                                freshFiles = outcome.files,
                                existingFiles = state.discoveredSaves,
                                replacedUris = replacedUris
                            )
                            val prompt = if (outcome.files.isEmpty() && (outcome.accessBlocked || outcome.folderNotFound)) {
                                ManualScanPrompt(
                                    appTitle = folder.displayName,
                                    folderPath = effectivePath,
                                    packageHint = folder.explorerPackageHint,
                                    accessBlocked = outcome.accessBlocked,
                                    folderNotFound = outcome.folderNotFound,
                                    )
                            } else {
                                null
                            }
                            val banner = when {
                                outcome.files.isNotEmpty() ->
                                    "Scanned \"$effectivePath\" — pulled ${outcome.files.size} app/save file(s) ready to sync."
                                outcome.accessBlocked ->
                                    "Android restricted direct scanning of \"$effectivePath\". Tap Grant Access & Scan or import via explorer."
                                outcome.folderNotFound ->
                                    "Folder \"$effectivePath\" was not found on shared storage."
                                else ->
                                    "Scanned \"$effectivePath\" — no app or save files found inside."
                            }
                            state.copy(
                                isScanning = false,
                                discoveredSaves = merged,
                                manualScanPrompt = prompt,
                                statusBanner = banner
                            )
                        }
                    }
                }
            } finally {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun setActiveImportTarget(folder: LinkedFolder?) {
        _scannerState.update { it.copy(activeImportFolder = folder) }
    }

    fun onFolderLinked(treeUri: Uri) {
        viewModelScope.launch {
            val displayName = scanner.resolveTreeDisplayName(treeUri)
            val treeRel = scanner.extractRelativePathFromTreeUri(treeUri)
            _scannerState.update { it.copy(manualScanPrompt = null) }
            if (treeRel.equals(SaveFileScanner.GINX_HUB_REL_PATH, ignoreCase = true)) {
                foldersStore.setGinxHubTreeUri(treeUri.toString())
                scanGinxHubInternal(hubTreeUri = treeUri.toString(), explicitUserClick = true)
            } else {
                foldersStore.addLinkedFolder(treeUri.toString(), displayName)
                _scannerState.update { it.copy(statusBanner = "Linked folder \"$displayName\"") }
            }
        }
    }

    fun onFolderLinkedForApp(
        treeUri: Uri,
        appTitle: String,
        pathHint: String,
        packageHint: String?
    ) {
        val cleanTitle = appTitle.trim().take(100).ifBlank { scanner.inferTitleFromManualPath(pathHint).first }
        val cleanPath = scanner.normalizeRelativeStoragePath(pathHint).take(240)
        val cleanPackage = packageHint?.trim()?.takeIf { it.isNotBlank() }

        viewModelScope.launch {
            _scannerState.update { it.copy(isScanning = true, manualScanPrompt = null) }
            try {
                scanMutex.withLock {
                    foldersStore.addLinkedFolder(treeUri.toString(), cleanTitle)
                    val created = LinkedFolder(
                        uriString = treeUri.toString(),
                        displayName = cleanTitle,
                        linkedAtMs = System.currentTimeMillis()
                    )
                    val currentFolders = foldersStore.linkedFoldersFlow.first()
                    val outcome = scanner.scanFolderPathDetailed(
                        relativeFolderPath = cleanPath,
                        appTitleOverride = cleanTitle,
                        packageHintOverride = cleanPackage,
                        linkedFolders = currentFolders,
                        includeAllAppData = true
                    )
                    val previousForFolder = linkedFolderFileUris[treeUri.toString()].orEmpty()
                    linkedFolderFileUris[treeUri.toString()] = outcome.files.mapTo(HashSet()) { it.uriString }
                    val prunedImported = pruneImportedUrisForGames(
                        gameKeys = gameKeysFromSaves(outcome.files),
                        existingFiles = _scannerState.value.discoveredSaves
                    )
                    val replacedUris = previousForFolder + prunedImported
                    _scannerState.update { state ->
                        val merged = mergeDiscoveredSaves(
                            freshFiles = outcome.files,
                            existingFiles = state.discoveredSaves,
                            replacedUris = replacedUris
                        )
                        val prompt = if (outcome.files.isEmpty() && (outcome.accessBlocked || outcome.folderNotFound)) {
                            ManualScanPrompt(
                                appTitle = cleanTitle,
                                folderPath = cleanPath,
                                packageHint = cleanPackage,
                                accessBlocked = outcome.accessBlocked,
                                folderNotFound = outcome.folderNotFound
                            )
                        } else {
                            null
                        }
                        val banner = when {
                            outcome.files.isNotEmpty() ->
                                "Linked and scanned \"$cleanTitle\" — found ${outcome.files.size} app/save file(s) ready to sync."
                            outcome.accessBlocked ->
                                "Folder access was granted, but Ginx still cannot read the selected location. Check that you selected the intended game folder."
                            outcome.folderNotFound ->
                                "The selected folder does not contain the expected path \"$cleanPath\". Choose the game folder or its parent folder."
                            else ->
                                "Linked \"$cleanTitle\" — the selected folder is readable but contains no eligible save/app data files yet."
                        }
                        state.copy(
                            isScanning = false,
                            activeImportFolder = created,
                            discoveredSaves = merged,
                            manualScanPrompt = prompt,
                            statusBanner = banner
                        )
                    }
                }
            } finally {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun unlinkFolder(uriString: String) {
        viewModelScope.launch {
            val removedFolderUris = linkedFolderFileUris.remove(uriString).orEmpty()
            if (removedFolderUris.isNotEmpty()) {
                val overrideKeys = removedFolderUris.map { "uri:$it" }
                overrideKeys.forEach { savedGroupOverridesMap.remove(it) }
                foldersStore.removeSaveGroupOverrides(overrideKeys)
            }
            foldersStore.removeLinkedFolder(uriString)
            val remaining = foldersStore.linkedFoldersFlow.first()
            val scannableRemaining = remaining.filter { it.isSafTree || it.explorerPathHint.isNotBlank() }
            if (scannableRemaining.isEmpty()) {
                val importedSnapshot = importedFileUris.toSet()
                val hubSnapshot = ginxHubFileUris.toSet()
                _scannerState.update { state ->
                    state.copy(
                        discoveredSaves = state.discoveredSaves.filter {
                            (it.uriString in importedSnapshot || it.uriString in hubSnapshot) &&
                                it.uriString !in removedFolderUris
                        },
                        activeImportFolder = if (state.activeImportFolder?.uriString == uriString) null else state.activeImportFolder,
                        statusBanner = "Folder unlinked"
                    )
                }
            } else {
                rescanFolders(remaining)
            }
        }
    }

    fun rescanAllFolders() {
        viewModelScope.launch {
            val folders = _scannerState.value.linkedFolders
            val detected = withContext(Dispatchers.IO) { scanner.detectInstalledGames() }
            detectedAppsState.value = detected
            val scannableFolders = folders.filter { it.isSafTree || it.explorerPathHint.isNotBlank() }
            scanGinxHubInternal(
                hubTreeUri = _scannerState.value.ginxHubTreeUri,
                explicitUserClick = scannableFolders.isEmpty()
            )
            if (scannableFolders.isNotEmpty()) {
                rescanFolders(folders)
            }
        }
    }

    fun silentRefreshScanner() {
        val now = System.currentTimeMillis()
        if (_scannerState.value.isScanning || now - lastSilentRefreshAtMs < 1500L) return
        lastSilentRefreshAtMs = now
        viewModelScope.launch {
            refreshScannerAfterRestore(emptyList())
        }
    }

    private suspend fun rescanFolders(
        folders: List<LinkedFolder>,
        silentIfEmpty: Boolean = false,
        preserveBanner: Boolean = false
    ) {
        val safFolders = folders.filter { it.isSafTree }
        val directPathFolders = folders.filter { !it.isSafTree && it.explorerPathHint.isNotBlank() }
        if (safFolders.isEmpty() && directPathFolders.isEmpty()) return
        if (!preserveBanner) {
            _scannerState.update { it.copy(isScanning = true) }
        }
        try {
            scanMutex.withLock {
                val activeFolderUris = folders.mapTo(HashSet()) { it.uriString }
                linkedFolderFileUris.keys.retainAll(activeFolderUris)
                val scanned = mutableListOf<DiscoveredSaveFile>()
                for (folder in safFolders) {
                    val folderFiles = scanner.scanLinkedFolder(
                        treeUriString = folder.uriString,
                        folderLabel = folder.displayName,
                        includeAllAppData = true
                    )
                    linkedFolderFileUris[folder.uriString] = folderFiles.mapTo(HashSet()) { it.uriString }
                    scanned.addAll(folderFiles)
                }
                var firstBlockedPrompt: ManualScanPrompt? = null
                for (folder in directPathFolders) {
                    val outcome = scanner.scanFolderPathDetailed(
                        relativeFolderPath = folder.explorerPathHint,
                        appTitleOverride = folder.displayName,
                        packageHintOverride = folder.explorerPackageHint,
                        linkedFolders = folders,
                        includeAllAppData = true
                    )
                    linkedFolderFileUris[folder.uriString] = outcome.files.mapTo(HashSet()) { it.uriString }
                    scanned.addAll(outcome.files)
                    if (firstBlockedPrompt == null && outcome.files.isEmpty() && (outcome.accessBlocked || outcome.folderNotFound)) {
                        firstBlockedPrompt = ManualScanPrompt(
                            appTitle = folder.displayName,
                            folderPath = scanner.normalizeRelativeStoragePath(folder.explorerPathHint),
                            packageHint = folder.explorerPackageHint,
                            accessBlocked = outcome.accessBlocked,
                            folderNotFound = outcome.folderNotFound,
                        )
                    }
                }
                val prunedImported = pruneImportedUrisForGames(
                    gameKeys = gameKeysFromSaves(scanned),
                    existingFiles = _scannerState.value.discoveredSaves
                )
                val importedSnapshot = importedFileUris.toSet()
                val hubSnapshot = ginxHubFileUris.toSet()
                val totalSources = safFolders.size + directPathFolders.size
                _scannerState.update { state ->
                    val preservedSaves = state.discoveredSaves.filter {
                        (it.uriString in importedSnapshot || it.uriString in hubSnapshot) &&
                            it.uriString !in prunedImported
                    }
                    val combined = mergeDiscoveredSaves(
                        freshFiles = scanned,
                        existingFiles = preservedSaves,
                        allowHigherTimestampExistingUris = hubSnapshot
                    )
                    val banner = when {
                        preserveBanner -> state.statusBanner
                        scanned.isNotEmpty() -> "Found ${scanned.size} app/save file(s) across $totalSources folder(s)."
                        silentIfEmpty -> state.statusBanner
                        firstBlockedPrompt?.accessBlocked == true -> "Direct scan blocked for \"${firstBlockedPrompt.folderPath}\". Tap Grant Access & Scan."
                        else -> "Scan complete — no directly readable save files found in $totalSources folder(s)."
                    }
                    state.copy(
                        isScanning = false,
                        discoveredSaves = combined,
                        manualScanPrompt = if (!preserveBanner && !silentIfEmpty && scanned.isEmpty()) firstBlockedPrompt else state.manualScanPrompt,
                        statusBanner = banner
                    )
                }
            }
        } finally {
            if (!preserveBanner) {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun importPickedFiles(
        uris: List<Uri>,
        overrideAppTitle: String? = null,
        overrideFolderLabel: String? = null,
        overridePackageHint: String? = null
    ) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _scannerState.update { it.copy(isScanning = true) }
            try {
                val activeTarget = _scannerState.value.activeImportFolder
                val targetTitle = overrideAppTitle?.takeIf { it.isNotBlank() }
                    ?: activeTarget?.displayName
                val targetLabel = overrideFolderLabel?.takeIf { it.isNotBlank() }
                    ?: activeTarget?.explorerPathHint?.takeIf { it.isNotBlank() }
                    ?: activeTarget?.displayName
                val targetPkg = overridePackageHint?.takeIf { it.isNotBlank() }
                    ?: activeTarget?.explorerPackageHint

                val imported = uris.flatMap { uri ->
                    scanner.inspectPickedInputs(
                        uri = uri,
                        overrideAppTitle = targetTitle,
                        overrideFolderLabel = targetLabel,
                        overridePackageHint = targetPkg
                    )
                }
                imported.forEach { importedFileUris.add(it.uriString) }

                _scannerState.update { state ->
                    val merged = mergeDiscoveredSaves(
                        freshFiles = imported,
                        existingFiles = state.discoveredSaves
                    )
                    state.copy(
                        isScanning = false,
                        discoveredSaves = merged,
                        statusBanner = if (imported.isNotEmpty()) {
                            val groupedNames = imported.map { it.inferredGameTitle }.distinct()
                            val targetSummary = if (groupedNames.size == 1) " under ${groupedNames.first()}" else ""
                            "Added ${imported.size} save file(s)$targetSummary ready to sync."
                        } else {
                            "No valid save files found (empty or exceeded 10 MB / 25 MB zip limit)."
                        }
                    )
                }
            } finally {
                _scannerState.update { it.copy(isScanning = false) }
            }
        }
    }

    private fun gameScopeKey(file: DiscoveredSaveFile): String {
        return file.packageHint?.trim()?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
            ?: file.inferredGameTitle.trim().ifBlank { "saves" }.lowercase(Locale.ROOT)
    }

    private fun logicalSaveKey(file: DiscoveredSaveFile): String {
        var rel = file.relativePath.ifBlank { file.fileName }
            .replace('\\', '/')
            .trim('/')
            .lowercase(Locale.ROOT)
        if (!file.packageHint.isNullOrBlank() && rel.startsWith("files/")) {
            rel = rel.removePrefix("files/")
        }
        return "${gameScopeKey(file)}::$rel"
    }

    private fun saveMatchesAnyGameKey(file: DiscoveredSaveFile, gameKeys: Set<String>): Boolean {
        if (gameKeys.isEmpty()) return false
        val pkg = file.packageHint?.trim()?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
        val title = file.inferredGameTitle.trim().takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
        val titleSlug = title?.replace(Regex("[^a-z0-9]"), "")?.takeIf { it.isNotBlank() }
        return (pkg != null && pkg in gameKeys) ||
            (title != null && title in gameKeys) ||
            (titleSlug != null && titleSlug in gameKeys)
    }

    private fun gameKeysFromSaves(files: List<DiscoveredSaveFile>): Set<String> {
        if (files.isEmpty()) return emptySet()
        val keys = HashSet<String>()
        for (file in files) {
            file.packageHint?.trim()?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let(keys::add)
            file.inferredGameTitle.trim().takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let { title ->
                keys.add(title)
                title.replace(Regex("[^a-z0-9]"), "").takeIf { it.isNotBlank() }?.let(keys::add)
            }
        }
        return keys
    }

    private fun gameKeysFromCloudGames(games: List<CloudGame>): Set<String> {
        if (games.isEmpty()) return emptySet()
        val keys = HashSet<String>()
        for (game in games) {
            game.packageHint?.trim()?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let(keys::add)
            game.gameTitle.trim().takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let { title ->
                keys.add(title)
                title.replace(Regex("[^a-z0-9]"), "").takeIf { it.isNotBlank() }?.let(keys::add)
            }
            game.folderLabel.trim().takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)?.let(keys::add)
        }
        return keys
    }

    private fun pruneImportedUrisForGames(
        gameKeys: Set<String>,
        existingFiles: List<DiscoveredSaveFile>
    ): Set<String> {
        if (gameKeys.isEmpty() || importedFileUris.isEmpty()) return emptySet()
        val toPrune = existingFiles
            .filter { it.uriString in importedFileUris && saveMatchesAnyGameKey(it, gameKeys) }
            .mapTo(HashSet()) { it.uriString }
        if (toPrune.isNotEmpty()) {
            importedFileUris.removeAll(toPrune)
        }
        return toPrune
    }

    private fun computeRawGroupScopeKey(file: DiscoveredSaveFile): String {
        val source = file.sourceLabel.trim().lowercase(Locale.ROOT)
        val title = file.inferredGameTitle.trim().lowercase(Locale.ROOT)
        return "$source::$title"
    }

    private fun applyGroupOverridesToSaves(files: List<DiscoveredSaveFile>): List<DiscoveredSaveFile> {
        if (files.isEmpty() || savedGroupOverridesMap.isEmpty()) return files
        return files.map { save ->
            val scopeKey = rawGroupScopeByUri[save.uriString] ?: computeRawGroupScopeKey(save)
            val override = savedGroupOverridesMap["uri:${save.uriString}"]
                ?: savedGroupOverridesMap["scope:$scopeKey"]
            if (override != null) {
                val overrideCategory = override.customCategoryName
                    ?.let { name -> runCatching { GameCategory.valueOf(name) }.getOrNull() }
                save.copy(
                    inferredGameTitle = override.customTitle,
                    sourceLabel = save.sourceLabel.takeIf { it.contains('/') } ?: override.customTitle,
                    inferredCategory = overrideCategory ?: save.inferredCategory
                )
            } else {
                save
            }
        }
    }

    private fun mergeDiscoveredSaves(
        freshFiles: List<DiscoveredSaveFile>,
        existingFiles: List<DiscoveredSaveFile>,
        replacedUris: Set<String> = emptySet(),
        allowHigherTimestampExistingUris: Set<String> = emptySet()
    ): List<DiscoveredSaveFile> {
        for (file in freshFiles) {
            rawGroupScopeByUri[file.uriString] = computeRawGroupScopeKey(file)
        }
        val freshUriSet = freshFiles.mapTo(HashSet()) { it.uriString }
        val filteredExisting = existingFiles.filter {
            it.uriString !in replacedUris && it.uriString !in freshUriSet
        }
        val byLogicalKey = LinkedHashMap<String, DiscoveredSaveFile>()
        for (file in freshFiles) {
            val key = logicalSaveKey(file)
            val prev = byLogicalKey[key]
            if (prev == null || file.lastModifiedMs > prev.lastModifiedMs) {
                byLogicalKey[key] = file
            }
        }
        for (file in filteredExisting) {
            val key = logicalSaveKey(file)
            val prev = byLogicalKey[key]
            if (prev == null) {
                byLogicalKey[key] = file
            } else if (file.uriString in allowHigherTimestampExistingUris &&
                prev.lastModifiedMs > 0L &&
                file.lastModifiedMs > prev.lastModifiedMs
            ) {
                byLogicalKey[key] = file
            }
        }
        val combined = byLogicalKey.values
            .distinctBy { it.uriString }
            .sortedByDescending { it.lastModifiedMs }
        return applyGroupOverridesToSaves(combined)
    }

    private suspend fun refreshScannerAfterRestore(restoredGames: List<CloudGame>) {
        val gameKeys = gameKeysFromCloudGames(restoredGames)
        val prunedImported = pruneImportedUrisForGames(gameKeys, _scannerState.value.discoveredSaves)
        if (prunedImported.isNotEmpty()) {
            _scannerState.update { state ->
                state.copy(
                    discoveredSaves = state.discoveredSaves.filter { it.uriString !in prunedImported }
                )
            }
        }
        scanGinxHubInternal(
            hubTreeUri = _scannerState.value.ginxHubTreeUri,
            explicitUserClick = false
        )
        val folders = _scannerState.value.linkedFolders
        if (folders.any { it.isSafTree || it.explorerPathHint.isNotBlank() }) {
            rescanFolders(folders, silentIfEmpty = true, preserveBanner = true)
        }
    }

    fun reassignDiscoveredSavesApp(
        fileUris: List<String>,
        newAppTitle: String,
        newPackageHint: String? = null,
        newCategory: GameCategory? = null
    ) {
        val cleanTitle = newAppTitle.trim().take(100)
        if (cleanTitle.isBlank() || fileUris.isEmpty()) return
        val uriSet = fileUris.toSet()
        val currentSaves = _scannerState.value.discoveredSaves
        val savesByUri = currentSaves.associateBy { it.uriString }

        val overridesToSave = LinkedHashMap<String, LinkedFoldersStore.SaveGroupOverride>()
        for (uri in uriSet) {
            val existing = savesByUri[uri]
            val resolvedCategory = newCategory ?: existing?.inferredCategory
            overridesToSave["uri:$uri"] = LinkedFoldersStore.SaveGroupOverride(
                customTitle = cleanTitle,
                customCategoryName = resolvedCategory?.name
            )
        }
        val currentByRawScope = currentSaves.groupBy { save ->
            rawGroupScopeByUri[save.uriString] ?: computeRawGroupScopeKey(save)
        }
        for ((scopeKey, scopeSaves) in currentByRawScope) {
            if (scopeSaves.isNotEmpty() && scopeSaves.all { it.uriString in uriSet }) {
                val resolvedCategory = newCategory ?: scopeSaves.first().inferredCategory
                overridesToSave["scope:$scopeKey"] = LinkedFoldersStore.SaveGroupOverride(
                    customTitle = cleanTitle,
                    customCategoryName = resolvedCategory.name
                )
            }
        }
        savedGroupOverridesMap.putAll(overridesToSave)

        val foldersToRename = _scannerState.value.linkedFolders.filter { folder ->
            val folderUris = linkedFolderFileUris[folder.uriString]
            !folderUris.isNullOrEmpty() && folderUris.all { it in uriSet }
        }

        _scannerState.update { state ->
            state.copy(
                discoveredSaves = state.discoveredSaves.map { save ->
                    if (save.uriString in uriSet) {
                        save.copy(
                            inferredGameTitle = cleanTitle,
                            sourceLabel = save.sourceLabel.takeIf { it.contains('/') } ?: cleanTitle,
                            inferredCategory = newCategory ?: save.inferredCategory,
                            packageHint = newPackageHint?.takeIf { it.isNotBlank() } ?: save.packageHint
                        )
                    } else {
                        save
                    }
                },
                statusBanner = "Grouped ${fileUris.size} file(s) under \"$cleanTitle\""
            )
        }

        viewModelScope.launch {
            foldersStore.setSaveGroupOverrides(overridesToSave)
            for (folder in foldersToRename) {
                foldersStore.renameLinkedFolder(folder.uriString, cleanTitle)
            }
        }
    }

    fun removeDiscoveredGroup(appTitle: String, files: List<DiscoveredSaveFile>) {
        if (files.isEmpty()) return
        val uriSet = files.map { it.uriString }.toSet()
        importedFileUris.removeAll(uriSet)
        ginxHubFileUris.removeAll(uriSet)
        _scannerState.update { state ->
            state.copy(
                discoveredSaves = state.discoveredSaves.filter { it.uriString !in uriSet },
                statusBanner = "Removed \"$appTitle\" (${files.size} file(s)) from Ready to Sync."
            )
        }
    }

    fun uploadDiscoveredSave(
        file: DiscoveredSaveFile,
        customGameTitle: String? = null,
        syncNote: String? = null,
        customCategory: GameCategory? = null
    ) {
        if (_scannerState.value.syncingFileUri != null || _scannerState.value.isBatchSyncing) return
        viewModelScope.launch {
            _scannerState.update {
                it.copy(
                    syncingFileUri = file.uriString,
                    syncProgressText = "Syncing ${file.fileName} to Google Drive..."
                )
            }
            try {
                val deviceId = _scannerState.value.deviceId.ifBlank { foldersStore.getOrCreateDeviceId() }
                val prepared = withTimeout(45_000L) {
                    scanner.readAndCompressSave(file.uriString)
                }
                if (prepared.isFailure) {
                    val msg = prepared.exceptionOrNull()?.localizedMessage ?: "Failed to read save file."
                    _scannerState.update { it.copy(statusBanner = msg) }
                    return@launch
                }

                val finalFile = file.copy(
                    inferredGameTitle = customGameTitle?.trim()?.takeIf { it.isNotBlank() }?.take(100)
                        ?: file.inferredGameTitle,
                    inferredCategory = customCategory ?: file.inferredCategory
                )

                val result = withTimeout(90_000L) {
                    repository.uploadSaveSnapshot(
                        discovered = finalFile,
                        payload = prepared.getOrThrow(),
                        deviceId = deviceId,
                        syncNote = syncNote
                    )
                }

                if (result.isSuccess) {
                    _scannerState.update {
                        it.copy(
                            isDriveConnected = true,
                            statusBanner = "Synced ${file.fileName} to Google Drive (${SaveFileScanner.formatByteSize(prepared.getOrThrow().compressedBytes)} compressed)"
                        )
                    }
                } else {
                    val err = result.exceptionOrNull()
                    if (!handleDriveConsentOrError(err) {
                            uploadDiscoveredSave(file, customGameTitle, syncNote, customCategory)
                        }
                    ) {
                        _scannerState.update {
                            it.copy(statusBanner = err?.localizedMessage ?: "Google Drive upload failed.")
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                _scannerState.update {
                    it.copy(statusBanner = "Sync timed out for ${file.fileName}. Check your connection and try again.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!handleDriveConsentOrError(e) {
                        uploadDiscoveredSave(file, customGameTitle, syncNote, customCategory)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = e.localizedMessage ?: "Google Drive upload failed.")
                    }
                }
            } finally {
                _scannerState.update { it.copy(syncingFileUri = null, syncProgressText = null) }
            }
        }
    }

    fun syncDiscoveredGroup(files: List<DiscoveredSaveFile>) {
        if (files.isEmpty() || _scannerState.value.isBatchSyncing || _scannerState.value.syncingFileUri != null) return
        viewModelScope.launch {
            _scannerState.update {
                it.copy(
                    isBatchSyncing = true,
                    syncProgressText = "Authorizing Google Drive..."
                )
            }
            try {
                val authCheck = repository.ensureDriveAuthorized()
                if (authCheck.isFailure) {
                    val err = authCheck.exceptionOrNull()
                    if (!handleDriveConsentOrError(err) { syncDiscoveredGroup(files) }) {
                        _scannerState.update {
                            it.copy(
                                statusBanner = err?.localizedMessage
                                    ?: "Unable to connect to Google Drive."
                            )
                        }
                    }
                    return@launch
                }
                _scannerState.update {
                    it.copy(
                        isDriveConnected = true,
                        syncProgressText = "Preparing ${files.size} file(s)..."
                    )
                }

                val deviceId = _scannerState.value.deviceId.ifBlank { foldersStore.getOrCreateDeviceId() }
                val totalFiles = files.size
                val prepDone = AtomicInteger(0)
                val prepSemaphore = Semaphore(4)
                val preparedPairs = coroutineScope {
                    files.map { file ->
                        async(Dispatchers.IO) {
                            prepSemaphore.withPermit {
                                val payload = runCatching {
                                    withTimeout(45_000L) {
                                        scanner.readAndCompressSave(file.uriString)
                                    }.getOrNull()
                                }.getOrNull()
                                val completed = prepDone.incrementAndGet()
                                _scannerState.update {
                                    it.copy(syncProgressText = "Preparing $completed / $totalFiles: ${file.fileName}")
                                }
                                if (payload != null) file to payload else null
                            }
                        }
                    }.awaitAll()
                }

                val validPairs = preparedPairs.filterNotNull()
                var failCount = totalFiles - validPairs.size
                var uploadedCount = 0
                var skippedCount = 0

                if (validPairs.isNotEmpty()) {
                    val groupedByGame = validPairs.groupBy { (file, _) ->
                        VaultRepository.buildSafeGameId(
                            file.inferredGameTitle.trim().take(100).ifBlank { "Game Saves" }
                        )
                    }
                    val syncDone = AtomicInteger(0)
                    val validTotal = validPairs.size

                    for ((_, groupItems) in groupedByGame) {
                        val gameTitle = groupItems.first().first.inferredGameTitle
                        _scannerState.update {
                            it.copy(
                                syncProgressText = "Syncing $gameTitle (${syncDone.get()} / $validTotal)..."
                            )
                        }
                        try {
                            val res = withTimeout(180_000L) {
                                repository.uploadGameBatch(
                                    items = groupItems,
                                    deviceId = deviceId,
                                    onItemCompleted = {
                                        val done = syncDone.incrementAndGet()
                                        _scannerState.update {
                                            it.copy(syncProgressText = "Syncing $done / $validTotal: $gameTitle")
                                        }
                                    }
                                )
                            }
                            if (res.isSuccess) {
                                val batchResult = res.getOrThrow()
                                uploadedCount += batchResult.uploadedCount
                                skippedCount += batchResult.skippedCount
                                failCount += batchResult.failedCount
                            } else {
                                val err = res.exceptionOrNull()
                                if (handleDriveConsentOrError(err) { syncDiscoveredGroup(files) }) {
                                    return@launch
                                }
                                failCount += groupItems.size
                            }
                        } catch (_: TimeoutCancellationException) {
                            failCount += groupItems.size
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (handleDriveConsentOrError(e) { syncDiscoveredGroup(files) }) {
                                return@launch
                            }
                            failCount += groupItems.size
                        }
                    }
                }

                val summaryMessage = when {
                    failCount == 0 && uploadedCount == 0 && skippedCount > 0 ->
                        "All $skippedCount save file(s) already up to date in Google Drive."
                    failCount == 0 && skippedCount > 0 ->
                        "Synced $uploadedCount file(s) to Google Drive ($skippedCount unchanged)."
                    failCount == 0 ->
                        "Synced $uploadedCount save file(s) to Google Drive."
                    else ->
                        "Synced $uploadedCount, $skippedCount unchanged, $failCount failed."
                }
                _scannerState.update { it.copy(statusBanner = summaryMessage) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!handleDriveConsentOrError(e) { syncDiscoveredGroup(files) }) {
                    _scannerState.update {
                        it.copy(statusBanner = e.localizedMessage ?: "Batch sync stopped unexpectedly.")
                    }
                }
            } finally {
                _scannerState.update { it.copy(isBatchSyncing = false, syncProgressText = null) }
            }
        }
    }

    fun syncAllDiscoveredSaves() {
        syncDiscoveredGroup(_scannerState.value.discoveredSaves)
    }

    fun restoreSaveToLinkedTree(
        gameId: String,
        save: CloudSaveFile,
        targetTreeUri: Uri,
        targetSubdirPrefix: String? = null
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id) }
            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        restoreSaveToLinkedTree(gameId, save, targetTreeUri, targetSubdirPrefix)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val writeResult = scanner.writeBytesToTree(
                treeUriString = targetTreeUri.toString(),
                relativePath = save.relativePath,
                fileName = save.fileName,
                bytes = bytesResult.getOrThrow(),
                targetSubdirPrefix = targetSubdirPrefix
            )
            _scannerState.update {
                it.copy(
                    restoringSaveId = null,
                    statusBanner = writeResult.fold(
                        onSuccess = { "Restored ${save.fileName} (SHA-256 verified) to folder." },
                        onFailure = { err -> err.localizedMessage ?: "Unable to write file to folder." }
                    )
                )
            }
            if (writeResult.isSuccess) {
                val matchedGame = (gamesState.value as? UiState.Success)?.data?.firstOrNull { it.id == gameId }
                refreshScannerAfterRestore(listOfNotNull(matchedGame))
            }
        }
    }

    fun showStatusMessage(message: String) {
        _scannerState.update { it.copy(statusBanner = message) }
    }

    fun prepareSaveForExternalApp(
        gameId: String,
        save: CloudSaveFile,
        onReady: (uri: Uri, fileName: String, mimeType: String) -> Unit
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id) }
            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        prepareSaveForExternalApp(gameId, save, onReady)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val uriResult = scanner.prepareExternalRestoreUri(save.fileName, bytesResult.getOrThrow())
            _scannerState.update { it.copy(restoringSaveId = null) }
            uriResult.fold(
                onSuccess = { uri ->
                    onReady(uri, save.fileName, SaveFileScanner.guessMimeType(save.fileName))
                },
                onFailure = { err ->
                    _scannerState.update {
                        it.copy(statusBanner = err.localizedMessage ?: "Unable to prepare save file for external app.")
                    }
                }
            )
        }
    }

    fun stageSaveForExternalFileManager(
        context: Context,
        gameId: String,
        save: CloudSaveFile,
        gameTitle: String,
        onStaged: (stagedPath: String) -> Unit
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id) }
            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        stageSaveForExternalFileManager(context, gameId, save, gameTitle, onStaged)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val bytes = bytesResult.getOrThrow()
            val safeGameDir = gameTitle.trim()
                .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
                .take(48)
                .ifBlank { "Saves" }
            val hubStaged = scanner.writeBytesToGinxHub(
                hubTreeUriString = _scannerState.value.ginxHubTreeUri,
                targetSubdir = "${SaveFileScanner.GINX_RESTORED_DIR_NAME}/$safeGameDir",
                relativePath = save.relativePath,
                fileName = save.fileName,
                bytes = bytes
            )
            if (hubStaged.isSuccess) {
                _scannerState.update { it.copy(restoringSaveId = null) }
                onStaged(hubStaged.getOrThrow())
                return@launch
            }

            val stagedResult = ExternalAppHelper.stageFileForExternalFileManager(
                context = context,
                gameTitle = gameTitle,
                fileName = save.fileName,
                bytes = bytes
            )
            _scannerState.update { it.copy(restoringSaveId = null) }
            stagedResult.fold(
                onSuccess = { path -> onStaged(path) },
                onFailure = { err ->
                    _scannerState.update {
                        it.copy(statusBanner = err.localizedMessage ?: "Unable to stage save file.")
                    }
                }
            )
        }
    }

    fun exportSaveToDocumentUri(
        gameId: String,
        save: CloudSaveFile,
        destinationUri: Uri
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id) }
            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        exportSaveToDocumentUri(gameId, save, destinationUri)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val writeResult = scanner.writeBytesToDocumentUri(destinationUri, bytesResult.getOrThrow())
            _scannerState.update {
                it.copy(
                    restoringSaveId = null,
                    statusBanner = writeResult.fold(
                        onSuccess = { "Exported ${save.fileName} (SHA-256 verified)." },
                        onFailure = { err -> err.localizedMessage ?: "Export failed." }
                    )
                )
            }
        }
    }

    fun resolveDestinationFolderForGame(game: CloudGame?): String {
        val resolvedGame = game ?: CloudGame(gameTitle = "Saves", folderLabel = "Saves")
        return scanner.resolveDeviceRelativeDestination(resolvedGame, _scannerState.value.linkedFolders)
    }

    fun buildInitialTreeUriForPath(relativePath: String?): Uri? {
        return relativePath?.let { scanner.buildInitialDocumentTreeUri(it) }
    }

    fun restoreSingleSaveAutoOrStage(
        context: Context,
        game: CloudGame?,
        gameId: String,
        save: CloudSaveFile,
        onNeedsManualPlacement: (extractedFilePath: String, destinationFolder: String) -> Unit
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id) }
            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        restoreSingleSaveAutoOrStage(context, game, gameId, save, onNeedsManualPlacement)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val bytes = bytesResult.getOrThrow()
            val linkedFolders = _scannerState.value.linkedFolders
            val hubTreeUri = _scannerState.value.ginxHubTreeUri
            val restoreMode = _scannerState.value.ginxHubRestoreMode
            val hasLinkedPath = game?.let { hasLinkedSavePath(it, linkedFolders) } ?: false
            val originalDest = if (hasLinkedPath) {
                game?.let { scanner.resolveOriginalDeviceDestination(it, linkedFolders) }
            } else {
                null
            }
            val appSubdir = game?.let { scanner.resolveGinxHubAppFolderName(it) } ?: "Saves"
            val hubTargetSubdir = if (hasLinkedPath) appSubdir else "Restored"
            val destFolder = if (hasLinkedPath) {
                originalDest ?: "${SaveFileScanner.GINX_HUB_REL_PATH}/$appSubdir"
            } else {
                "${SaveFileScanner.GINX_HUB_REL_PATH}/Restored"
            }

            if (restoreMode == LinkedFoldersStore.RESTORE_MODE_HUB_ONLY) {
                val hubWrite = scanner.writeBytesToGinxHub(
                    hubTreeUriString = hubTreeUri,
                    targetSubdir = hubTargetSubdir,
                    relativePath = save.relativePath,
                    fileName = save.fileName,
                    bytes = bytes
                )
                if (hubWrite.isSuccess) {
                    _scannerState.update {
                        it.copy(
                            restoringSaveId = null,
                            statusBanner = if (hasLinkedPath) {
                                "Restored ${save.fileName} to Documents/Ginx/$appSubdir."
                            } else {
                                "Restored ${save.fileName} to Documents/Ginx/Restored because this game's save path isn't linked in Find Saves."
                            }
                        )
                    }
                    refreshScannerAfterRestore(listOfNotNull(game))
                    return@launch
                }
            }

            val safMatch = if (hasLinkedPath) findBestSafTarget(game) else null
            if (safMatch != null) {
                val safWrite = scanner.writeBytesToTree(
                    treeUriString = safMatch.folder.uriString,
                    relativePath = save.relativePath,
                    fileName = save.fileName,
                    bytes = bytes,
                    targetSubdirPrefix = safMatch.subdirPrefix
                )
                if (safWrite.isSuccess) {
                    _scannerState.update {
                        it.copy(
                            restoringSaveId = null,
                            statusBanner = "Restored ${save.fileName} (SHA-256 verified) to ${safMatch.folder.displayName}."
                        )
                    }
                    refreshScannerAfterRestore(listOfNotNull(game))
                    return@launch
                }
            }

            if (originalDest != null) {
                val directWrite = scanner.writeBytesToDirectStorage(
                    deviceRelativeDest = originalDest,
                    relativePath = save.relativePath,
                    fileName = save.fileName,
                    bytes = bytes
                )
                if (directWrite.isSuccess) {
                    _scannerState.update {
                        it.copy(
                            restoringSaveId = null,
                            statusBanner = "Restored ${save.fileName} (SHA-256 verified) directly to $originalDest."
                        )
                    }
                    refreshScannerAfterRestore(listOfNotNull(game))
                    return@launch
                }

            } else {
                val hubDirectWrite = scanner.writeBytesToGinxHub(
                    hubTreeUriString = hubTreeUri,
                    targetSubdir = hubTargetSubdir,
                    relativePath = save.relativePath,
                    fileName = save.fileName,
                    bytes = bytes
                )
                if (hubDirectWrite.isSuccess) {
                    _scannerState.update {
                        it.copy(
                            restoringSaveId = null,
                            statusBanner = if (hasLinkedPath) {
                                "Restored ${save.fileName} (SHA-256 verified) to Documents/Ginx/$appSubdir."
                            } else {
                                "Restored ${save.fileName} to Documents/Ginx/Restored because this game's save path isn't linked in Find Saves."
                            }
                        )
                    }
                    refreshScannerAfterRestore(listOfNotNull(game))
                    return@launch
                }
            }

            val entryPath = combineDestAndRelativePath(
                destFolder = destFolder,
                relativePath = save.relativePath.ifBlank { save.fileName }
            )
            val stagedResult = ExternalAppHelper.stageExtractedFileAtDestinationPath(
                context = context,
                destinationRelativePath = entryPath,
                bytes = bytes
            )
            _scannerState.update { it.copy(restoringSaveId = null) }
            stagedResult.fold(
                onSuccess = { extractedPath ->
                    onNeedsManualPlacement(extractedPath, destFolder)
                },
                onFailure = { err ->
                    _scannerState.update {
                        it.copy(statusBanner = err.localizedMessage ?: "Unable to extract save file.")
                    }
                }
            )
        }
    }

    fun findBestSafTarget(game: CloudGame?): SaveFileScanner.SafMatch? {
        if (game == null) return null
        return scanner.resolveBestSafTargetFolder(game, _scannerState.value.linkedFolders)
    }

    private fun hasLinkedSavePath(
        game: CloudGame,
        linkedFolders: List<LinkedFolder>
    ): Boolean {
        val packageHint = game.packageHint?.takeIf { it.isNotBlank() }
        val explorerPathLinked = linkedFolders.any { folder ->
            !folder.isSafTree &&
                folder.explorerPathHint.isNotBlank() &&
                (
                    folder.displayName.equals(game.gameTitle, ignoreCase = true) ||
                        (!packageHint.isNullOrBlank() &&
                            folder.explorerPackageHint.equals(packageHint, ignoreCase = true))
                )
        }
        return explorerPathLinked || scanner.resolveBestSafTargetFolder(game, linkedFolders) != null
    }

    fun linkFolderAndRestoreSingleSave(
        game: CloudGame?,
        gameId: String,
        save: CloudSaveFile,
        targetTreeUri: Uri
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = save.id, manualScanPrompt = null) }
            val displayName = scanner.resolveTreeDisplayName(targetTreeUri)
            foldersStore.addLinkedFolder(targetTreeUri.toString(), displayName)
            val updatedFolders = foldersStore.linkedFoldersFlow.first()
            _scannerState.update { it.copy(linkedFolders = updatedFolders) }

            val bytesResult = repository.downloadAndVerifySave(currentUserId, gameId, save, scanner)
            if (bytesResult.isFailure) {
                val err = bytesResult.exceptionOrNull()
                _scannerState.update { it.copy(restoringSaveId = null) }
                if (!handleDriveConsentOrError(err) {
                        linkFolderAndRestoreSingleSave(game, gameId, save, targetTreeUri)
                    }
                ) {
                    _scannerState.update {
                        it.copy(statusBanner = err?.localizedMessage ?: "Download or verification failed.")
                    }
                }
                return@launch
            }

            val safMatch = game?.let { scanner.resolveBestSafTargetFolder(it, updatedFolders) }
            val subdirPrefix = if (safMatch?.folder?.uriString == targetTreeUri.toString()) {
                safMatch.subdirPrefix
            } else {
                null
            }
            val writeResult = scanner.writeBytesToTree(
                treeUriString = targetTreeUri.toString(),
                relativePath = save.relativePath,
                fileName = save.fileName,
                bytes = bytesResult.getOrThrow(),
                targetSubdirPrefix = subdirPrefix
            )
            _scannerState.update {
                it.copy(
                    restoringSaveId = null,
                    statusBanner = writeResult.fold(
                        onSuccess = { "Restored ${save.fileName} (SHA-256 verified) to $displayName." },
                        onFailure = { err -> err.localizedMessage ?: "Unable to write file to $displayName." }
                    )
                )
            }
            if (writeResult.isSuccess) {
                refreshScannerAfterRestore(listOfNotNull(game))
            }
        }
    }

    fun linkFolderAndRestoreAllForGame(
        context: Context,
        game: CloudGame?,
        gameId: String,
        saves: List<CloudSaveFile>,
        targetTreeUri: Uri,
        onComplete: (RestoreAllSummary) -> Unit
    ) {
        if (saves.isEmpty()) return
        val resolvedGame = game ?: CloudGame(
            id = gameId,
            userId = currentUserId,
            gameTitle = "App Saves",
            folderLabel = "App Saves"
        )
        viewModelScope.launch {
            _scannerState.update {
                it.copy(
                    restoringSaveId = "bundle_$gameId",
                    isRestoringAll = true,
                    manualScanPrompt = null
                )
            }
            val displayName = scanner.resolveTreeDisplayName(targetTreeUri)
            foldersStore.addLinkedFolder(targetTreeUri.toString(), displayName)
            val updatedFolders = foldersStore.linkedFoldersFlow.first()
            _scannerState.update { it.copy(linkedFolders = updatedFolders) }

            val summary = executeRestoreAllForGames(
                context = context,
                gameSavesList = listOf(resolvedGame to saves),
                bundleTitle = resolvedGame.gameTitle,
                preferSafPlacement = true,
                overrideLinkedFolders = updatedFolders,
                explicitTargetTreeUri = targetTreeUri,
                onConsentNeeded = {
                    linkFolderAndRestoreAllForGame(context, game, gameId, saves, targetTreeUri, onComplete)
                }
            )
            _scannerState.update { it.copy(restoringSaveId = null, isRestoringAll = false) }
            if (summary != null) onComplete(summary)
        }
    }

    fun restoreAllForGame(
        context: Context,
        game: CloudGame?,
        gameId: String,
        saves: List<CloudSaveFile>,
        onComplete: (RestoreAllSummary) -> Unit
    ) {
        if (saves.isEmpty()) return
        val resolvedGame = game ?: CloudGame(
            id = gameId,
            userId = currentUserId,
            gameTitle = "App Saves",
            folderLabel = "App Saves"
        )
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = "bundle_$gameId", isRestoringAll = true) }
            val summary = executeRestoreAllForGames(
                context = context,
                gameSavesList = listOf(resolvedGame to saves),
                bundleTitle = resolvedGame.gameTitle,
                preferSafPlacement = true,
                onConsentNeeded = {
                    restoreAllForGame(context, game, gameId, saves, onComplete)
                }
            )
            _scannerState.update { it.copy(restoringSaveId = null, isRestoringAll = false) }
            if (summary != null) onComplete(summary)
        }
    }

    fun linkFolderAndRestoreAllVaultData(
        context: Context,
        treeUri: Uri,
        games: List<CloudGame>,
        onComplete: (RestoreAllSummary) -> Unit
    ) {
        if (games.isEmpty()) return
        viewModelScope.launch {
            _scannerState.update {
                it.copy(
                    isRestoringAll = true,
                    restoringSaveId = "restore_all_vault",
                    manualScanPrompt = null
                )
            }
            val displayName = scanner.resolveTreeDisplayName(treeUri)
            foldersStore.addLinkedFolder(treeUri.toString(), displayName)
            val updatedFolders = foldersStore.linkedFoldersFlow.first()
            _scannerState.update { it.copy(linkedFolders = updatedFolders) }

            val pairs = mutableListOf<Pair<CloudGame, List<CloudSaveFile>>>()
            var fetchFailures = 0
            for (game in games) {
                val res = repository.fetchSavesForGameOnce(currentUserId, game.id)
                val list = res.getOrNull()
                if (list == null) {
                    fetchFailures++
                } else if (list.isNotEmpty()) {
                    pairs.add(game to list)
                }
            }
            if (pairs.isEmpty()) {
                _scannerState.update {
                    it.copy(
                        isRestoringAll = false,
                        restoringSaveId = null,
                        statusBanner = if (fetchFailures > 0) "Failed to fetch saves from cloud." else "No saves found in Vault."
                    )
                }
                return@launch
            }
            val summary = executeRestoreAllForGames(
                context = context,
                gameSavesList = pairs,
                bundleTitle = "All_Vault_Data",
                preferSafPlacement = true,
                initialFailedCount = fetchFailures,
                overrideLinkedFolders = updatedFolders,
                explicitTargetTreeUri = if (pairs.size == 1) treeUri else null,
                onConsentNeeded = {
                    linkFolderAndRestoreAllVaultData(context, treeUri, games, onComplete)
                }
            )
            _scannerState.update { it.copy(isRestoringAll = false, restoringSaveId = null) }
            if (summary != null) onComplete(summary)
        }
    }

    fun restoreAllVaultData(
        context: Context,
        games: List<CloudGame>,
        onComplete: (RestoreAllSummary) -> Unit
    ) {
        if (games.isEmpty()) return
        viewModelScope.launch {
            _scannerState.update { it.copy(isRestoringAll = true, restoringSaveId = "restore_all_vault") }
            val pairs = mutableListOf<Pair<CloudGame, List<CloudSaveFile>>>()
            var fetchFailures = 0
            for (game in games) {
                val res = repository.fetchSavesForGameOnce(currentUserId, game.id)
                val list = res.getOrNull()
                if (list == null) {
                    fetchFailures++
                } else if (list.isNotEmpty()) {
                    pairs.add(game to list)
                }
            }
            if (pairs.isEmpty()) {
                _scannerState.update {
                    it.copy(
                        isRestoringAll = false,
                        restoringSaveId = null,
                        statusBanner = if (fetchFailures > 0) "Failed to fetch saves from cloud." else "No saves found in Vault."
                    )
                }
                return@launch
            }
            val summary = executeRestoreAllForGames(
                context = context,
                gameSavesList = pairs,
                bundleTitle = "All_Vault_Data",
                preferSafPlacement = true,
                initialFailedCount = fetchFailures,
                onConsentNeeded = {
                    restoreAllVaultData(context, games, onComplete)
                }
            )
            _scannerState.update { it.copy(isRestoringAll = false, restoringSaveId = null) }
            if (summary != null) onComplete(summary)
        }
    }

    private suspend fun executeRestoreAllForGames(
        context: Context,
        gameSavesList: List<Pair<CloudGame, List<CloudSaveFile>>>,
        bundleTitle: String,
        preferSafPlacement: Boolean,
        initialFailedCount: Int = 0,
        overrideLinkedFolders: List<LinkedFolder>? = null,
        explicitTargetTreeUri: Uri? = null,
        onConsentNeeded: () -> Unit = {}
    ): RestoreAllSummary? {
        val usesDrive = gameSavesList.any { (_, saves) ->
            saves.any { !it.driveFileId.isNullOrBlank() }
        }
        if (usesDrive) {
            val authRes = repository.ensureDriveAuthorized()
            if (authRes.isFailure) {
                val err = authRes.exceptionOrNull()
                if (handleDriveConsentOrError(err, onConsentNeeded)) {
                    return null
                }
                _scannerState.update {
                    it.copy(statusBanner = err?.localizedMessage ?: "Google Drive authorization failed.")
                }
                return null
            }
            _scannerState.update { it.copy(isDriveConnected = true) }
        }

        ExternalAppHelper.clearAutoExtractedStaging(context)

        val linkedFolders = overrideLinkedFolders ?: _scannerState.value.linkedFolders
        val hubTreeUri = _scannerState.value.ginxHubTreeUri
        val restoreMode = _scannerState.value.ginxHubRestoreMode
        val hubOnlyMode = restoreMode == LinkedFoldersStore.RESTORE_MODE_HUB_ONLY

        var directPlacedCount = 0
        val directMatchedApps = mutableListOf<String>()
        val extractedApps = LinkedHashMap<String, String>()
        var extractedFilesCount = 0
        var usedPrivateStaging = false
        var failedCount = initialFailedCount

        val downloadSem = Semaphore(4)

        for ((game, rawSaves) in gameSavesList) {
            val latestByPath = rawSaves
                .sortedByDescending { it.updatedAt?.seconds ?: it.createdAt?.seconds ?: it.localModifiedAtMs }
                .distinctBy { (it.relativePath.ifBlank { it.fileName }).lowercase() }

            val hasExplicitLinkedTarget = explicitTargetTreeUri != null &&
                linkedFolders.any { it.uriString == explicitTargetTreeUri.toString() }
            val hasLinkedPath = hasExplicitLinkedTarget || hasLinkedSavePath(game, linkedFolders)
            val safMatch = if (hasLinkedPath && !hubOnlyMode && preferSafPlacement) {
                scanner.resolveBestSafTargetFolder(game, linkedFolders)
                    ?: if (hasExplicitLinkedTarget && gameSavesList.size == 1) {
                        val uriStr = explicitTargetTreeUri!!.toString()
                        val explicitFolder = linkedFolders.firstOrNull { it.uriString == uriStr }
                            ?: LinkedFolder(
                                uriString = uriStr,
                                displayName = scanner.resolveTreeDisplayName(explicitTargetTreeUri),
                                linkedAtMs = System.currentTimeMillis()
                            )
                        SaveFileScanner.SafMatch(explicitFolder, null)
                    } else {
                        null
                    }
            } else {
                null
            }
            val originalDest = if (hasLinkedPath) {
                scanner.resolveOriginalDeviceDestination(game, linkedFolders)
            } else {
                null
            }
            val ginxAppSubdir = scanner.resolveGinxHubAppFolderName(game)
            val hubTargetSubdir = if (hasLinkedPath) ginxAppSubdir else "Restored"
            val deviceDestFolder = if (hasLinkedPath) {
                originalDest ?: "${SaveFileScanner.GINX_HUB_REL_PATH}/$ginxAppSubdir"
            } else {
                "${SaveFileScanner.GINX_HUB_REL_PATH}/Restored"
            }

            var appPlacedDirectlyAny = false
            var appExtractedAny = false
            var appPlacedIntoHubFallback = false

            val downloadedSaves = try {
                coroutineScope {
                    latestByPath.map { save ->
                        async(Dispatchers.IO) {
                            downloadSem.withPermit {
                                val res = repository.downloadAndVerifySave(currentUserId, game.id, save, scanner)
                                val err = res.exceptionOrNull()
                                if (err is DriveConsentRequiredException) {
                                    throw err
                                }
                                save to res.getOrNull()
                            }
                        }
                    }.awaitAll()
                }
            } catch (e: DriveConsentRequiredException) {
                handleDriveConsentOrError(e, onConsentNeeded)
                return null
            }

            for ((save, bytes) in downloadedSaves) {
                if (bytes == null) {
                    failedCount++
                    continue
                }

                var placedDirectly = false
                if (hubOnlyMode) {
                    val hubWrite = scanner.writeBytesToGinxHub(
                        hubTreeUriString = hubTreeUri,
                        targetSubdir = hubTargetSubdir,
                        relativePath = save.relativePath,
                        fileName = save.fileName,
                        bytes = bytes
                    )
                    if (hubWrite.isSuccess) {
                        directPlacedCount++
                        appPlacedDirectlyAny = true
                        placedDirectly = true
                    }
                } else {
                    if (safMatch != null) {
                        val writeRes = scanner.writeBytesToTree(
                            treeUriString = safMatch.folder.uriString,
                            relativePath = save.relativePath,
                            fileName = save.fileName,
                            bytes = bytes,
                            targetSubdirPrefix = safMatch.subdirPrefix
                        )
                        if (writeRes.isSuccess) {
                            directPlacedCount++
                            appPlacedDirectlyAny = true
                            placedDirectly = true
                        }
                    }

                    if (!placedDirectly && originalDest != null) {
                        val directWrite = scanner.writeBytesToDirectStorage(
                            deviceRelativeDest = originalDest,
                            relativePath = save.relativePath,
                            fileName = save.fileName,
                            bytes = bytes
                        )
                        if (directWrite.isSuccess) {
                            directPlacedCount++
                            appPlacedDirectlyAny = true
                            placedDirectly = true
                        }
                    }

                    if (!placedDirectly && originalDest == null) {
                        val hubDirectWrite = scanner.writeBytesToGinxHub(
                            hubTreeUriString = hubTreeUri,
                            targetSubdir = hubTargetSubdir,
                            relativePath = save.relativePath,
                            fileName = save.fileName,
                            bytes = bytes
                        )
                        if (hubDirectWrite.isSuccess) {
                            directPlacedCount++
                            appPlacedDirectlyAny = true
                            appPlacedIntoHubFallback = true
                            placedDirectly = true
                        }
                    }
                }

                if (!placedDirectly) {
                    val hubFallback = if (originalDest == null) {
                        scanner.writeBytesToGinxHub(
                            hubTreeUriString = hubTreeUri,
                            targetSubdir = hubTargetSubdir,
                            relativePath = save.relativePath,
                            fileName = save.fileName,
                            bytes = bytes
                        )
                    } else {
                        null
                    }
                    if (hubFallback?.isSuccess == true) {
                        extractedFilesCount++
                        appExtractedAny = true
                        appPlacedIntoHubFallback = true
                    } else {
                        val entryPath = combineDestAndRelativePath(
                            destFolder = deviceDestFolder,
                            relativePath = save.relativePath.ifBlank { save.fileName }
                        )
                        val extracted = ExternalAppHelper.stageExtractedFileAtDestinationPath(
                            context = context,
                            destinationRelativePath = entryPath,
                            bytes = bytes
                        )
                        if (extracted.isSuccess) {
                            extractedFilesCount++
                            appExtractedAny = true
                            usedPrivateStaging = true
                        } else {
                            failedCount++
                        }
                    }
                }
            }

            if (appPlacedDirectlyAny) {
                val label = if (!hasLinkedPath) {
                    "${game.gameTitle} (Documents/Ginx/Restored — not linked in Find Saves)"
                } else if (hubOnlyMode || appPlacedIntoHubFallback) {
                    "${game.gameTitle} (Documents/Ginx/$ginxAppSubdir)"
                } else {
                    game.gameTitle
                }
                directMatchedApps.add(label)
            }
            if (appExtractedAny) {
                extractedApps[game.gameTitle] = deviceDestFolder
            }
        }

        val extractedRootPath = when {
            extractedFilesCount <= 0 -> null
            else -> ExternalAppHelper.getExtractedRootPath(context)
        }
        if (directPlacedCount > 0 && extractedFilesCount == 0 && failedCount == 0) {
            val destLabel = if (hubOnlyMode) "Documents/Ginx" else "destination folders"
            _scannerState.update {
                it.copy(
                    statusBanner = "Auto-extracted $directPlacedCount file(s) for $bundleTitle directly to $destLabel."
                )
            }
        }
        if (directPlacedCount > 0 || extractedFilesCount > 0) {
            refreshScannerAfterRestore(gameSavesList.map { it.first })
        }

        return RestoreAllSummary(
            directPlacedFiles = directPlacedCount,
            directMatchedApps = directMatchedApps,
            extractedToFoldersFiles = extractedFilesCount,
            extractedApps = extractedApps.entries.map { it.key to it.value },
            extractedRootPath = extractedRootPath,
            primaryDestinationHint = extractedApps.values.firstOrNull(),
            failedCount = failedCount
        )
    }

    private fun combineDestAndRelativePath(destFolder: String, relativePath: String): String {
        val cleanDest = destFolder.replace('\\', '/').trim('/')
        val cleanRel = relativePath.replace('\\', '/').trim('/')
        if (cleanDest.isBlank()) return cleanRel
        val destLast = cleanDest.substringAfterLast('/')
        val relFirst = cleanRel.substringBefore('/')
        val trimmedRel = if (cleanRel.contains('/') && relFirst.equals(destLast, ignoreCase = true)) {
            cleanRel.substringAfter('/')
        } else {
            cleanRel
        }
        return "$cleanDest/$trimmedRel"
    }

    fun mergeGameInto(
        sourceGameId: String,
        targetGame: CloudGame?,
        newTitle: String,
        onMerged: (targetGameId: String) -> Unit
    ) {
        viewModelScope.launch {
            _scannerState.update { it.copy(restoringSaveId = "merge_$sourceGameId") }
            val res = repository.moveSavesToGame(sourceGameId, targetGame, newTitle)
            _scannerState.update { state ->
                state.copy(
                    restoringSaveId = null,
                    statusBanner = res.fold(
                        onSuccess = { "Unified saves under \"${targetGame?.gameTitle ?: newTitle}\"." },
                        onFailure = { err -> err.localizedMessage ?: "Failed to move saves." }
                    )
                )
            }
            res.onSuccess { targetId -> onMerged(targetId) }
        }
    }

    fun deleteSaveSnapshot(gameId: String, save: CloudSaveFile) {
        viewModelScope.launch {
            val res = repository.deleteSaveSnapshot(gameId, save)
            _scannerState.update {
                it.copy(
                    statusBanner = res.fold(
                        onSuccess = { "Deleted snapshot ${save.fileName}" },
                        onFailure = { err -> err.localizedMessage ?: "Delete failed." }
                    )
                )
            }
        }
    }

    fun deleteCloudGame(gameId: String, title: String) {
        viewModelScope.launch {
            val res = repository.deleteCloudGame(gameId)
            _scannerState.update {
                it.copy(
                    statusBanner = res.fold(
                        onSuccess = { "Removed \"$title\" from cloud vault." },
                        onFailure = { err -> err.localizedMessage ?: "Failed to remove game." }
                    )
                )
            }
        }
    }

    fun updateCloudGameCategory(gameId: String, category: GameCategory) {
        viewModelScope.launch {
            val res = repository.updateGameCategory(gameId, category)
            _scannerState.update {
                it.copy(
                    statusBanner = res.fold(
                        onSuccess = { "Updated category to ${category.displayLabel}" },
                        onFailure = { err -> err.localizedMessage ?: "Failed to update category." }
                    )
                )
            }
        }
    }

    fun deleteSyncedDevice(deviceId: String, deviceName: String) {
        if (deviceId == _scannerState.value.deviceId) return
        viewModelScope.launch {
            val res = repository.deleteDevice(deviceId)
            _scannerState.update {
                it.copy(
                    statusBanner = res.fold(
                        onSuccess = { "Removed \"$deviceName\" from synced devices." },
                        onFailure = { err -> err.localizedMessage ?: "Failed to remove device." }
                    )
                )
            }
        }
    }

    private companion object {
        const val TAG = "VaultViewModel"
        const val STOP_TIMEOUT_MILLIS = 5000L
    }
}

package com.example.data.local

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.model.DiscoveredSaveFile
import com.example.data.remote.VaultRepository
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

class AutoSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = executionMutex.withLock {
        runAutoSync()
    }

    private suspend fun runAutoSync(): Result {
        val store = LinkedFoldersStore(applicationContext)
        if (!store.isAutoSyncEnabled()) return Result.success()
        val enabledForUser = store.getAutoSyncUserId()
        if (enabledForUser.isBlank() || FirebaseAuth.getInstance().currentUser?.uid != enabledForUser) {
            store.setAutoSyncStatus("Waiting for the account that enabled Auto Sync")
            return Result.success()
        }

        return try {
            val folders = store.linkedFoldersFlow.first()
                .filter { it.isSafTree || it.explorerPathHint.isNotBlank() }
            val hubTreeUri = store.ginxHubTreeUriFlow.first()
            if (folders.isEmpty() && hubTreeUri.isNullOrBlank()) {
                store.setAutoSyncStatus("No linked folders")
                return Result.success()
            }

            AutoSyncMonitorService.updateNotification(applicationContext, "Background save check started")
            val scanner = SaveFileScanner(applicationContext)
            val firstSnapshot = scanFolders(scanner, folders, hubTreeUri)
            val firstScan = firstSnapshot.files
            if (firstScan.isEmpty()) {
                if (firstSnapshot.blockedFolders > 0) {
                    store.setAutoSyncStatus("Access unavailable for ${firstSnapshot.blockedFolders} linked folder(s)")
                    return Result.success()
                }
                if (!store.isAutoSyncBaselineReady()) {
                    store.setAutoSyncBaseline(emptyMap(), createdAtMs = 0L)
                } else {
                    store.updateAutoSyncBaseline(emptyMap(), System.currentTimeMillis())
                }
                store.setAutoSyncStatus("Watching linked saves | Found 0; stable 0; hashed 0; changed 0")
                return Result.success()
            }

            if (!store.isAutoSyncBaselineReady()) {
                store.setAutoSyncStatus("Recording existing saves…")
                val baselineResult = readHashes(scanner, firstScan)
                store.setAutoSyncBaseline(baselineResult.hashes)
                store.setAutoSyncStatus(
                    when {
                        baselineResult.readFailures > 0 ->
                            "Couldn't read ${baselineResult.readFailures} save(s); check linked-folder access"
                        firstSnapshot.blockedFolders > 0 ->
                            "Starting versions recorded; some folders need access"
                        else -> "Starting versions recorded"
                    }
                )
                return Result.success()
            }

            val previousStatus = store.autoSyncStateFlow.first().status
            store.setAutoSyncStatus("Checking linked saves…")
            delay(2_000L)
            val secondSnapshot = scanFolders(scanner, folders, hubTreeUri)
            val stableByUri = secondSnapshot.files.associateBy { it.uriString }
            val stableFiles = firstScan.filter { old ->
                val current = stableByUri[old.uriString]
                current != null &&
                    current.sizeBytes == old.sizeBytes &&
                    current.lastModifiedMs == old.lastModifiedMs
            }

            val baseline = store.getAutoSyncBaseline().toMutableMap()
            val baselineCreatedAt = store.getAutoSyncBaselineCreatedAt()
            val changed = mutableListOf<Pair<DiscoveredSaveFile, PreparedSavePayload>>()
            val changedHashes = linkedMapOf<String, String>()
            val newlySeenOldFiles = linkedMapOf<String, String>()
            var readFailures = 0
            var hashesChecked = 0

            for (file in stableFiles) {
                val readResult = scanner.readAndCompressSave(file.uriString)
                if (readResult.isFailure) {
                    readFailures++
                    continue
                }
                val payload = readResult.getOrThrow()
                hashesChecked++
                val previousHash = baseline[file.uriString]
                if (previousHash == null) {
                    if (file.lastModifiedMs > baselineCreatedAt) {
                        changed.add(file to payload)
                        changedHashes[file.uriString] = payload.sha256
                    } else {
                        newlySeenOldFiles[file.uriString] = payload.sha256
                    }
                } else if (!previousHash.equals(payload.sha256, ignoreCase = true)) {
                    changed.add(file to payload)
                    changedHashes[file.uriString] = payload.sha256
                }
            }

            val verificationSnapshot = scanFolders(scanner, folders, hubTreeUri)
            val verificationByUri = verificationSnapshot.files.associateBy { it.uriString }
            val changedBeforeVerification = changed.size
            changed.removeAll { (file, _) ->
                val second = stableByUri[file.uriString]
                val final = verificationByUri[file.uriString]
                second == null || final == null ||
                    second.sizeBytes != final.sizeBytes ||
                    second.lastModifiedMs != final.lastModifiedMs
            }
            val unstableCount = changedBeforeVerification - changed.size
            val diagnosticSummary =
                "Found ${firstScan.size}; stable ${stableFiles.size}; hashed $hashesChecked; changed $changedBeforeVerification"
            changedHashes.keys.retainAll(changed.map { it.first.uriString }.toSet())

            if (newlySeenOldFiles.isNotEmpty()) {
                store.updateAutoSyncBaseline(newlySeenOldFiles)
            }

            if (changed.isEmpty()) {
                val blockedCount = firstSnapshot.blockedFolders + secondSnapshot.blockedFolders + verificationSnapshot.blockedFolders
                AutoSyncMonitorService.updateNotification(
                    applicationContext,
                    when {
                        unstableCount > 0 -> "Save still changing; another check will be attempted"
                        readFailures > 0 -> "Check finished; couldn't read $readFailures save(s)"
                        blockedCount > 0 -> "Check finished; some linked folders need access"
                        else -> "Background check complete; no changes found"
                    }
                )
                if (blockedCount == 0 && unstableCount == 0 && readFailures == 0) {
                    store.updateAutoSyncBaseline(emptyMap(), System.currentTimeMillis())
                }
                store.setAutoSyncStatus(
                    when {
                        readFailures > 0 -> "Couldn't read $readFailures save(s); check linked-folder access | $diagnosticSummary"
                        blockedCount > 0 -> "Some linked folders need access | $diagnosticSummary"
                        unstableCount > 0 -> {
                            if (inputData.getInt("settle_retry", 0) < MAX_SETTLE_RETRIES) {
                                scheduleSettleRetry(applicationContext, inputData.getInt("settle_retry", 0) + 1)
                            }
                            "Waiting for saves to finish writing | $diagnosticSummary"
                        }
                        previousStatus.startsWith("Last upload:") -> previousStatus
                        else -> "Watching linked saves | $diagnosticSummary"
                    }
                )
                return Result.success()
            }

            AutoSyncMonitorService.updateNotification(
                applicationContext,
                "Found ${changed.size} changed save(s); preparing upload…"
            )
            val repository = VaultRepository(applicationContext)
            if (!repository.isDriveAuthorizedSilently()) {
                AutoSyncMonitorService.updateNotification(
                    applicationContext,
                    "Save changes found; waiting for Google Drive authorization"
                )
                store.setAutoSyncStatus("Waiting for your saved Google Drive session")
                return Result.success()
            }

            val deviceId = store.getOrCreateDeviceId()
            val savedOverrides = store.saveGroupOverridesFlow.first()
            val uploadItems = changed.map { (file, payload) ->
                val rawScopeKey = "${file.sourceLabel.trim().lowercase(java.util.Locale.ROOT)}::${file.inferredGameTitle.trim().lowercase(java.util.Locale.ROOT)}"
                val groupOverride = savedOverrides["uri:${file.uriString}"]
                    ?: savedOverrides["scope:$rawScopeKey"]
                if (groupOverride == null) {
                    file to payload
                } else {
                    file.copy(
                        inferredGameTitle = groupOverride.customTitle,
                        sourceLabel = file.sourceLabel.takeIf { it.contains('/') } ?: groupOverride.customTitle
                    ) to payload
                }
            }
            val grouped = uploadItems.groupBy { item ->
                VaultRepository.buildSafeGameId(
                    item.first.inferredGameTitle.trim().take(100).ifBlank { "Game Saves" }
                )
            }
            var uploaded = 0
            var skipped = 0
            var failed = 0
            val successfulHashes = linkedMapOf<String, String>()
            for (group in grouped.values) {
                val result = repository.uploadGameBatch(group, deviceId)
                if (result.isSuccess) {
                    val batch = result.getOrThrow()
                    uploaded += batch.uploadedCount
                    skipped += batch.skippedCount
                    failed += batch.failedCount
                    if (batch.failedCount == 0) {
                        group.forEach { (file, payload) ->
                            changedHashes[file.uriString] = payload.sha256
                            successfulHashes[file.uriString] = payload.sha256
                        }
                    }
                } else {
                    failed += group.size
                }
            }

            if (successfulHashes.isNotEmpty()) {
                store.updateAutoSyncBaseline(successfulHashes)
            }

            AutoSyncMonitorService.updateNotification(
                applicationContext,
                when {
                    failed > 0 -> "Upload needs attention: $failed save(s) failed"
                    uploaded > 0 -> "Upload complete: $uploaded save(s) uploaded"
                    skipped > 0 -> "Upload check complete: $skipped save(s) already matched cloud"
                    else -> "Background upload check complete"
                }
            )
            if (failed == 0) {
                val blockedCount = firstSnapshot.blockedFolders + secondSnapshot.blockedFolders + verificationSnapshot.blockedFolders
                store.updateAutoSyncBaseline(
                    changedHashes,
                    if (blockedCount == 0 && readFailures == 0) System.currentTimeMillis() else null
                )
                store.setAutoSyncStatus(
                    when {
                        readFailures > 0 && uploaded > 0 ->
                            "Uploaded $uploaded; couldn't read $readFailures save(s) | $diagnosticSummary"
                        readFailures > 0 ->
                            "Couldn't read $readFailures save(s); check linked-folder access | $diagnosticSummary"
                        blockedCount > 0 -> "Uploaded $uploaded; some linked folders need access | $diagnosticSummary"
                        uploaded > 0 -> "Last upload: Uploaded $uploaded locally changed save(s) | $diagnosticSummary"
                        skipped > 0 -> "Last upload: Already up to date ($skipped save(s) matched cloud copies) | $diagnosticSummary"
                        else -> "Watching linked saves | $diagnosticSummary"
                    }
                )
            } else {
                store.setAutoSyncStatus(
                    if (readFailures > 0) {
                        "$uploaded uploaded; $failed need attention; couldn't read $readFailures save(s)"
                    } else {
                        "$uploaded uploaded; $failed need attention"
                    }
                )
            }
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AutoSyncMonitorService.updateNotification(
                applicationContext,
                "Background check failed: ${e.localizedMessage ?: "unknown error"}"
            )
            store.setAutoSyncStatus(e.localizedMessage ?: "Auto Sync couldn't complete")
            Result.retry()
        }
    }

    private data class ScanSnapshot(
        val files: List<DiscoveredSaveFile>,
        val blockedFolders: Int
    )

    private suspend fun scanFolders(
        scanner: SaveFileScanner,
        folders: List<com.example.data.model.LinkedFolder>,
        hubTreeUri: String?
    ): ScanSnapshot {
        val found = mutableListOf<DiscoveredSaveFile>()
        var blocked = 0
        for (folder in folders) {
            if (folder.isSafTree) {
                val hasReadGrant = applicationContext.contentResolver.persistedUriPermissions.any {
                    it.uri.toString() == folder.uriString && it.isReadPermission
                }
                if (!hasReadGrant) {
                    blocked++
                    continue
                }
                found.addAll(
                    scanner.scanLinkedFolder(
                        treeUriString = folder.uriString,
                        folderLabel = folder.displayName,
                        includeAllAppData = true
                    )
                )
            } else {
                val outcome = scanner.scanFolderPathDetailed(
                    relativeFolderPath = folder.explorerPathHint,
                    appTitleOverride = folder.displayName,
                    packageHintOverride = folder.explorerPackageHint,
                    linkedFolders = folders,
                    includeAllAppData = true
                )
                found.addAll(outcome.files)
                if (outcome.accessBlocked || outcome.folderNotFound) blocked++
            }
        }
        if (!hubTreeUri.isNullOrBlank()) {
            val hubResult = scanner.scanGinxHub(hubTreeUri, folders)
            found.addAll(hubResult.files)
            if (hubResult.accessBlocked) blocked++
        }
        return ScanSnapshot(found.distinctBy { it.uriString }, blocked)
    }

    private data class ReadHashesResult(
        val hashes: Map<String, String>,
        val readFailures: Int
    )

    private suspend fun readHashes(
        scanner: SaveFileScanner,
        files: List<DiscoveredSaveFile>
    ): ReadHashesResult {
        val result = linkedMapOf<String, String>()
        var readFailures = 0
        for (file in files) {
            val readResult = scanner.readAndCompressSave(file.uriString)
            if (readResult.isFailure) {
                readFailures++
                continue
            }
            result[file.uriString] = readResult.getOrThrow().sha256
        }
        return ReadHashesResult(result, readFailures)
    }

    companion object {
        private val executionMutex = Mutex()
        private const val PERIODIC_WORK_NAME = "ginx_auto_sync_periodic"
        private const val IMMEDIATE_WORK_NAME = "ginx_auto_sync_immediate"
        private const val MAX_SETTLE_RETRIES = 3

        private fun scheduleSettleRetry(context: Context, retry: Int) {
            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setInitialDelay(5, TimeUnit.SECONDS)
                .setInputData(Data.Builder().putInt("settle_retry", retry).build())
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME)
            val immediate = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                immediate
            )
        }

        fun disable(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_WORK_NAME)
        }

        fun checkNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}

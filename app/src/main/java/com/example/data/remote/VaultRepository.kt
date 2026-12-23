package com.example.data.remote

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.R
import com.example.data.local.PreparedSavePayload
import com.example.data.local.SaveFileScanner
import com.example.data.model.CloudGame
import com.example.data.model.CloudSaveFile
import com.example.data.model.DiscoveredSaveFile
import com.example.data.model.GameCategory
import com.example.data.model.SaveChunk
import com.example.data.model.SyncDevice
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.WriteBatch
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import java.util.Locale
import java.util.UUID

data class GameBatchUploadResult(
    val totalCount: Int,
    val uploadedCount: Int,
    val skippedCount: Int,
    val failedCount: Int
)

class VaultRepository(
    private val db: FirebaseFirestore,
    private val driveStorage: GoogleDriveSaveStorage,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        db = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        driveStorage = GoogleDriveSaveStorage(context.applicationContext)
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Ginx cloud.")
    }

    suspend fun ensureDriveAuthorized(): Result<Unit> {
        return try {
            driveStorage.ensureAuthorized()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun isDriveAuthorizedSilently(): Boolean = driveStorage.isAuthorizedSilently()

    fun setDriveActivity(activity: Activity?) = driveStorage.setCurrentActivity(activity)

    fun evaluateDriveConsentResult(granted: Boolean, data: Intent?): DriveConsentOutcome =
        driveStorage.evaluateActivityConsentResult(granted, data)

    fun setDriveWebOAuthToken(token: String) = driveStorage.setWebOAuthAccessToken(token)

    fun markDriveUseWebOAuthFallback() = driveStorage.markUseWebOAuthFallback()

    fun handleDriveAuthorizationResult(data: Intent?): Boolean =
        driveStorage.handleAuthorizationResult(data)

    fun observeDevices(userId: String): Flow<List<SyncDevice>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
        val path = "users/$uid/devices"
        emitAll(
            db.collection("users").document(uid).collection("devices")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        SyncDevice::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.lastSeenAt?.seconds ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeGames(userId: String): Flow<List<CloudGame>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
        val path = "users/$uid/games"
        emitAll(
            db.collection("users").document(uid).collection("games")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudGame::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.lastSyncedAt?.seconds ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeSavesForGame(userId: String, gameId: String): Flow<List<CloudSaveFile>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
        require(isValidFirestoreId(gameId)) { "Invalid game ID." }
        val path = "users/$uid/games/$gameId/saves"
        emitAll(
            db.collection("users").document(uid)
                .collection("games").document(gameId)
                .collection("saves")
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        CloudSaveFile::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    ).sortedByDescending { it.updatedAt?.seconds ?: it.createdAt?.seconds ?: 0L }
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun registerOrUpdateDevice(
        deviceId: String,
        linkedFoldersCount: Int,
        previousDeviceId: String? = null
    ): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/devices/$deviceId"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(deviceId)) { "Invalid device identifier." }
            val safeFoldersCount = linkedFoldersCount.coerceIn(0, 1000).toLong()
            val deviceName = currentDeviceName().take(80)
            val manufacturer = (Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() }.take(60)
            val androidVer = ("Android " + (Build.VERSION.RELEASE ?: "14")).take(32)

            val devicesCol = db.collection("users").document(uid).collection("devices")
            val deviceRef = devicesCol.document(deviceId)
            docPath = deviceRef.path

            val existingSnap = deviceRef.get().await()
            if (existingSnap.exists()) {
                deviceRef.update(
                    mapOf(
                        "deviceName" to deviceName,
                        "manufacturer" to manufacturer,
                        "androidVersion" to androidVer,
                        "linkedFoldersCount" to safeFoldersCount,
                        "lastSeenAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                deviceRef.set(
                    mapOf(
                        "userId" to uid,
                        "deviceName" to deviceName,
                        "manufacturer" to manufacturer,
                        "androidVersion" to androidVer,
                        "linkedFoldersCount" to safeFoldersCount,
                        "lastSeenAt" to FieldValue.serverTimestamp(),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            runCatching {
                val allDevicesSnap = devicesCol.get().await()
                val staleRefs = allDevicesSnap.documents.filter { doc ->
                    val otherId = doc.id
                    if (otherId == deviceId) return@filter false
                    val isMigratedPrevious = previousDeviceId != null && otherId == previousDeviceId
                    val isLegacySameHardware = otherId.startsWith("dev_") &&
                        doc.getString("deviceName").orEmpty().equals(deviceName, ignoreCase = true) &&
                        doc.getString("manufacturer").orEmpty().equals(manufacturer, ignoreCase = true)
                    isMigratedPrevious || isLegacySameHardware
                }.map { it.reference }

                if (staleRefs.isNotEmpty()) {
                    val cleanupBatch = db.batch()
                    staleRefs.forEach { cleanupBatch.delete(it) }
                    cleanupBatch.commit().await()
                }
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteDevice(deviceId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/devices/$deviceId"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(deviceId)) { "Invalid device identifier." }
            val ref = db.collection("users").document(uid)
                .collection("devices").document(deviceId)
            docPath = ref.path
            ref.delete().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun uploadSaveSnapshot(
        discovered: DiscoveredSaveFile,
        payload: PreparedSavePayload,
        deviceId: String,
        syncNote: String? = null
    ): Result<String> {
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games"
        var uploadedDriveId: String? = null
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(deviceId)) { "Invalid device ID." }
            require(payload.compressedData.isNotEmpty() && payload.compressedData.size <= SaveFileScanner.MAX_COMPRESSED_BYTES) {
                "Compressed save payload is empty or exceeds 8 MB limit."
            }
            require(payload.sha256.length == 64) { "Invalid SHA-256 checksum." }

            driveStorage.ensureAuthorized()

            val gameTitle = discovered.inferredGameTitle.trim().take(100).ifBlank { "Game Saves" }
            val gameId = buildSafeGameId(gameTitle)
            val saveId = "sav_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val deviceName = currentDeviceName().take(80)
            val folderLabel = discovered.sourceLabel.trim().take(160).ifBlank { "Linked Folder" }
            val packageHint = discovered.packageHint?.trim()?.take(160)?.takeIf { it.isNotBlank() }
            val cleanNote = syncNote?.trim()?.take(200)?.takeIf { it.isNotBlank() }
            val cleanFileName = discovered.fileName.take(160).ifBlank { "save.dat" }
            val cleanRelativePath = discovered.relativePath.take(300).ifBlank { cleanFileName }

            val gameRef = db.collection("users").document(uid)
                .collection("games").document(gameId)
            val saveRef = gameRef.collection("saves").document(saveId)
            opPath = saveRef.path

            val (existingGame, existingSameNameSaves) = coroutineScope {
                val gameDeferred = async { gameRef.get().await() }
                val savesDeferred = async {
                    gameRef.collection("saves")
                        .whereEqualTo("fileName", cleanFileName)
                        .get()
                        .await()
                        .toObjects(
                            CloudSaveFile::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                }
                gameDeferred.await() to savesDeferred.await()
            }

            val matchingOldSaves = existingSameNameSaves.filter { existing ->
                matchesSameLogicalSave(existing, cleanFileName, cleanRelativePath)
            }.sortedBy { it.updatedAt?.seconds ?: it.createdAt?.seconds ?: it.localModifiedAtMs }

            val newestExisting = matchingOldSaves.lastOrNull()
            val alreadyUpToDate = cleanNote == null &&
                newestExisting != null &&
                !newestExisting.driveFileId.isNullOrBlank() &&
                newestExisting.sha256.equals(payload.sha256, ignoreCase = true) &&
                newestExisting.originalBytes == payload.originalBytes &&
                newestExisting.fileName == cleanFileName &&
                newestExisting.relativePath.equals(cleanRelativePath, ignoreCase = true)

            if (alreadyUpToDate) {
                val duplicateExtras = matchingOldSaves.dropLast(1)
                if (duplicateExtras.isNotEmpty() && existingGame.exists()) {
                    val currentCount = existingGame.getLong("saveCount") ?: 1L
                    val currentTotalBytes = existingGame.getLong("totalBytes") ?: payload.originalBytes
                    val dupBytes = duplicateExtras.sumOf { it.originalBytes }
                    val cleanBatch = db.batch()
                    duplicateExtras.forEach { dup ->
                        cleanBatch.delete(gameRef.collection("saves").document(dup.id))
                    }
                    cleanBatch.update(
                        gameRef,
                        mapOf(
                            "saveCount" to (currentCount - duplicateExtras.size).coerceAtLeast(1L),
                            "totalBytes" to (currentTotalBytes - dupBytes).coerceAtLeast(payload.originalBytes),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    )
                    cleanBatch.commit().await()
                    cleanupReplacedSavesArtifacts(gameRef, duplicateExtras)
                }
                return Result.success(gameId)
            }

            val driveFileId = driveStorage.uploadCompressedSave(
                gameId = gameId,
                fileName = cleanFileName,
                sha256 = payload.sha256,
                compressedBytes = payload.compressedData
            ).getOrThrow()
            uploadedDriveId = driveFileId

            val currentCount = existingGame.getLong("saveCount") ?: 0L
            val currentTotalBytes = existingGame.getLong("totalBytes") ?: 0L
            val replacedBytes = matchingOldSaves.sumOf { it.originalBytes }
            val newSaveCount = (currentCount + 1L - matchingOldSaves.size.toLong()).coerceAtLeast(1L)
            val newTotalBytes = (currentTotalBytes + payload.originalBytes - replacedBytes)
                .coerceAtLeast(payload.originalBytes)

            val batch = db.batch()
            if (existingGame.exists()) {
                val existingCategory = existingGame.getString("category")
                val resolvedUploadCategory = if (
                    discovered.inferredCategory == GameCategory.OTHER &&
                    existingCategory in listOf("EMULATOR", "ANDROID", "PC")
                ) {
                    existingCategory!!
                } else {
                    discovered.inferredCategory.name
                }
                val updateMap = mutableMapOf<String, Any>(
                    "gameTitle" to gameTitle,
                    "folderLabel" to folderLabel,
                    "category" to resolvedUploadCategory,
                    "saveCount" to newSaveCount,
                    "totalBytes" to newTotalBytes,
                    "lastSyncedDevice" to deviceName,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (packageHint != null) {
                    updateMap["packageHint"] = packageHint
                }
                batch.update(gameRef, updateMap)
            } else {
                val createGameMap = mapOf(
                    "userId" to uid,
                    "gameTitle" to gameTitle,
                    "packageHint" to packageHint,
                    "folderLabel" to folderLabel,
                    "category" to discovered.inferredCategory.name,
                    "saveCount" to 1L,
                    "totalBytes" to payload.originalBytes,
                    "lastSyncedDevice" to deviceName,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                batch.set(gameRef, createGameMap)
            }

            val saveMap = mapOf(
                "userId" to uid,
                "gameId" to gameId,
                "fileName" to cleanFileName,
                "relativePath" to cleanRelativePath,
                "fileExtension" to discovered.extension.take(24),
                "originalBytes" to payload.originalBytes,
                "compressedBytes" to payload.compressedBytes,
                "sha256" to payload.sha256,
                "chunkCount" to 1L,
                "driveFileId" to driveFileId,
                "deviceId" to deviceId,
                "deviceName" to deviceName,
                "syncNote" to cleanNote,
                "localModifiedAtMs" to discovered.lastModifiedMs.coerceAtLeast(0L),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            ).filterValues { it != null } as Map<String, Any>
            batch.set(saveRef, saveMap)

            matchingOldSaves.forEach { oldSave ->
                batch.delete(gameRef.collection("saves").document(oldSave.id))
            }

            batch.commit().await()
            uploadedDriveId = null

            if (matchingOldSaves.isNotEmpty()) {
                cleanupReplacedSavesArtifacts(gameRef, matchingOldSaves)
            }

            Result.success(gameId)
        } catch (e: CancellationException) {
            uploadedDriveId?.let { runCatching { driveStorage.deleteFileBestEffort(it) } }
            throw e
        } catch (e: DriveConsentRequiredException) {
            Result.failure(e)
        } catch (e: Exception) {
            uploadedDriveId?.let { driveStorage.deleteFileBestEffort(it) }
            handleFirestoreError(e, OperationType.CREATE, opPath)
            Result.failure(e)
        }
    }

    suspend fun uploadGameBatch(
        items: List<Pair<DiscoveredSaveFile, PreparedSavePayload>>,
        deviceId: String,
        onItemCompleted: () -> Unit = {}
    ): Result<GameBatchUploadResult> {
        if (items.isEmpty()) {
            return Result.success(GameBatchUploadResult(0, 0, 0, 0))
        }
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games"
        val newlyUploadedDriveIds = mutableListOf<String>()
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(deviceId)) { "Invalid device ID." }

            driveStorage.ensureAuthorized()

            val primaryDiscovered = items.first().first
            val gameTitle = primaryDiscovered.inferredGameTitle.trim().take(100).ifBlank { "Game Saves" }
            val gameId = buildSafeGameId(gameTitle)
            val deviceName = currentDeviceName().take(80)
            val folderLabel = primaryDiscovered.sourceLabel.trim().take(160).ifBlank { "Linked Folder" }
            val packageHint = items.firstNotNullOfOrNull {
                it.first.packageHint?.trim()?.take(160)?.takeIf { p -> p.isNotBlank() }
            }

            val gameRef = db.collection("users").document(uid)
                .collection("games").document(gameId)
            opPath = gameRef.path

            val (existingGameSnap, existingSaves) = coroutineScope {
                val gameDeferred = async { gameRef.get().await() }
                val savesDeferred = async {
                    gameRef.collection("saves")
                        .get()
                        .await()
                        .toObjects(
                            CloudSaveFile::class.java,
                            DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                        )
                }
                gameDeferred.await() to savesDeferred.await()
            }

            // Deduplicate local items by logical path (keep latest modified)
            val dedupedItems = items
                .sortedByDescending { it.first.lastModifiedMs }
                .distinctBy { (discovered, _) ->
                    val fName = discovered.fileName.take(160).ifBlank { "save.dat" }
                    val rel = discovered.relativePath.take(300).ifBlank { fName }
                    "${rel.lowercase(Locale.ROOT)}::${fName.lowercase(Locale.ROOT)}"
                }

            data class UploadCandidate(
                val discovered: DiscoveredSaveFile,
                val payload: PreparedSavePayload,
                val cleanFileName: String,
                val cleanRelPath: String,
                val matchingOld: List<CloudSaveFile>
            )

            val toUpload = mutableListOf<UploadCandidate>()
            val oldSavesToDelete = mutableListOf<CloudSaveFile>()
            var skippedCount = 0

            for ((discovered, payload) in dedupedItems) {
                val cleanFileName = discovered.fileName.take(160).ifBlank { "save.dat" }
                val cleanRelPath = discovered.relativePath.take(300).ifBlank { cleanFileName }
                val matchingOld = existingSaves.filter { existing ->
                    matchesSameLogicalSave(existing, cleanFileName, cleanRelPath)
                }.sortedBy { it.updatedAt?.seconds ?: it.createdAt?.seconds ?: it.localModifiedAtMs }

                val newestExisting = matchingOld.lastOrNull()
                val isIdenticalInDrive = newestExisting != null &&
                    !newestExisting.driveFileId.isNullOrBlank() &&
                    newestExisting.sha256.equals(payload.sha256, ignoreCase = true) &&
                    newestExisting.originalBytes == payload.originalBytes &&
                    newestExisting.fileName == cleanFileName &&
                    newestExisting.relativePath.equals(cleanRelPath, ignoreCase = true)

                if (isIdenticalInDrive) {
                    skippedCount++
                    if (matchingOld.size > 1) {
                        oldSavesToDelete.addAll(matchingOld.dropLast(1))
                    }
                    onItemCompleted()
                } else if (
                    payload.compressedData.isEmpty() ||
                    payload.compressedData.size > SaveFileScanner.MAX_COMPRESSED_BYTES ||
                    payload.sha256.length != 64
                ) {
                    onItemCompleted()
                } else {
                    toUpload.add(
                        UploadCandidate(
                            discovered = discovered,
                            payload = payload,
                            cleanFileName = cleanFileName,
                            cleanRelPath = cleanRelPath,
                            matchingOld = matchingOld
                        )
                    )
                }
            }

            val skippedInvalidCount = dedupedItems.size - skippedCount - toUpload.size

            data class UploadedRecord(
                val candidate: UploadCandidate,
                val saveId: String,
                val driveFileId: String
            )

            var uploadFailCount = skippedInvalidCount
            val uploadSemaphore = Semaphore(4)
            val uploadOutcomes = coroutineScope {
                toUpload.map { candidate ->
                    async {
                        uploadSemaphore.withPermit {
                            val driveRes = driveStorage.uploadCompressedSave(
                                gameId = gameId,
                                fileName = candidate.cleanFileName,
                                sha256 = candidate.payload.sha256,
                                compressedBytes = candidate.payload.compressedData
                            )
                            val err = driveRes.exceptionOrNull()
                            if (err is DriveConsentRequiredException) {
                                throw err
                            }
                            onItemCompleted()
                            if (driveRes.isSuccess) {
                                UploadedRecord(
                                    candidate = candidate,
                                    saveId = "sav_" + UUID.randomUUID().toString().replace("-", "").take(16),
                                    driveFileId = driveRes.getOrThrow()
                                )
                            } else {
                                null
                            }
                        }
                    }
                }.awaitAll()
            }

            val uploadedRecords = uploadOutcomes.filterNotNull()
            uploadFailCount += (toUpload.size - uploadedRecords.size)
            uploadedRecords.forEach {
                newlyUploadedDriveIds.add(it.driveFileId)
                oldSavesToDelete.addAll(it.candidate.matchingOld)
            }

            if (uploadedRecords.isEmpty() && oldSavesToDelete.isEmpty()) {
                return Result.success(
                    GameBatchUploadResult(
                        totalCount = items.size,
                        uploadedCount = 0,
                        skippedCount = skippedCount,
                        failedCount = uploadFailCount
                    )
                )
            }

            val replacedIds = oldSavesToDelete.map { it.id }.toSet()
            val keptExistingSaves = existingSaves.filter { it.id !in replacedIds }
            val finalSaveCount = (keptExistingSaves.size + uploadedRecords.size).toLong()
            val finalTotalBytes = keptExistingSaves.sumOf { it.originalBytes } +
                uploadedRecords.sumOf { it.candidate.payload.originalBytes }

            val pendingOps = mutableListOf<(WriteBatch) -> Unit>()

            for (record in uploadedRecords) {
                val cand = record.candidate
                val saveRef = gameRef.collection("saves").document(record.saveId)
                val saveMap = mapOf(
                    "userId" to uid,
                    "gameId" to gameId,
                    "fileName" to cand.cleanFileName,
                    "relativePath" to cand.cleanRelPath,
                    "fileExtension" to cand.discovered.extension.take(24),
                    "originalBytes" to cand.payload.originalBytes,
                    "compressedBytes" to cand.payload.compressedBytes,
                    "sha256" to cand.payload.sha256,
                    "chunkCount" to 1L,
                    "driveFileId" to record.driveFileId,
                    "deviceId" to deviceId,
                    "deviceName" to deviceName,
                    "localModifiedAtMs" to cand.discovered.lastModifiedMs.coerceAtLeast(0L),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                pendingOps.add { b -> b.set(saveRef, saveMap) }
            }

            for (oldSave in oldSavesToDelete) {
                val oldSaveRef = gameRef.collection("saves").document(oldSave.id)
                pendingOps.add { b -> b.delete(oldSaveRef) }
            }

            val gameWriteOp: (WriteBatch) -> Unit = if (existingGameSnap.exists()) {
                val existingCategory = existingGameSnap.getString("category")
                val resolvedCategory = if (
                    primaryDiscovered.inferredCategory == GameCategory.OTHER &&
                    existingCategory in listOf("EMULATOR", "ANDROID", "PC")
                ) {
                    existingCategory!!
                } else {
                    primaryDiscovered.inferredCategory.name
                }
                val updateMap = mutableMapOf<String, Any>(
                    "gameTitle" to gameTitle,
                    "folderLabel" to folderLabel,
                    "category" to resolvedCategory,
                    "saveCount" to finalSaveCount.coerceAtLeast(0L),
                    "totalBytes" to finalTotalBytes.coerceAtLeast(0L),
                    "lastSyncedDevice" to deviceName,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                if (packageHint != null) {
                    updateMap["packageHint"] = packageHint
                }
                { b -> b.update(gameRef, updateMap) }
            } else {
                val createMap = mapOf(
                    "userId" to uid,
                    "gameTitle" to gameTitle,
                    "packageHint" to packageHint,
                    "folderLabel" to folderLabel,
                    "category" to primaryDiscovered.inferredCategory.name,
                    "saveCount" to finalSaveCount.coerceAtLeast(0L),
                    "totalBytes" to finalTotalBytes.coerceAtLeast(0L),
                    "lastSyncedDevice" to deviceName,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                { b -> b.set(gameRef, createMap) }
            }

            // First batch includes game create/update + up to 399 save/delete ops
            val firstSlice = pendingOps.take(399)
            val firstBatch = db.batch()
            gameWriteOp(firstBatch)
            firstSlice.forEach { it(firstBatch) }
            firstBatch.commit().await()

            var offset = firstSlice.size
            while (offset < pendingOps.size) {
                val end = minOf(offset + 400, pendingOps.size)
                val nextBatch = db.batch()
                for (i in offset until end) {
                    pendingOps[i](nextBatch)
                }
                nextBatch.commit().await()
                offset = end
            }

            newlyUploadedDriveIds.clear()

            if (oldSavesToDelete.isNotEmpty()) {
                cleanupReplacedSavesArtifacts(gameRef, oldSavesToDelete)
            }

            Result.success(
                GameBatchUploadResult(
                    totalCount = items.size,
                    uploadedCount = uploadedRecords.size,
                    skippedCount = skippedCount,
                    failedCount = uploadFailCount
                )
            )
        } catch (e: CancellationException) {
            newlyUploadedDriveIds.forEach { driveId ->
                runCatching { driveStorage.deleteFileBestEffort(driveId) }
            }
            throw e
        } catch (e: DriveConsentRequiredException) {
            newlyUploadedDriveIds.forEach { driveId ->
                driveStorage.deleteFileBestEffort(driveId)
            }
            Result.failure(e)
        } catch (e: Exception) {
            newlyUploadedDriveIds.forEach { driveId ->
                driveStorage.deleteFileBestEffort(driveId)
            }
            handleFirestoreError(e, OperationType.WRITE, opPath)
            Result.failure(e)
        }
    }

    suspend fun downloadAndVerifySave(
        userId: String,
        gameId: String,
        save: CloudSaveFile,
        scanner: SaveFileScanner
    ): Result<ByteArray> {
        val driveId = save.driveFileId?.takeIf { it.isNotBlank() }
        if (driveId != null) {
            val driveRes = driveStorage.downloadCompressedSave(driveId)
            val compressed = driveRes.getOrElse { return Result.failure(it) }
            return scanner.decompressGzipAndVerify(compressed, save.sha256)
        }
        val chunksResult = fetchSaveChunks(userId, gameId, save.id)
        val chunks = chunksResult.getOrElse { return Result.failure(it) }
        return scanner.decompressAndVerify(chunks, save.sha256)
    }

    suspend fun fetchSavesForGameOnce(userId: String, gameId: String): Result<List<CloudSaveFile>> {
        val path = "users/$userId/games/$gameId/saves"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
            require(isValidFirestoreId(gameId)) { "Invalid game ID." }
            val snap = db.collection("users").document(uid)
                .collection("games").document(gameId)
                .collection("saves")
                .get()
                .await()
            val saves = snap.toObjects(
                CloudSaveFile::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ).sortedByDescending { it.updatedAt?.seconds ?: it.createdAt?.seconds ?: 0L }
            Result.success(saves)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun fetchSaveChunks(userId: String, gameId: String, saveId: String): Result<List<String>> {
        val path = "users/$userId/games/$gameId/saves/$saveId/chunks"
        return try {
            val uid = requireUserId()
            check(uid == userId) { "Signed-in user changed; refusing cross-user read." }
            require(isValidFirestoreId(gameId) && isValidFirestoreId(saveId)) { "Invalid identifiers." }

            val snap = db.collection("users").document(uid)
                .collection("games").document(gameId)
                .collection("saves").document(saveId)
                .collection("chunks")
                .orderBy("chunkIndex", Query.Direction.ASCENDING)
                .get()
                .await()

            val chunks = snap.toObjects(
                SaveChunk::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            ).sortedBy { it.chunkIndex }.map { it.payloadBase64 }

            if (chunks.isEmpty()) {
                error("No cloud save data found for this snapshot.")
            }
            Result.success(chunks)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, path)
            Result.failure(e)
        }
    }

    suspend fun deleteSaveSnapshot(gameId: String, save: CloudSaveFile): Result<Unit> {
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games/$gameId/saves/${save.id}"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(gameId) && isValidFirestoreId(save.id)) { "Invalid identifiers." }
            val gameRef = db.collection("users").document(uid).collection("games").document(gameId)
            val saveRef = gameRef.collection("saves").document(save.id)
            opPath = saveRef.path

            val (chunkDocs, gameSnap) = coroutineScope {
                val chunksDef = if (save.driveFileId.isNullOrBlank()) {
                    async { saveRef.collection("chunks").get().await().documents }
                } else {
                    async { emptyList() }
                }
                val gameDef = async { gameRef.get().await() }
                chunksDef.await() to gameDef.await()
            }

            val currentCount = gameSnap.getLong("saveCount") ?: 1L
            val currentBytes = gameSnap.getLong("totalBytes") ?: save.originalBytes

            val batch = db.batch()
            chunkDocs.forEach { batch.delete(it.reference) }
            batch.delete(saveRef)

            if (currentCount <= 1L) {
                batch.delete(gameRef)
            } else {
                batch.update(
                    gameRef,
                    mapOf(
                        "saveCount" to (currentCount - 1L).coerceAtLeast(0L),
                        "totalBytes" to (currentBytes - save.originalBytes).coerceAtLeast(0L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            }
            batch.commit().await()

            save.driveFileId?.takeIf { it.isNotBlank() }?.let { driveId ->
                driveStorage.deleteFileBestEffort(driveId)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, opPath)
            Result.failure(e)
        }
    }

    suspend fun deleteCloudGame(gameId: String): Result<Unit> {
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games/$gameId"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(gameId)) { "Invalid game ID." }
            val gameRef = db.collection("users").document(uid).collection("games").document(gameId)
            opPath = gameRef.path

            val savesSnap = gameRef.collection("saves").get().await()
            val saves = savesSnap.toObjects(
                CloudSaveFile::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )

            val deleteRefs = mutableListOf<DocumentReference>()
            val legacySaves = savesSnap.documents.filter { doc ->
                doc.getString("driveFileId").isNullOrBlank()
            }
            if (legacySaves.isNotEmpty()) {
                val sem = Semaphore(6)
                val chunkRefs = coroutineScope {
                    legacySaves.map { saveDoc ->
                        async {
                            sem.withPermit {
                                saveDoc.reference.collection("chunks").get().await().documents.map { it.reference }
                            }
                        }
                    }.awaitAll().flatten()
                }
                deleteRefs.addAll(chunkRefs)
            }
            savesSnap.documents.forEach { deleteRefs.add(it.reference) }
            deleteRefs.add(gameRef)

            deleteRefs.chunked(400).forEach { slice ->
                val batch = db.batch()
                slice.forEach { batch.delete(it) }
                batch.commit().await()
            }

            val driveIds = saves.mapNotNull { it.driveFileId?.takeIf { id -> id.isNotBlank() } }
            if (driveIds.isNotEmpty()) {
                coroutineScope {
                    val sem = Semaphore(4)
                    driveIds.map { driveId ->
                        async { sem.withPermit { driveStorage.deleteFileBestEffort(driveId) } }
                    }.awaitAll()
                }
            }

            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, opPath)
            Result.failure(e)
        }
    }

    suspend fun updateGameCategory(gameId: String, category: GameCategory): Result<Unit> {
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games/$gameId"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(gameId)) { "Invalid game ID." }
            val gameRef = db.collection("users").document(uid).collection("games").document(gameId)
            opPath = gameRef.path
            gameRef.update(
                mapOf(
                    "category" to category.name,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, opPath)
            Result.failure(e)
        }
    }

    suspend fun moveSavesToGame(
        sourceGameId: String,
        targetGame: CloudGame?,
        newGameTitle: String
    ): Result<String> {
        var opPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/games/$sourceGameId"
        return try {
            val uid = requireUserId()
            require(isValidFirestoreId(sourceGameId)) { "Invalid source game ID." }
            val cleanTitle = (targetGame?.gameTitle ?: newGameTitle).trim().take(100).ifBlank { "Game Saves" }
            val targetGameId = targetGame?.id?.takeIf { isValidFirestoreId(it) } ?: buildSafeGameId(cleanTitle)
            if (targetGameId == sourceGameId) return Result.success(targetGameId)

            val sourceGameRef = db.collection("users").document(uid).collection("games").document(sourceGameId)
            val targetGameRef = db.collection("users").document(uid).collection("games").document(targetGameId)
            opPath = targetGameRef.path

            val (sourceGameSnap, sourceSavesSnap, targetGameSnap) = coroutineScope {
                val srcGameDef = async { sourceGameRef.get().await() }
                val srcSavesDef = async { sourceGameRef.collection("saves").get().await() }
                val tgtGameDef = async { targetGameRef.get().await() }
                Triple(srcGameDef.await(), srcSavesDef.await(), tgtGameDef.await())
            }
            val sourceSaves = sourceSavesSnap.toObjects(
                CloudSaveFile::class.java,
                DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
            )
            if (sourceSaves.isEmpty()) {
                sourceGameRef.delete().await()
                return Result.success(targetGameId)
            }

            val totalMovedBytes = sourceSaves.sumOf { it.originalBytes }
            val deviceName = currentDeviceName().take(80)
            val targetExists = targetGameSnap.exists()
            val sourceFolderLabel = sourceGameSnap.getString("folderLabel").orEmpty()
            val sourceCategory = sourceGameSnap.getString("category") ?: "OTHER"
            val sourcePackageHint = sourceGameSnap.getString("packageHint")

            val headerBatch = db.batch()
            if (targetExists) {
                headerBatch.update(
                    targetGameRef,
                    mapOf(
                        "saveCount" to FieldValue.increment(sourceSaves.size.toLong()),
                        "totalBytes" to FieldValue.increment(totalMovedBytes),
                        "lastSyncedDevice" to deviceName,
                        "lastSyncedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
            } else {
                val createMap = mapOf(
                    "userId" to uid,
                    "gameTitle" to cleanTitle,
                    "packageHint" to sourcePackageHint,
                    "folderLabel" to sourceFolderLabel.ifBlank { cleanTitle }.take(160),
                    "category" to sourceCategory,
                    "saveCount" to sourceSaves.size.toLong(),
                    "totalBytes" to totalMovedBytes,
                    "lastSyncedDevice" to deviceName,
                    "lastSyncedAt" to FieldValue.serverTimestamp(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != null } as Map<String, Any>
                headerBatch.set(targetGameRef, createMap)
            }
            headerBatch.commit().await()

            for (save in sourceSaves) {
                val oldSaveRef = sourceGameRef.collection("saves").document(save.id)
                val newSaveId = "sav_" + UUID.randomUUID().toString().replace("-", "").take(16)
                val newSaveRef = targetGameRef.collection("saves").document(newSaveId)

                val preservedRelPath = if (sourceFolderLabel.isNotBlank() &&
                    !sourceFolderLabel.equals(cleanTitle, ignoreCase = true) &&
                    !sourceFolderLabel.equals("Imported Save", ignoreCase = true) &&
                    !sourceFolderLabel.equals("Linked Folder", ignoreCase = true) &&
                    !save.relativePath.startsWith("$sourceFolderLabel/")
                ) {
                    "$sourceFolderLabel/${save.relativePath}".take(300)
                } else {
                    save.relativePath.take(300).ifBlank { save.fileName.take(160) }
                }

                if (!save.driveFileId.isNullOrBlank()) {
                    val copyBatch = db.batch()
                    val saveMap = mapOf(
                        "userId" to uid,
                        "gameId" to targetGameId,
                        "fileName" to save.fileName.take(160).ifBlank { "save.dat" },
                        "relativePath" to preservedRelPath,
                        "fileExtension" to save.fileExtension.take(24),
                        "originalBytes" to save.originalBytes,
                        "compressedBytes" to save.compressedBytes,
                        "sha256" to save.sha256,
                        "chunkCount" to 1L,
                        "driveFileId" to save.driveFileId,
                        "deviceId" to save.deviceId,
                        "deviceName" to save.deviceName.take(80).ifBlank { deviceName },
                        "syncNote" to save.syncNote?.take(200)?.takeIf { it.isNotBlank() },
                        "localModifiedAtMs" to save.localModifiedAtMs.coerceAtLeast(0L),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    ).filterValues { it != null } as Map<String, Any>
                    copyBatch.set(newSaveRef, saveMap)
                    copyBatch.delete(oldSaveRef)
                    copyBatch.commit().await()
                } else {
                    val oldChunksSnap = oldSaveRef.collection("chunks").get().await()
                    val copyBatch = db.batch()
                    val saveMap = mapOf(
                        "userId" to uid,
                        "gameId" to targetGameId,
                        "fileName" to save.fileName.take(160).ifBlank { "save.dat" },
                        "relativePath" to preservedRelPath,
                        "fileExtension" to save.fileExtension.take(24),
                        "originalBytes" to save.originalBytes,
                        "compressedBytes" to save.compressedBytes,
                        "sha256" to save.sha256,
                        "chunkCount" to oldChunksSnap.size().toLong().coerceAtLeast(1L),
                        "deviceId" to save.deviceId,
                        "deviceName" to save.deviceName.take(80).ifBlank { deviceName },
                        "syncNote" to save.syncNote?.take(200)?.takeIf { it.isNotBlank() },
                        "localModifiedAtMs" to save.localModifiedAtMs.coerceAtLeast(0L),
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    ).filterValues { it != null } as Map<String, Any>
                    copyBatch.set(newSaveRef, saveMap)

                    for (chunkDoc in oldChunksSnap.documents) {
                        val chunkIndex = chunkDoc.getLong("chunkIndex") ?: 0L
                        val payloadB64 = chunkDoc.getString("payloadBase64") ?: continue
                        val newChunkRef = newSaveRef.collection("chunks").document("chunk_$chunkIndex")
                        copyBatch.set(
                            newChunkRef,
                            mapOf(
                                "userId" to uid,
                                "saveId" to newSaveId,
                                "chunkIndex" to chunkIndex,
                                "payloadBase64" to payloadB64,
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        )
                    }
                    copyBatch.commit().await()

                    val deleteOldBatch = db.batch()
                    oldChunksSnap.documents.forEach { deleteOldBatch.delete(it.reference) }
                    deleteOldBatch.delete(oldSaveRef)
                    deleteOldBatch.commit().await()
                }
            }

            sourceGameRef.delete().await()
            Result.success(targetGameId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, opPath)
            Result.failure(e)
        }
    }

    private fun matchesSameLogicalSave(
        existing: CloudSaveFile,
        cleanFileName: String,
        cleanRelativePath: String
    ): Boolean {
        fun normalizePath(path: String): String {
            val normalized = path.replace('\\', '/').trimStart('/')
            return if (normalized.startsWith("files/", ignoreCase = true)) {
                normalized.substring("files/".length)
            } else {
                normalized
            }
        }

        val sameRelPath = normalizePath(existing.relativePath)
            .equals(normalizePath(cleanRelativePath), ignoreCase = true)
        val bareMatch = existing.fileName.equals(cleanFileName, ignoreCase = true) &&
            (existing.relativePath.equals(existing.fileName, ignoreCase = true) ||
                cleanRelativePath.equals(cleanFileName, ignoreCase = true))
        return sameRelPath || bareMatch
    }

    private suspend fun cleanupReplacedSavesArtifacts(
        gameRef: DocumentReference,
        replacedSaves: List<CloudSaveFile>
    ) {
        if (replacedSaves.isEmpty()) return
        runCatching {
            coroutineScope {
                val driveSem = Semaphore(4)
                val driveJobs = replacedSaves
                    .mapNotNull { it.driveFileId?.takeIf { id -> id.isNotBlank() } }
                    .map { driveId ->
                        async { driveSem.withPermit { driveStorage.deleteFileBestEffort(driveId) } }
                    }

                val legacyChunkDocs = replacedSaves.filter { it.driveFileId.isNullOrBlank() }
                val fsSem = Semaphore(6)
                val chunkRefs = legacyChunkDocs.map { oldSave ->
                    async {
                        fsSem.withPermit {
                            gameRef.collection("saves").document(oldSave.id)
                                .collection("chunks").get().await().documents.map { it.reference }
                        }
                    }
                }.awaitAll().flatten()

                driveJobs.awaitAll()

                chunkRefs.chunked(400).forEach { slice ->
                    val b = db.batch()
                    slice.forEach { b.delete(it) }
                    b.commit().await()
                }
            }
        }
    }

    companion object {
        private val ID_REGEX = Regex("^[a-zA-Z0-9_\\-]+$")

        fun isValidFirestoreId(id: String): Boolean =
            id.length in 1..128 && ID_REGEX.matches(id)

        fun buildSafeGameId(title: String): String {
            val slug = title.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(48)
                .ifBlank { "game" }
            val shortHash = (title.lowercase(Locale.ROOT).hashCode().toUInt()).toString(16)
            return "game_${slug}_$shortHash".take(120)
        }

        fun currentDeviceName(): String {
            val model = Build.MODEL?.trim().orEmpty()
            val brand = Build.BRAND?.trim().orEmpty()
            return when {
                model.isBlank() -> "Android Device"
                brand.isNotBlank() && !model.startsWith(brand, ignoreCase = true) ->
                    "${brand.replaceFirstChar { it.uppercase() }} $model"
                else -> model
            }.take(80)
        }
    }
}

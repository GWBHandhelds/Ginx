package com.example.data.local

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import org.json.JSONArray
import androidx.core.content.FileProvider
import com.example.data.model.CloudGame
import com.example.data.model.DiscoveredSaveFile
import com.example.data.model.GameCategory
import com.example.data.model.KnownGameProfile
import com.example.data.model.LinkedFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class PreparedSavePayload(
    val originalBytes: Long,
    val compressedBytes: Long,
    val sha256: String,
    val compressedData: ByteArray = ByteArray(0),
    val chunksBase64: List<String> = emptyList()
)

data class FolderScanOutcome(
    val files: List<DiscoveredSaveFile>,
    val accessBlocked: Boolean = false,
    val folderNotFound: Boolean = false,
    val scannedVia: String = ""
)

data class GinxHubScanResult(
    val files: List<DiscoveredSaveFile>,
    val subfolders: List<String>,
    val hasSafGrant: Boolean,
    val accessBlocked: Boolean,
    val scannedVia: String
)

data class AutoCopyToHubResult(
    val copiedFiles: Int,
    val ignoredNonSaveFiles: Int,
    val targetSubdir: String,
    val sourceAccessBlocked: Boolean = false,
    val sourceNotFound: Boolean = false
)

class SaveFileScanner(private val context: Context) {

    private val resolver: ContentResolver = context.contentResolver
    private val ginxDirMutex = Mutex()

    fun detectInstalledGames(): List<KnownGameProfile> {
        val pm = context.packageManager
        val selfPackage = context.packageName

        val launcherActivities = queryIntentActivitiesCompat(
            pm,
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            flags = 0
        )

        val excludedUtilityPackages = buildExcludedAppPackages(pm)

        val knownByPkg = KNOWN_GAME_PROFILES.associateBy { it.packageName }
        val profilesByPkg = LinkedHashMap<String, KnownGameProfile>()

        // 1. Always evaluate curated game/emulator profiles first
        for (profile in KNOWN_GAME_PROFILES) {
            val appInfo = getApplicationInfoCompat(pm, profile.packageName)
            val installed = appInfo != null && appInfo.enabled
            val hasGameFlag = hasAndroidGameFlag(appInfo)
            profilesByPkg[profile.packageName] = profile.copy(
                isInstalled = installed,
                hasGameFlag = hasGameFlag,
                isKnownProfile = true
            )
        }

        // 2. Discover all other launchable installed apps excluding browsers, social media,
        //    file explorers, utilities, and system tools.
        for (resolveInfo in launcherActivities) {
            val activityInfo = resolveInfo.activityInfo ?: continue
            val pkg = activityInfo.packageName?.takeIf { it.isNotBlank() } ?: continue
            if (pkg == selfPackage || profilesByPkg.containsKey(pkg)) continue

            val appInfo = activityInfo.applicationInfo ?: getApplicationInfoCompat(pm, pkg) ?: continue
            if (!appInfo.enabled) continue

            val hasGameFlag = hasAndroidGameFlag(appInfo)
            val appTitle = runCatching {
                resolveInfo.loadLabel(pm)?.toString()?.trim()
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: runCatching { pm.getApplicationLabel(appInfo).toString().trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkg

            if (!hasGameFlag && isExcludedNonGameApp(pkg, appTitle, appInfo, excludedUtilityPackages)) {
                continue
            }

            val inferredCategory = if (looksLikeEmulatorPackageOrTitle(pkg, appTitle)) {
                GameCategory.EMULATOR
            } else {
                GameCategory.ANDROID
            }

            profilesByPkg[pkg] = KnownGameProfile(
                title = appTitle,
                packageName = pkg,
                category = inferredCategory,
                expectedSavePathHint = "Android/data/$pkg/files",
                isInstalled = true,
                hasGameFlag = hasGameFlag,
                isKnownProfile = knownByPkg.containsKey(pkg)
            )
        }

        return profilesByPkg.values.sortedWith(
            compareByDescending<KnownGameProfile> { it.isInstalled && (it.hasGameFlag || it.isKnownProfile) }
                .thenByDescending { it.isInstalled }
                .thenBy { it.title.lowercase(Locale.ROOT) }
        )
    }

    private fun hasAndroidGameFlag(appInfo: ApplicationInfo?): Boolean {
        if (appInfo == null) return false
        val legacyGameFlag = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
        val modernGameCategory = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            appInfo.category == ApplicationInfo.CATEGORY_GAME
        return legacyGameFlag || modernGameCategory
    }

    private fun looksLikeEmulatorPackageOrTitle(pkg: String, title: String): Boolean {
        val combined = "${pkg.lowercase(Locale.ROOT)} ${title.lowercase(Locale.ROOT)}"
        return EMULATOR_KEYWORDS.any { it in combined }
    }

    private fun buildExcludedAppPackages(pm: PackageManager): Set<String> {
        val excluded = HashSet<String>()
        excluded.addAll(
            ExternalAppHelper.discoverAllExplorerApps(context)
                .filter { it.isDedicatedFileManager }
                .map { it.packageName }
        )
        excluded.addAll(EXCLUDED_FILE_EXPLORER_PACKAGES)

        val utilityIntents = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_EMAIL),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALCULATOR),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CONTACTS),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MAPS),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES),
            Intent(Intent.ACTION_DIAL),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")),
            Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        )
        for (intent in utilityIntents) {
            queryIntentActivitiesCompat(pm, intent, flags = 0)
                .mapNotNull { it.activityInfo?.packageName }
                .forEach { excluded.add(it) }
        }
        return excluded
    }

    private fun isExcludedNonGameApp(
        packageName: String,
        title: String,
        appInfo: ApplicationInfo,
        dynamicExcludedPackages: Set<String>
    ): Boolean {
        val pkgLower = packageName.lowercase(Locale.ROOT)
        val titleLower = title.lowercase(Locale.ROOT)

        if (packageName in dynamicExcludedPackages || pkgLower in EXCLUDED_EXACT_PACKAGES) {
            return true
        }

        // Skip pure OEM/system framework apps that aren't games
        val isSystemApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val isUpdatedSystemApp = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        if (isSystemApp && !isUpdatedSystemApp) {
            return true
        }

        // Exclude known non-game Android application categories
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val isNonGameCategory = when (appInfo.category) {
                ApplicationInfo.CATEGORY_SOCIAL,
                ApplicationInfo.CATEGORY_NEWS,
                ApplicationInfo.CATEGORY_MAPS,
                ApplicationInfo.CATEGORY_PRODUCTIVITY,
                ApplicationInfo.CATEGORY_AUDIO,
                ApplicationInfo.CATEGORY_VIDEO,
                ApplicationInfo.CATEGORY_IMAGE -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    appInfo.category == ApplicationInfo.CATEGORY_ACCESSIBILITY
            }
            if (isNonGameCategory) return true
        }

        if (EXCLUDED_PACKAGE_PREFIXES.any { pkgLower.startsWith(it) }) {
            return true
        }

        val pkgTokens = pkgLower.split('.', '_', '-').toSet()
        if (pkgTokens.any { it in EXCLUDED_PACKAGE_TOKENS }) {
            return true
        }

        if (titleLower in EXCLUDED_EXACT_TITLES) {
            return true
        }

        return false
    }

    private fun getApplicationInfoCompat(pm: PackageManager, packageName: String): ApplicationInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryIntentActivitiesCompat(
        pm: PackageManager,
        intent: Intent,
        flags: Int
    ): List<ResolveInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(flags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, flags)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun scanLinkedFolder(
        treeUriString: String,
        folderLabel: String,
        includeAllAppData: Boolean = false
    ): List<DiscoveredSaveFile> =
        withContext(Dispatchers.IO) {
            val treeUri = Uri.parse(treeUriString)
            val rootDocId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (_: Exception) {
                return@withContext emptyList()
            }
            val treeRel = normalizeRelativeStoragePath(Uri.decode(rootDocId).substringAfter(':', ""))
            val effectiveLabel = if (treeRel.isNotBlank() &&
                (folderLabel.isBlank() || folderLabel.lowercase(Locale.ROOT) in GENERIC_CONTAINER_FOLDERS || treeRel.contains('/'))
            ) {
                treeRel
            } else {
                folderLabel
            }
            val isGinxRoot = treeRel.equals(GINX_HUB_REL_PATH, ignoreCase = true)
            val results = mutableListOf<DiscoveredSaveFile>()
            walkTree(
                treeUri = treeUri,
                treeUriString = treeUriString,
                parentDocId = rootDocId,
                currentRelPath = "",
                folderLabel = effectiveLabel,
                depth = 0,
                results = results,
                includeAllAppData = includeAllAppData,
                skipRestoredDir = isGinxRoot
            )
            results.sortedByDescending { it.lastModifiedMs }
        }

    private fun walkTree(
        treeUri: Uri,
        treeUriString: String,
        parentDocId: String,
        currentRelPath: String,
        folderLabel: String,
        depth: Int,
        results: MutableList<DiscoveredSaveFile>,
        includeAllAppData: Boolean = false,
        appTitleOverride: String? = null,
        packageHintOverride: String? = null,
        skipRestoredDir: Boolean = false
    ) {
        if (depth > MAX_SCAN_DEPTH || results.size >= MAX_SCAN_RESULTS) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )

        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext() && results.size < MAX_SCAN_RESULTS) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "unknown" else "unknown"
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modified = if (modIdx >= 0) cursor.getLong(modIdx) else 0L

                    val relPath = if (currentRelPath.isBlank()) name else "$currentRelPath/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val lowerDir = name.lowercase(Locale.ROOT)
                        val skipDir = (skipRestoredDir && depth == 0 && lowerDir == GINX_RESTORED_DIR_NAME.lowercase(Locale.ROOT)) ||
                            (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                            (includeAllAppData && lowerDir in IGNORED_APP_DATA_DIRS)
                        if (!skipDir) {
                            walkTree(
                                treeUri = treeUri,
                                treeUriString = treeUriString,
                                parentDocId = docId,
                                currentRelPath = relPath,
                                folderLabel = folderLabel,
                                depth = depth + 1,
                                results = results,
                                includeAllAppData = includeAllAppData,
                                appTitleOverride = appTitleOverride,
                                packageHintOverride = packageHintOverride,
                                skipRestoredDir = false
                            )
                        }
                    } else {
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        val metadata = inferUnifiedAppMetadata(
                            uriString = treeUriString,
                            folderLabel = folderLabel,
                            relativePath = relPath,
                            fileName = name,
                            packageHintOverride = packageHintOverride
                        )
                        if (isEligibleSaveOrAppDataFile(name, ext, size, metadata.category)) {
                            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            val (title, category, packageHint, resolvedLabel) = metadata
                            results.add(
                                DiscoveredSaveFile(
                                    uriString = docUri.toString(),
                                    fileName = name,
                                    relativePath = relPath.take(300),
                                    extension = ext.take(24),
                                    sizeBytes = size,
                                    lastModifiedMs = modified.coerceAtLeast(0L),
                                    sourceLabel = appTitleOverride?.takeIf { it.isNotBlank() } ?: resolvedLabel,
                                    inferredGameTitle = appTitleOverride?.takeIf { it.isNotBlank() } ?: title,
                                    inferredCategory = category,
                                    packageHint = packageHintOverride?.takeIf { it.isNotBlank() } ?: packageHint
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun inspectPickedInputs(
        uri: Uri,
        overrideAppTitle: String? = null,
        overrideFolderLabel: String? = null,
        overridePackageHint: String? = null
    ): List<DiscoveredSaveFile> = withContext(Dispatchers.IO) {
        var name = "save_file.sav"
        var size = 0L
        var modified = System.currentTimeMillis()
        var mimeType = resolver.getType(uri).orEmpty()
        if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
            val rawFile = File(uri.path!!)
            if (rawFile.name.isNotBlank()) name = rawFile.name
            if (rawFile.exists()) {
                size = rawFile.length()
                modified = rawFile.lastModified()
            }
        } else {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    val mimeIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).let {
                        cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    }
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    if (modIdx >= 0 && !cursor.isNull(modIdx)) modified = cursor.getLong(modIdx)
                    if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) mimeType = cursor.getString(mimeIdx) ?: mimeType
                }
            }
        }

        val isZip = name.endsWith(".zip", ignoreCase = true) ||
            mimeType.equals("application/zip", ignoreCase = true) ||
            mimeType.equals("application/x-zip-compressed", ignoreCase = true)

        if (isZip) {
            return@withContext extractZipArchiveAsSaves(
                zipUri = uri,
                zipName = name,
                modifiedMs = modified.coerceAtLeast(0L),
                overrideAppTitle = overrideAppTitle,
                overrideFolderLabel = overrideFolderLabel,
                overridePackageHint = overridePackageHint
            )
        }

        val rawBytesSize = if (size > 0L) size else {
            runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (total <= MAX_SAVE_BYTES) {
                        val read = input.read(buf)
                        if (read == -1) break
                        total += read
                    }
                    total
                } ?: 0L
            }.getOrDefault(0L)
        }
        if (rawBytesSize <= 0L || rawBytesSize > MAX_SAVE_BYTES) return@withContext emptyList()
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT).take(24)
        val pickedRelativePath = extractRelativePathFromUri(uri, name)
        val pickedFolderLabel = overrideFolderLabel?.takeIf { it.isNotBlank() }
            ?: extractFolderNameFromUri(uri)
            ?: "Imported Save"
        val pickedMetadata = inferUnifiedAppMetadata(
            uriString = uri.toString(),
            folderLabel = pickedFolderLabel,
            relativePath = pickedRelativePath,
            fileName = name,
            packageHintOverride = overridePackageHint
        )
        if (!isEligibleSaveOrAppDataFile(name, ext, rawBytesSize, pickedMetadata.category)) {
            return@withContext emptyList()
        }

        val uriPathRel = pickedRelativePath
        val fallbackLabel = pickedFolderLabel

        val (inferredTitle, inferredCategory, inferredPkg, resolvedLabel) = pickedMetadata

        val finalTitle = overrideAppTitle?.trim()?.takeIf { it.isNotBlank() } ?: inferredTitle
        val finalPkg = overridePackageHint?.trim()?.takeIf { it.isNotBlank() } ?: inferredPkg
        val finalLabel = overrideFolderLabel?.trim()?.takeIf { it.isNotBlank() } ?: resolvedLabel

        listOf(
            DiscoveredSaveFile(
                uriString = uri.toString(),
                fileName = name.take(160),
                relativePath = uriPathRel.take(300),
                extension = ext,
                sizeBytes = rawBytesSize,
                lastModifiedMs = modified.coerceAtLeast(0L),
                sourceLabel = finalLabel.take(160),
                inferredGameTitle = finalTitle.take(100),
                inferredCategory = inferredCategory,
                packageHint = finalPkg
            )
        )
    }

    private fun extractZipArchiveAsSaves(
        zipUri: Uri,
        zipName: String,
        modifiedMs: Long,
        overrideAppTitle: String?,
        overrideFolderLabel: String?,
        overridePackageHint: String?
    ): List<DiscoveredSaveFile> {
        val batchDir = File(
            File(context.cacheDir, "zip_imports"),
            UUID.randomUUID().toString().replace("-", "").take(12)
        ).apply { mkdirs() }

        val extractedEntries = mutableListOf<Triple<String, File, Long>>()
        var totalExtractedBytes = 0L
        var processedEntries = 0

        try {
            resolver.openInputStream(zipUri)?.use { rawStream ->
                ZipInputStream(rawStream).use { zis ->
                    var entry: ZipEntry? = zis.nextEntry
                    while (entry != null && processedEntries < MAX_ZIP_ENTRIES) {
                        val rawEntryName = entry.name.replace('\\', '/').trimStart('/')
                        if (!entry.isDirectory) processedEntries++
                        val entryFileName = rawEntryName.substringAfterLast('/', rawEntryName)
                        val entryExtension = entryFileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        val entryMetadata = inferUnifiedAppMetadata(
                            uriString = zipUri.toString(),
                            folderLabel = overrideFolderLabel?.takeIf { it.isNotBlank() }
                                ?: zipName.substringBeforeLast('.', zipName),
                            relativePath = rawEntryName,
                            fileName = entryFileName,
                            packageHintOverride = overridePackageHint
                        )
                        if (!entry.isDirectory &&
                            rawEntryName.isNotBlank() &&
                            !rawEntryName.contains("..") &&
                            !rawEntryName.startsWith("__MACOSX/") &&
                            !rawEntryName.endsWith("/.nomedia") &&
                            rawEntryName != ".nomedia" &&
                            isEligibleSaveOrAppDataFile(
                                entryFileName,
                                entryExtension,
                                1L,
                                entryMetadata.category
                            )
                        ) {
                            val outFile = File(batchDir, rawEntryName)
                            val canonicalBatch = batchDir.canonicalPath + File.separator
                            if (outFile.canonicalPath.startsWith(canonicalBatch)) {
                                outFile.parentFile?.mkdirs()
                                val buffer = ByteArray(16 * 1024)
                                var fileBytes = 0L
                                var skipFile = false
                                outFile.outputStream().use { out ->
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read == -1) break
                                        fileBytes += read
                                        totalExtractedBytes += read
                                        if (fileBytes > MAX_SAVE_BYTES || totalExtractedBytes > MAX_ZIP_EXTRACTED_BYTES) {
                                            skipFile = true
                                            break
                                        }
                                        out.write(buffer, 0, read)
                                    }
                                }
                                if (skipFile || fileBytes <= 0L) {
                                    outFile.delete()
                                } else {
                                    extractedEntries.add(Triple(rawEntryName, outFile, fileBytes))
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        if (extractedEntries.isEmpty()) return emptyList()

        val commonTopFolder = extractedEntries
            .map { it.first.substringBefore('/', "") }
            .distinct()
            .singleOrNull()
            ?.takeIf { it.isNotBlank() }

        val zipBaseName = zipName.substringBeforeLast('.', zipName)
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .ifBlank { commonTopFolder ?: "Folder Backup" }

        val folderSeed = listOfNotNull(
            overrideFolderLabel?.trim()?.takeIf { it.isNotBlank() },
            commonTopFolder ?: zipBaseName
        ).distinct().joinToString("/")
        val representativeRelPath = extractedEntries
            .firstOrNull { isAndroidDataLocation(it.first) }?.first
            ?: extractedEntries.first().first
        val (inferredTitle, inferredCategory, inferredPkg, _) = inferUnifiedAppMetadata(
            uriString = zipUri.toString(),
            folderLabel = folderSeed,
            relativePath = representativeRelPath,
            fileName = zipName,
            packageHintOverride = overridePackageHint
        )

        val finalTitle = overrideAppTitle?.trim()?.takeIf { it.isNotBlank() }
            ?: if (inferredPkg != null || inferredCategory == GameCategory.EMULATOR) inferredTitle else zipBaseName.take(100)
        val finalPkg = overridePackageHint?.trim()?.takeIf { it.isNotBlank() } ?: inferredPkg
        val finalLabel = overrideFolderLabel?.trim()?.takeIf { it.isNotBlank() }
            ?: commonTopFolder
            ?: zipName.substringBeforeLast('.', zipName)

        return extractedEntries.map { (rawPath, file, byteSize) ->
            val preserveTopAsGameFolder = finalTitle == "PPSSPP" &&
                commonTopFolder != null &&
                !commonTopFolder.equals("PSP", ignoreCase = true) &&
                !commonTopFolder.equals("SAVEDATA", ignoreCase = true) &&
                !commonTopFolder.equals("PPSSPP", ignoreCase = true) &&
                !commonTopFolder.equals("PPSSPP_STATE", ignoreCase = true)
            val relPath = if (!preserveTopAsGameFolder &&
                commonTopFolder != null &&
                rawPath.startsWith("$commonTopFolder/")
            ) {
                rawPath.removePrefix("$commonTopFolder/").ifBlank { file.name }
            } else {
                rawPath
            }
            val fileName = rawPath.substringAfterLast('/', rawPath)
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT).take(24)
            DiscoveredSaveFile(
                uriString = Uri.fromFile(file).toString(),
                fileName = fileName.take(160),
                relativePath = relPath.take(300),
                extension = ext,
                sizeBytes = byteSize,
                lastModifiedMs = modifiedMs,
                sourceLabel = finalLabel.take(160),
                inferredGameTitle = finalTitle.take(100),
                inferredCategory = inferredCategory,
                packageHint = finalPkg
            )
        }
    }

    fun buildZipBundleBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val usedNames = HashSet<String>()
        ZipOutputStream(out).use { zos ->
            entries.forEachIndexed { index, (rawPath, bytes) ->
                val cleanPath = rawPath.replace('\\', '/')
                    .trimStart('/')
                    .split('/')
                    .filter { it.isNotBlank() && it != "." && it != ".." }
                    .joinToString("/")
                    .ifBlank { "save_${index + 1}.dat" }

                val uniquePath = if (usedNames.add(cleanPath)) {
                    cleanPath
                } else {
                    val base = cleanPath.substringBeforeLast('.', cleanPath)
                    val ext = cleanPath.substringAfterLast('.', "")
                    if (ext.isNotEmpty()) "${base}_$index.$ext" else "${cleanPath}_$index"
                }

                zos.putNextEntry(ZipEntry(uniquePath))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    suspend fun readAndCompressSave(uriString: String): Result<PreparedSavePayload> =
        withContext(Dispatchers.IO) {
            try {
                val uri = Uri.parse(uriString)
                val rawBytes = if (uri.scheme.equals("ginx-shizuku", ignoreCase = true)) {
                    val absolutePath = uri.getQueryParameter("path")
                        ?: error("Shizuku save file path is missing.")
                    GinxShizukuClient.readFile(context, absolutePath)
                } else {
                    resolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArrayOutputStream()
                        val chunk = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val read = input.read(chunk)
                            if (read == -1) break
                            total += read
                            if (total > MAX_SAVE_BYTES) {
                                error("Save file exceeds 10 MB cloud sync limit.")
                            }
                            buffer.write(chunk, 0, read)
                        }
                        buffer.toByteArray()
                    } ?: error("Unable to open save file from device storage.")
                }

                val sha256 = computeSha256(rawBytes)
                val compressed = gzipCompress(rawBytes)
                if (compressed.size > MAX_COMPRESSED_BYTES) {
                    error("Compressed save exceeds 8 MB cloud limit.")
                }

                Result.success(
                    PreparedSavePayload(
                        originalBytes = rawBytes.size.toLong(),
                        compressedBytes = compressed.size.toLong(),
                        sha256 = sha256,
                        compressedData = compressed
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun decompressGzipAndVerify(compressedBytes: ByteArray, expectedSha256: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            try {
                val raw = gzipDecompress(compressedBytes)
                val actualSha = computeSha256(raw)
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                    error("Integrity check failed: SHA-256 mismatch.")
                }
                Result.success(raw)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun decompressAndVerify(chunksBase64: List<String>, expectedSha256: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            try {
                val joinedBase64 = chunksBase64.joinToString(separator = "")
                val compressed = Base64.decode(joinedBase64, Base64.DEFAULT)
                val raw = gzipDecompress(compressed)
                val actualSha = computeSha256(raw)
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                    error("Integrity check failed: SHA-256 mismatch.")
                }
                Result.success(raw)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun writeBytesToTree(
        treeUriString: String,
        relativePath: String,
        fileName: String,
        bytes: ByteArray,
        targetSubdirPrefix: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val treeUri = Uri.parse(treeUriString)
            var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val treeTail = Uri.decode(currentDocId)
                .substringAfter(':', "")
                .split('/')
                .filter { it.isNotBlank() }

            val rawRelSegments = relativePath.replace('\\', '/')
                .split('/')
                .filter { it.isNotBlank() && it != "." && it != ".." }
            val relDirSegments = if (rawRelSegments.size > 1) rawRelSegments.dropLast(1) else emptyList()

            val prefixSegments = targetSubdirPrefix.orEmpty()
                .replace('\\', '/')
                .split('/')
                .filter { it.isNotBlank() && it != "." && it != ".." }

            val cleanPrefixSegments = stripOverlappingRelPrefix(treeTail, prefixSegments)
            val baseDestSegments = treeTail + cleanPrefixSegments
            var cleanRelDirSegments = stripOverlappingRelPrefix(baseDestSegments, relDirSegments)
            val lastDestSeg = baseDestSegments.lastOrNull()
            if (lastDestSeg != null && lastDestSeg.contains('.')) {
                val pkgIdx = cleanRelDirSegments.indexOfFirst { it.equals(lastDestSeg, ignoreCase = true) }
                if (pkgIdx >= 0) {
                    cleanRelDirSegments = cleanRelDirSegments.drop(pkgIdx + 1)
                }
            }
            val combinedDirs = cleanPrefixSegments + cleanRelDirSegments

            for (dirName in combinedDirs) {
                currentDocId = findOrCreateDirectory(treeUri, currentDocId, dirName)
                    ?: error("Failed to access or create directory '$dirName'.")
            }

            val existingMatches = findChildrenMatchingName(treeUri, currentDocId, fileName)
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId)
            val targetDocUri = if (existingMatches.isNotEmpty()) {
                // Overwrite the oldest existing file first and clean up any older duplicates
                val oldestDocId = existingMatches.first()
                for (extraDocId in existingMatches.drop(1)) {
                    runCatching {
                        DocumentsContract.deleteDocument(
                            resolver,
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, extraDocId)
                        )
                    }
                }
                val oldestUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, oldestDocId)
                val wroteDirectly = runCatching {
                    resolver.openOutputStream(oldestUri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: error("Null output stream")
                }.isSuccess

                if (wroteDirectly) {
                    return@withContext Result.success(oldestUri.toString())
                }
                // If provider rejects "wt", delete oldest and create fresh with the exact same name
                runCatching { DocumentsContract.deleteDocument(resolver, oldestUri) }
                createSafDocumentExactName(parentUri, fileName)
                    ?: error("Could not replace restored save file '$fileName'.")
            } else {
                createSafDocumentExactName(parentUri, fileName)
                    ?: error("Could not create restored save file '$fileName'.")
            }

            (resolver.openOutputStream(targetDocUri, "wt")
                ?: resolver.openOutputStream(targetDocUri, "w"))?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: error("Failed to open output stream for restored file.")

            Result.success(targetDocUri.toString())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun createSafDocumentExactName(parentUri: Uri, fileName: String): Uri? {
        val guessedMime = guessMimeType(fileName)
        val preferredMime = if (guessedMime == "application/octet-stream" && '.' in fileName) {
            "*/*"
        } else {
            guessedMime
        }
        val createdUri = runCatching {
            DocumentsContract.createDocument(resolver, parentUri, preferredMime, fileName)
        }.getOrNull() ?: runCatching {
            DocumentsContract.createDocument(
                resolver,
                parentUri,
                "application/octet-stream",
                fileName
            )
        }.getOrNull() ?: return null

        val actualName = runCatching {
            resolver.query(
                createdUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

        if (!actualName.isNullOrBlank() && actualName != fileName) {
            val renamed = runCatching {
                DocumentsContract.renameDocument(resolver, createdUri, fileName)
            }.getOrNull()
            if (renamed != null) return renamed
        }
        return createdUri
    }

    private fun stripOverlappingRelPrefix(
        destSegments: List<String>,
        relDirSegments: List<String>
    ): List<String> {
        if (destSegments.isEmpty() || relDirSegments.isEmpty()) return relDirSegments
        val maxOverlap = minOf(destSegments.size, relDirSegments.size)
        for (k in maxOverlap downTo 1) {
            val destSuffix = destSegments.subList(destSegments.size - k, destSegments.size)
            val relPrefix = relDirSegments.subList(0, k)
            val matches = destSuffix.indices.all { i ->
                destSuffix[i].equals(relPrefix[i], ignoreCase = true)
            }
            if (matches) {
                return relDirSegments.drop(k)
            }
        }
        return relDirSegments
    }

    data class SafMatch(
        val folder: LinkedFolder,
        val subdirPrefix: String?
    )

    fun extractRelativePathFromTreeUri(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: Uri.decode(treeUri.toString())
        return normalizeRelativeStoragePath(Uri.decode(docId).substringAfter(':', ""))
    }

    private fun extractSafTreeRelativePath(folder: LinkedFolder): String {
        val treeUri = runCatching { Uri.parse(folder.uriString) }.getOrNull() ?: return ""
        return extractRelativePathFromTreeUri(treeUri)
    }

    fun resolveBestSafTargetFolder(
        game: CloudGame,
        linkedFolders: List<LinkedFolder>
    ): SafMatch? {
        val pkg = game.packageHint?.takeIf { it.isNotBlank() }
        val cleanTitle = game.gameTitle.trim()
        val folderLabel = game.folderLabel.trim()
        val knownProfile = KNOWN_GAME_PROFILES.firstOrNull {
            (!pkg.isNullOrBlank() && it.packageName.equals(pkg, ignoreCase = true)) ||
                it.title.equals(cleanTitle, ignoreCase = true)
        }
        val expectedDest = resolveDeviceRelativeDestination(game, linkedFolders)
        val expectsGinxHub = expectedDest.equals(GINX_HUB_REL_PATH, ignoreCase = true) ||
            expectedDest.startsWith("$GINX_HUB_REL_PATH/", ignoreCase = true)

        val safFolders = linkedFolders.filter { folder ->
            if (!folder.isSafTree) return@filter false
            if (expectsGinxHub) return@filter true
            val rel = extractSafTreeRelativePath(folder)
            !rel.equals(GINX_HUB_REL_PATH, ignoreCase = true) &&
                !rel.startsWith("$GINX_HUB_REL_PATH/", ignoreCase = true) &&
                !rel.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true)
        }
        if (safFolders.isEmpty()) return null

        // 1. Exact package match inside a linked SAF tree URI or displayName
        if (!pkg.isNullOrBlank()) {
            safFolders.firstOrNull { folder ->
                val decoded = Uri.decode(folder.uriString)
                decoded.contains(pkg, ignoreCase = true) ||
                    folder.displayName.equals(pkg, ignoreCase = true)
            }?.let { return SafMatch(it, null) }
        }

        // 2. Match decoded tree relative path against expected destination, non-hub folderLabel, or known profile path
        val normalizedLabelPath = normalizeRelativeStoragePath(folderLabel).takeIf {
            it.contains('/') &&
                !it.equals(GINX_HUB_REL_PATH, ignoreCase = true) &&
                !it.startsWith("$GINX_HUB_REL_PATH/", ignoreCase = true)
        }
        val isMyBoy = isMyBoyGbaContext(expectedDest, cleanTitle, pkg)
        val candidatePaths = buildList {
            if (expectedDest.isNotBlank()) add(expectedDest)
            if (normalizedLabelPath != null) add(normalizedLabelPath)
            knownProfile?.expectedSavePathHint?.let { add(normalizeRelativeStoragePath(it)) }
            if (isMyBoy) addAll(MYBOY_DIRECT_PATHS.map { normalizeRelativeStoragePath(it) })
        }.distinct()

        for (candidatePath in candidatePaths) {
            safFolders.firstOrNull { folder ->
                val treeRel = extractSafTreeRelativePath(folder)
                treeRel.isNotBlank() && treeRel.equals(candidatePath, ignoreCase = true)
            }?.let { return SafMatch(it, null) }
        }

        // 3. Ancestor tree match (e.g., user linked "MyBoy" and destination is "MyBoy/save")
        for (candidatePath in candidatePaths) {
            safFolders.firstOrNull { folder ->
                val treeRel = extractSafTreeRelativePath(folder)
                treeRel.isNotBlank() && candidatePath.startsWith("$treeRel/", ignoreCase = true)
            }?.let { folder ->
                val treeRel = extractSafTreeRelativePath(folder)
                val suffix = candidatePath.substring(treeRel.length).trim('/')
                return SafMatch(folder, suffix.takeIf { it.isNotBlank() })
            }
        }

        // 3b. Two-segment suffix match (e.g., user linked "RetroArch/saves" under custom parent like "Games/RetroArch/saves")
        for (candidatePath in candidatePaths) {
            val segs = candidatePath.split('/').filter { it.isNotBlank() }
            if (segs.size >= 2) {
                val tailTwo = segs.takeLast(2).joinToString("/")
                safFolders.firstOrNull { folder ->
                    val treeRel = extractSafTreeRelativePath(folder)
                    treeRel.isNotBlank() && treeRel.endsWith("/$tailTwo", ignoreCase = true)
                }?.let { return SafMatch(it, null) }
            }
        }

        // 4. Match by folderLabel, gameTitle, or non-generic profile path segment
        val leafLabel = folderLabel.substringAfterLast('/')
        val cleanLeafLabel = leafLabel.takeIf {
            it.isNotBlank() &&
                !folderLabel.startsWith(GINX_HUB_REL_PATH, ignoreCase = true) &&
                it.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS
        }
        safFolders.firstOrNull { folder ->
            val name = folder.displayName.trim()
            (cleanLeafLabel != null && name.equals(cleanLeafLabel, ignoreCase = true)) ||
                name.equals(cleanTitle, ignoreCase = true) ||
                (knownProfile != null && knownProfile.expectedSavePathHint.split('/')
                    .any { seg -> seg.equals(name, ignoreCase = true) && seg.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS })
        }?.let { matchedFolder ->
            val hint = knownProfile?.expectedSavePathHint?.let { normalizeRelativeStoragePath(it) }
            val matchedName = matchedFolder.displayName.trim()
            val tailAfterMatch = hint?.split('/')
                ?.dropWhile { !it.equals(matchedName, ignoreCase = true) }
                ?.drop(1)
                ?.joinToString("/")
                ?.takeIf { it.isNotBlank() }
            return SafMatch(matchedFolder, tailAfterMatch)
        }

        // 5. Container tree like Android/data (ONLY for games/apps that actually live in Android/data)
        val belongsInAndroidData = expectedDest.startsWith("Android/data", ignoreCase = true) ||
            isAndroidDataLocation(folderLabel, expectedDest) ||
            (game.resolvedCategory() == GameCategory.ANDROID &&
                knownProfile?.expectedSavePathHint?.startsWith("Android/data", ignoreCase = true) != false)
        if (belongsInAndroidData) {
            safFolders.firstOrNull { folder ->
                val decoded = Uri.decode(folder.uriString).lowercase(Locale.ROOT)
                decoded.endsWith("android/data") || decoded.endsWith("android%2fdata") || folder.displayName.equals("data", ignoreCase = true)
            }?.let { containerFolder ->
                val subPrefix = pkg?.let { "$it/files" }
                    ?: folderLabel.takeIf { it.isNotBlank() && !it.equals("Imported Save", ignoreCase = true) }
                    ?: cleanTitle.replace(' ', '_')
                return SafMatch(containerFolder, subPrefix)
            }
        }

        return null
    }

    fun resolveDeviceRelativeDestination(
        game: CloudGame,
        linkedFolders: List<LinkedFolder>
    ): String {
        val pkg = game.packageHint?.takeIf { it.isNotBlank() }
        val explorerMatch = linkedFolders.firstOrNull { folder ->
            !folder.isSafTree && (
                folder.displayName.equals(game.gameTitle, ignoreCase = true) ||
                    (!pkg.isNullOrBlank() && folder.explorerPackageHint.equals(pkg, ignoreCase = true))
                )
        }
        val knownProfile = KNOWN_GAME_PROFILES.firstOrNull {
            (!pkg.isNullOrBlank() && it.packageName.equals(pkg, ignoreCase = true)) ||
                it.title.equals(game.gameTitle, ignoreCase = true)
        }

        val rawPath = when {
            !explorerMatch?.explorerPathHint.isNullOrBlank() &&
                !isGinxRelativePath(explorerMatch!!.explorerPathHint) -> explorerMatch.explorerPathHint
            knownProfile != null -> knownProfile.expectedSavePathHint
            !pkg.isNullOrBlank() -> "Android/data/$pkg/files"
            !explorerMatch?.explorerPathHint.isNullOrBlank() -> explorerMatch!!.explorerPathHint
            game.folderLabel.isNotBlank() &&
                !game.folderLabel.equals("Imported Save", ignoreCase = true) &&
                !game.folderLabel.equals("Linked Folder", ignoreCase = true) -> {
                if (game.folderLabel.contains('/')) game.folderLabel else "Ginx/${game.folderLabel}"
            }
            else -> "Ginx/${game.gameTitle}"
        }

        return rawPath
            .replace('\\', '/')
            .removePrefix("/storage/emulated/0/")
            .removePrefix("/sdcard/")
            .trim('/')
    }

    fun resolveOriginalDeviceDestination(
        game: CloudGame,
        linkedFolders: List<LinkedFolder>
    ): String? {
        val pkg = game.packageHint?.takeIf { it.isNotBlank() }
        val explorerMatch = linkedFolders.firstOrNull { folder ->
            !folder.isSafTree && (
                folder.displayName.equals(game.gameTitle, ignoreCase = true) ||
                    (!pkg.isNullOrBlank() && folder.explorerPackageHint.equals(pkg, ignoreCase = true))
                )
        }
        val knownProfile = KNOWN_GAME_PROFILES.firstOrNull {
            (!pkg.isNullOrBlank() && it.packageName.equals(pkg, ignoreCase = true)) ||
                it.title.equals(game.gameTitle, ignoreCase = true)
        }

        val rawPath = when {
            !explorerMatch?.explorerPathHint.isNullOrBlank() &&
                !isGinxRelativePath(explorerMatch!!.explorerPathHint) -> explorerMatch.explorerPathHint
            knownProfile != null -> knownProfile.expectedSavePathHint
            !pkg.isNullOrBlank() -> "Android/data/$pkg/files"
            game.folderLabel.isNotBlank() &&
                !game.folderLabel.equals("Imported Save", ignoreCase = true) &&
                !game.folderLabel.equals("Linked Folder", ignoreCase = true) &&
                game.folderLabel.contains('/') -> game.folderLabel
            else -> return null
        }

        val cleaned = normalizeRelativeStoragePath(rawPath)
        if (isGinxRelativePath(cleaned)) {
            return null
        }
        return cleaned
    }

    suspend fun writeBytesToDirectStorage(
        deviceRelativeDest: String,
        relativePath: String,
        fileName: String,
        bytes: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        val destSegments = deviceRelativeDest.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        val rawRelSegments = relativePath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        val relDirs = if (rawRelSegments.size > 1) rawRelSegments.dropLast(1) else emptyList()
        val cleanRelDirs = stripOverlappingRelPrefix(destSegments, relDirs)
        val combinedRelDir = (destSegments + cleanRelDirs).joinToString("/")
        val isShizukuWritablePath = combinedRelDir.startsWith("Android/data/", ignoreCase = true) ||
            combinedRelDir.startsWith("Android/obb/", ignoreCase = true)

        if (isShizukuWritablePath) {
            val shizukuPath = (combinedRelDir.split('/') + fileName).joinToString("/")
            @Suppress("DEPRECATION")
            val extRoot = Environment.getExternalStorageDirectory()
            if (extRoot != null) {
                val shizukuWrite = runCatching {
                    GinxShizukuClient.writeFile(
                        context = context,
                        absolutePath = File(extRoot, shizukuPath).absolutePath,
                        bytes = bytes
                    )
                }
                if (shizukuWrite.isSuccess) return@withContext shizukuWrite
            }
        }

        val directFileRes = runCatching {
            @Suppress("DEPRECATION")
            val extRoot = Environment.getExternalStorageDirectory()
                ?: error("Shared device storage unavailable.")
            var targetDir = extRoot
            for (seg in (destSegments + cleanRelDirs)) {
                targetDir = File(targetDir, seg)
            }
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                error("Direct write blocked by Android scoped storage.")
            }

            val existingMatches = targetDir.listFiles()
                ?.filter { it.isFile && (it.name == fileName || it.name.equals(fileName, ignoreCase = true)) }
                ?.sortedBy { it.lastModified() }
                .orEmpty()

            val targetFile = if (existingMatches.isNotEmpty()) {
                val oldest = existingMatches.first()
                existingMatches.drop(1).forEach { runCatching { it.delete() } }
                oldest
            } else {
                File(targetDir, fileName)
            }

            targetFile.outputStream().use { out ->
                out.write(bytes)
                out.flush()
            }
            targetFile.absolutePath
        }
        if (directFileRes.isSuccess) return@withContext directFileRes

        // Android 10+: MediaStore.Files supports writing directly to Documents/ and Download/ subdirectories
        val isMediaStoreWritableRoot = combinedRelDir.startsWith("${Environment.DIRECTORY_DOCUMENTS}/", ignoreCase = true) ||
            combinedRelDir.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true) ||
            combinedRelDir.startsWith("${Environment.DIRECTORY_DOWNLOADS}/", ignoreCase = true) ||
            combinedRelDir.equals(Environment.DIRECTORY_DOWNLOADS, ignoreCase = true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isMediaStoreWritableRoot) {
            val mediaRes = runCatching {
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relWithSlash = "$combinedRelDir/"
                val projection = arrayOf(MediaStore.Files.FileColumns._ID)
                val selection = "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?) AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
                val selectionArgs = arrayOf(relWithSlash, combinedRelDir, fileName)

                val existingUri = resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                    if (cursor.moveToFirst()) ContentUris.withAppendedId(collection, cursor.getLong(0)) else null
                }
                if (existingUri != null) {
                    val overwrote = runCatching {
                        resolver.openOutputStream(existingUri, "wt")?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } ?: error("Null stream")
                    }.isSuccess
                    if (overwrote) return@runCatching "$combinedRelDir/$fileName"
                    runCatching { resolver.delete(existingUri, null, null) }
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(fileName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relWithSlash)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val itemUri = resolver.insert(collection, values)
                    ?: error("Unable to create file in $combinedRelDir")
                resolver.openOutputStream(itemUri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("Failed to write bytes to $combinedRelDir/$fileName")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
                "$combinedRelDir/$fileName"
            }
            if (mediaRes.isSuccess) return@withContext mediaRes
        }

        directFileRes
    }

    fun buildInitialDocumentTreeUri(relativeDestPath: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val clean = normalizeRelativeStoragePath(relativeDestPath)
        if (clean.isBlank()) return null

        @Suppress("DEPRECATION")
        val extRoot = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()
        var targetRel = clean
        if (extRoot != null) {
            val exactDir = resolveExactStorageDir(extRoot, clean)
            if (exactDir != null) {
                targetRel = clean
            } else {
                val caseInsensitive = resolveCaseInsensitiveStorageDir(extRoot, clean)
                if (caseInsensitive != null) {
                    targetRel = caseInsensitive.second
                } else {
                    val segments = clean.split('/').filter { it.isNotBlank() }
                    for (endIndex in segments.size - 1 downTo 1) {
                        val existingParent = resolveCaseInsensitiveStorageDir(
                            extRoot,
                            segments.take(endIndex).joinToString("/")
                        )
                        if (existingParent != null) {
                            targetRel = existingParent.second
                            break
                        }
                    }
                    if (targetRel == clean && isMyBoyGbaContext(clean, null, null)) {
                        val myBoyFallback = MYBOY_DIRECT_PATHS.firstNotNullOfOrNull { candidate ->
                            resolveCaseInsensitiveStorageDir(extRoot, candidate)?.second
                        }
                        if (myBoyFallback != null) {
                            targetRel = myBoyFallback
                        }
                    }
                }
            }
        }

        return runCatching {
            DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "primary:$targetRel"
            )
        }.getOrNull()
    }

    data class FolderPathCandidate(
        val appTitle: String,
        val relativePath: String,
        val packageHint: String?
    )

    fun parseClipboardFolderCandidate(rawClipboardText: String): FolderPathCandidate? {
        val trimmed = rawClipboardText.trim()
        if (trimmed.isBlank() || trimmed.length > 350 || '\n' in trimmed) return null
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return null

        val unquoted = trimmed
            .removePrefix("Path:")
            .removePrefix("path:")
            .trim()
            .trim('"', '\'')
            .replace('\\', '/')

        val normalized = when {
            unquoted.startsWith("/storage/emulated/0/", ignoreCase = true) ->
                unquoted.substring("/storage/emulated/0/".length)
            unquoted.startsWith("/sdcard/", ignoreCase = true) ->
                unquoted.substring("/sdcard/".length)
            unquoted.startsWith("storage/emulated/0/", ignoreCase = true) ->
                unquoted.substring("storage/emulated/0/".length)
            unquoted.startsWith("/") -> unquoted.trimStart('/')
            else -> unquoted
        }.trim('/')

        if (normalized.isBlank() || !normalized.contains('/')) return null
        if (normalized.contains(context.packageName, ignoreCase = true)) return null
        if (normalized.contains("Restored/Extracted", ignoreCase = true)) return null

        val lastSegment = normalized.substringAfterLast('/')
        if (lastSegment.substringAfterLast('.', "").lowercase(Locale.ROOT) in SAVE_EXTENSIONS ||
            lastSegment.endsWith(".zip", ignoreCase = true)
        ) {
            // If user copied a file path, lift to its parent folder
            val parent = normalized.substringBeforeLast('/', "")
            if (parent.isBlank()) return null
            val meta = inferUnifiedAppMetadata(
                uriString = parent,
                folderLabel = parent.substringAfterLast('/'),
                relativePath = parent,
                fileName = ""
            )
            return FolderPathCandidate(
                appTitle = meta.title,
                relativePath = parent.take(240),
                packageHint = meta.packageHint
            )
        }

        val meta = inferUnifiedAppMetadata(
            uriString = normalized,
            folderLabel = lastSegment,
            relativePath = normalized,
            fileName = ""
        )
        return FolderPathCandidate(
            appTitle = meta.title,
            relativePath = normalized.take(240),
            packageHint = meta.packageHint
        )
    }

    fun normalizeRelativeStoragePath(rawPath: String): String {
        var cleaned = rawPath.trim().trim('"', '\'').replace('\\', '/')
        val prefixes = listOf(
            "/storage/emulated/0/",
            "storage/emulated/0/",
            "/sdcard/",
            "sdcard/",
            "Internal shared storage/",
            "Internal storage/",
            "primary:"
        )
        for (prefix in prefixes) {
            if (cleaned.startsWith(prefix, ignoreCase = true)) {
                cleaned = cleaned.substring(prefix.length)
            }
        }
        return cleaned.trim('/')
    }

    private fun isGinxRelativePath(rawPath: String): Boolean {
        val cleaned = normalizeRelativeStoragePath(rawPath)
        return cleaned.isBlank() ||
            cleaned.equals(GINX_HUB_REL_PATH, ignoreCase = true) ||
            cleaned.startsWith("$GINX_HUB_REL_PATH/", ignoreCase = true) ||
            cleaned.equals("Ginx", ignoreCase = true) ||
            cleaned.startsWith("Ginx/", ignoreCase = true)
    }

    fun inferTitleFromManualPath(rawPath: String): Pair<String, String?> {
        val cleanRel = normalizeRelativeStoragePath(rawPath)
        val pkg = extractPackageNameFromPath(cleanRel)
        val knownByPkg = pkg?.let { p ->
            KNOWN_GAME_PROFILES.firstOrNull { it.packageName.equals(p, ignoreCase = true) }
        }
        if (knownByPkg != null) {
            return knownByPkg.title to knownByPkg.packageName
        }
        if (isMyBoyGbaContext(cleanRel, null, pkg)) {
            return "My Boy! GBA" to "com.fastemulator.gba"
        }
        val segments = cleanRel.split('/').filter { it.isNotBlank() }
        val nonGeneric = segments.lastOrNull { it.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS }
            ?: segments.lastOrNull()
            ?: "App Saves"
        val title = if (pkg != null) {
            tryResolveInstalledAppLabel(pkg) ?: formatPackageOrFolderTitle(pkg)
        } else {
            formatPackageOrFolderTitle(nonGeneric)
        }
        return title to pkg
    }

    private fun isMyBoyGbaContext(
        cleanRel: String,
        appTitle: String?,
        packageHint: String?
    ): Boolean {
        val scope = "${cleanRel.lowercase(Locale.ROOT)} ${appTitle.orEmpty().lowercase(Locale.ROOT)} ${packageHint.orEmpty().lowercase(Locale.ROOT)}"
        val hasMyBoyMarker = "myboy" in scope ||
            "my boy" in scope ||
            "com.fastemulator.gba" in scope ||
            "com.fastemulator.gbafree" in scope
        val hasOldBoyMarker = "myoldboy" in scope ||
            "my oldboy" in scope ||
            "com.fastemulator.gbc" in scope
        return hasMyBoyMarker && !hasOldBoyMarker
    }

    private fun resolveExactStorageDir(baseDir: File, relPath: String): File? {
        val segments = relPath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) return null
        var current = baseDir
        for (seg in segments) {
            current = File(current, seg)
        }
        return current.takeIf { it.exists() && it.isDirectory }
    }

    private fun resolveCaseInsensitiveStorageDir(baseDir: File, relPath: String): Pair<File, String>? {
        val segments = relPath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) return null
        var current = baseDir
        val resolvedSegments = mutableListOf<String>()
        for (seg in segments) {
            val exact = File(current, seg)
            if (exact.exists() && exact.isDirectory) {
                current = exact
                resolvedSegments.add(exact.name)
                continue
            }
            val matched = runCatching {
                current.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
            }.getOrNull() ?: return null
            current = matched
            resolvedSegments.add(matched.name)
        }
        return current to resolvedSegments.joinToString("/")
    }

    suspend fun scanFolderPathDetailed(
        relativeFolderPath: String,
        appTitleOverride: String,
        packageHintOverride: String?,
        linkedFolders: List<LinkedFolder> = emptyList(),
        includeAllAppData: Boolean = true
    ): FolderScanOutcome = withContext(Dispatchers.IO) {
        val cleanRel = normalizeRelativeStoragePath(relativeFolderPath)
        if (cleanRel.isBlank()) {
            return@withContext FolderScanOutcome(emptyList(), folderNotFound = true)
        }

        val resolvedPkg = packageHintOverride?.takeIf { it.isNotBlank() }
            ?: extractPackageNameFromPath(cleanRel)
        val resolvedTitle = appTitleOverride.trim().ifBlank {
            inferTitleFromManualPath(cleanRel).first
        }
        val isMyBoyGba = isMyBoyGbaContext(cleanRel, resolvedTitle, resolvedPkg)

        val isGinxRoot = cleanRel.equals(GINX_HUB_REL_PATH, ignoreCase = true)

        // 1. Check if any persisted SAF tree already covers this path or an ancestor of it
        val safCandidates = linkedFolders.filter { it.isSafTree }
        val safSearchPaths = if (isMyBoyGba) {
            (listOf(cleanRel) + MYBOY_SAF_PATHS).distinctBy { it.lowercase(Locale.ROOT) }
        } else {
            listOf(cleanRel)
        }
        var emptyPrimarySafMatched = false
        for ((pathIdx, searchPath) in safSearchPaths.withIndex()) {
            for (safFolder in safCandidates) {
                val treeUri = runCatching { Uri.parse(safFolder.uriString) }.getOrNull() ?: continue
                val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
                val treeRel = normalizeRelativeStoragePath(Uri.decode(rootDocId).substringAfter(':', ""))
                val matchesTree = treeRel.isBlank() ||
                    searchPath.equals(treeRel, ignoreCase = true) ||
                    searchPath.startsWith("$treeRel/", ignoreCase = true)
                if (!matchesTree) continue

                val subPath = if (treeRel.isBlank()) {
                    searchPath
                } else {
                    searchPath.substring(treeRel.length).trimStart('/')
                }
                var targetDocId: String? = rootDocId
                if (subPath.isNotBlank()) {
                    for (seg in subPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }) {
                        targetDocId = targetDocId?.let { findChildDirectoryByName(treeUri, it, seg) }
                        if (targetDocId == null) break
                    }
                }
                if (targetDocId != null) {
                    val isBareRootFolder = searchPath.equals("MyBoy", ignoreCase = true) ||
                        searchPath.equals("Documents/MyBoy", ignoreCase = true)
                    val results = mutableListOf<DiscoveredSaveFile>()
                    walkTree(
                        treeUri = treeUri,
                        treeUriString = safFolder.uriString,
                        parentDocId = targetDocId,
                        currentRelPath = "",
                        folderLabel = resolvedTitle,
                        depth = 0,
                        results = results,
                        includeAllAppData = if (isMyBoyGba && isBareRootFolder) false else includeAllAppData,
                        appTitleOverride = resolvedTitle,
                        packageHintOverride = resolvedPkg,
                        skipRestoredDir = isGinxRoot
                    )
                    if (results.isNotEmpty() || !isMyBoyGba) {
                        return@withContext FolderScanOutcome(
                            files = results.sortedByDescending { it.lastModifiedMs },
                            scannedVia = "SAF"
                        )
                    }
                    if (pathIdx == 0) {
                        emptyPrimarySafMatched = true
                    }
                }
            }
        }
        if (emptyPrimarySafMatched) {
            return@withContext FolderScanOutcome(
                files = emptyList(),
                scannedVia = "SAF"
            )
        }

        // 2. Use Shizuku for protected Android app folders when SAF did not provide access.
        val isProtectedAndroidPath = cleanRel.startsWith("Android/data", ignoreCase = true) ||
            cleanRel.startsWith("Android/obb", ignoreCase = true)
        if (isProtectedAndroidPath) {
            val absolutePath = File(Environment.getExternalStorageDirectory(), cleanRel).absolutePath
            val shizukuScan = runCatching {
                GinxShizukuClient.scanFolder(context, absolutePath)
            }
            if (shizukuScan.isSuccess) {
                val results = mutableListOf<DiscoveredSaveFile>()
                val entries = JSONArray(shizukuScan.getOrThrow())
                for (index in 0 until entries.length()) {
                    val entry = entries.optJSONObject(index) ?: continue
                    val filePath = entry.optString("path")
                    val name = entry.optString("name")
                    if (filePath.isBlank() || name.isBlank()) continue
                    val size = entry.optLong("size", 0L)
                    val modified = entry.optLong("modified", 0L)
                    val relativePath = filePath.removePrefix(absolutePath)
                        .trimStart(File.separatorChar)
                        .replace(File.separatorChar, '/')
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val metadata = inferUnifiedAppMetadata(
                        uriString = filePath,
                        folderLabel = resolvedTitle,
                        relativePath = relativePath,
                        fileName = name,
                        packageHintOverride = resolvedPkg
                    )
                    if (isEligibleSaveOrAppDataFile(name, ext, size, metadata.category)) {
                        results.add(
                            DiscoveredSaveFile(
                                uriString = Uri.Builder()
                                    .scheme("ginx-shizuku")
                                    .authority("file")
                                    .appendQueryParameter("path", filePath)
                                    .build()
                                    .toString(),
                                fileName = name.take(160),
                                relativePath = relativePath.take(300),
                                extension = ext.take(24),
                                sizeBytes = size,
                                lastModifiedMs = modified.coerceAtLeast(0L),
                                sourceLabel = resolvedTitle.ifBlank { metadata.sourceLabel }.take(160),
                                inferredGameTitle = resolvedTitle.ifBlank { metadata.title }.take(100),
                                inferredCategory = metadata.category,
                                packageHint = resolvedPkg ?: metadata.packageHint
                            )
                        )
                    }
                    if (results.size >= MAX_SCAN_RESULTS) break
                }
                return@withContext FolderScanOutcome(
                    files = results.sortedByDescending { it.lastModifiedMs },
                    scannedVia = "Shizuku"
                )
            }
        }

        // 3. Check direct filesystem access on shared storage
        @Suppress("DEPRECATION")
        val extRoot = Environment.getExternalStorageDirectory()
            ?: return@withContext FolderScanOutcome(emptyList(), accessBlocked = true)
        var rootDir = extRoot
        cleanRel.split('/').filter { it.isNotBlank() && it != "." && it != ".." }.forEach { seg ->
            rootDir = File(rootDir, seg)
        }

        val exactChildren = runCatching { rootDir.listFiles() }.getOrNull()
        if (exactChildren != null) {
            val results = mutableListOf<DiscoveredSaveFile>()
            walkDirectDir(
                rootDir = rootDir,
                currentDir = rootDir,
                baseRelPath = cleanRel,
                appTitleOverride = resolvedTitle,
                packageHintOverride = resolvedPkg,
                depth = 0,
                results = results,
                includeAllAppData = includeAllAppData,
                skipRestoredDir = isGinxRoot
            )
            if (results.isNotEmpty() || !isMyBoyGba) {
                val scopedStorageMayHideNonMedia = results.isEmpty() &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    !Environment.isExternalStorageManager()
                return@withContext FolderScanOutcome(
                    files = results.sortedByDescending { it.lastModifiedMs },
                    accessBlocked = scopedStorageMayHideNonMedia,
                    scannedVia = "DirectStorage"
                )
            }
        }

        // Case-insensitive direct match (e.g. "MyBoy/Save" -> "MyBoy/save")
        val caseInsensitiveMatch = resolveCaseInsensitiveStorageDir(extRoot, cleanRel)
        if (caseInsensitiveMatch != null) {
            val (ciDir, ciRel) = caseInsensitiveMatch
            val ciChildren = runCatching { ciDir.listFiles() }.getOrNull()
            if (ciChildren != null) {
                val results = mutableListOf<DiscoveredSaveFile>()
                walkDirectDir(
                    rootDir = ciDir,
                    currentDir = ciDir,
                    baseRelPath = ciRel,
                    appTitleOverride = resolvedTitle,
                    packageHintOverride = resolvedPkg,
                    depth = 0,
                    results = results,
                    includeAllAppData = includeAllAppData,
                    skipRestoredDir = isGinxRoot
                )
                if (results.isNotEmpty() || !isMyBoyGba) {
                    val scopedStorageMayHideNonMedia = results.isEmpty() &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        !Environment.isExternalStorageManager()
                    return@withContext FolderScanOutcome(
                        files = results.sortedByDescending { it.lastModifiedMs },
                        accessBlocked = scopedStorageMayHideNonMedia,
                        scannedVia = "DirectStorage"
                    )
                }
            }
        }

        // For My Boy! GBA specifically, probe alternate shared storage locations when primary path has no readable files
        if (isMyBoyGba) {
            var anyExistingAltDir = false
            for (altPath in MYBOY_DIRECT_PATHS) {
                if (altPath == cleanRel) continue
                val (altDir, altRel) = resolveCaseInsensitiveStorageDir(extRoot, altPath) ?: continue
                anyExistingAltDir = true
                val altChildren = runCatching { altDir.listFiles() }.getOrNull() ?: continue
                if (altChildren.isEmpty()) continue
                val isBareRootFolder = altPath.equals("MyBoy", ignoreCase = true) ||
                    altPath.equals("Documents/MyBoy", ignoreCase = true)
                val results = mutableListOf<DiscoveredSaveFile>()
                walkDirectDir(
                    rootDir = altDir,
                    currentDir = altDir,
                    baseRelPath = altRel,
                    appTitleOverride = resolvedTitle,
                    packageHintOverride = resolvedPkg ?: "com.fastemulator.gba",
                    depth = 0,
                    results = results,
                    includeAllAppData = if (isBareRootFolder) false else includeAllAppData
                )
                if (results.isNotEmpty()) {
                    return@withContext FolderScanOutcome(
                        files = results.sortedByDescending { it.lastModifiedMs },
                        scannedVia = "DirectStorage"
                    )
                }
            }
            if (anyExistingAltDir && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                return@withContext FolderScanOutcome(emptyList(), accessBlocked = true)
            }
        }

        val isProtectedAndroidDir = cleanRel.startsWith("Android/data", ignoreCase = true) ||
            cleanRel.startsWith("Android/obb", ignoreCase = true)
        if (isProtectedAndroidDir || (rootDir.exists() && rootDir.isDirectory && !rootDir.canRead())) {
            FolderScanOutcome(emptyList(), accessBlocked = true)
        } else if (!rootDir.exists() && caseInsensitiveMatch == null) {
            FolderScanOutcome(emptyList(), folderNotFound = true)
        } else {
            FolderScanOutcome(emptyList(), accessBlocked = true)
        }
    }

    suspend fun scanDirectFolderPath(
        relativeFolderPath: String,
        appTitleOverride: String,
        packageHintOverride: String?
    ): List<DiscoveredSaveFile> = scanFolderPathDetailed(
        relativeFolderPath = relativeFolderPath,
        appTitleOverride = appTitleOverride,
        packageHintOverride = packageHintOverride,
        linkedFolders = emptyList(),
        includeAllAppData = true
    ).files

    private fun walkDirectDir(
        rootDir: File,
        currentDir: File,
        baseRelPath: String,
        appTitleOverride: String,
        packageHintOverride: String?,
        depth: Int,
        results: MutableList<DiscoveredSaveFile>,
        includeAllAppData: Boolean = true,
        skipRestoredDir: Boolean = false
    ) {
        if (depth > MAX_SCAN_DEPTH || results.size >= MAX_SCAN_RESULTS) return
        val children = currentDir.listFiles() ?: return
        for (child in children) {
            if (results.size >= MAX_SCAN_RESULTS) break
            val name = child.name
            if (child.isDirectory) {
                val lowerDir = name.lowercase(Locale.ROOT)
                val skipDir = (skipRestoredDir && depth == 0 && lowerDir == GINX_RESTORED_DIR_NAME.lowercase(Locale.ROOT)) ||
                    (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                    (includeAllAppData && lowerDir in IGNORED_APP_DATA_DIRS)
                if (!skipDir) {
                    walkDirectDir(
                        rootDir = rootDir,
                        currentDir = child,
                        baseRelPath = baseRelPath,
                        appTitleOverride = appTitleOverride,
                        packageHintOverride = packageHintOverride,
                        depth = depth + 1,
                        results = results,
                        includeAllAppData = includeAllAppData,
                        skipRestoredDir = false
                    )
                }
            } else if (child.isFile) {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val size = child.length()
                val relToFolder = child.relativeTo(rootDir).path.replace('\\', '/')
                val metadata = inferUnifiedAppMetadata(
                    uriString = "$baseRelPath/$relToFolder",
                    folderLabel = appTitleOverride,
                    relativePath = relToFolder,
                    fileName = name,
                    packageHintOverride = packageHintOverride
                )
                if (isEligibleSaveOrAppDataFile(name, ext, size, metadata.category)) {
                    val (inferredTitle, inferredCategory, inferredPkg, resolvedLabel) = metadata
                    results.add(
                        DiscoveredSaveFile(
                            uriString = Uri.fromFile(child).toString(),
                            fileName = name.take(160),
                            relativePath = relToFolder.take(300),
                            extension = ext.take(24),
                            sizeBytes = size,
                            lastModifiedMs = child.lastModified().coerceAtLeast(0L),
                            sourceLabel = appTitleOverride.ifBlank { resolvedLabel }.take(160),
                            inferredGameTitle = appTitleOverride.ifBlank { inferredTitle }.take(100),
                            inferredCategory = inferredCategory,
                            packageHint = packageHintOverride?.takeIf { it.isNotBlank() } ?: inferredPkg
                        )
                    )
                }
            }
        }
    }

    private fun isEligibleSaveOrAppDataFile(
        fileName: String,
        ext: String,
        sizeBytes: Long,
        category: GameCategory
    ): Boolean {
        if (sizeBytes !in 1..MAX_SAVE_BYTES) return false
        val lower = fileName.lowercase(Locale.ROOT)
        if (lower in IGNORED_APP_DATA_FILENAMES || isGinxReadmeVariant(lower)) return false

        val isAndroidAppSave = category == GameCategory.ANDROID || category == GameCategory.OTHER
        val fileNameWithoutExtension = lower.substringBeforeLast('.', lower)
        val isNumberedGameNameSave = isAndroidAppSave &&
            Regex("""^\d+\.[^.]+$""").matches(lower)

        if (ext !in ALLOWED_SAVE_EXTENSIONS && !isNumberedGameNameSave) return false

        if (ext == "bin" || ext == "dat") {
            if (isAndroidAppSave && !fileNameWithoutExtension.contains("user") &&
                !fileNameWithoutExtension.contains("save") &&
                !(ext == "bin" && fileNameWithoutExtension.any { it.isDigit() })
            ) {
                return false
            }
        }

        if (ext == "json" && isAndroidAppSave && fileNameWithoutExtension.none { it.isDigit() }) {
            return false
        }

        return true
    }

    private fun isGinxReadmeVariant(fileName: String): Boolean {
        val lower = fileName.trim().lowercase(Locale.ROOT)
        return lower == "ginx_readme.txt" || GINX_README_DUP_REGEX.matches(lower)
    }

    private fun cleanupDuplicateGinxReadmeMediaStore() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf(
                "${Environment.DIRECTORY_DOCUMENTS}/$GINX_HUB_FOLDER_NAME%",
                "GINX_README%"
            )
            var keptPrimary = false
            resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val lower = displayName.lowercase(Locale.ROOT)
                    val isDup = GINX_README_DUP_REGEX.matches(lower)
                    val isExtraPrimary = lower == "ginx_readme.txt" && keptPrimary
                    if (lower == "ginx_readme.txt" && !keptPrimary) {
                        keptPrimary = true
                    } else if (isDup || isExtraPrimary) {
                        val rowUri = ContentUris.withAppendedId(collection, id)
                        runCatching { resolver.delete(rowUri, null, null) }
                    }
                }
            }
        }
    }

    suspend fun ensureGinxDirectoryExists(hubTreeUriString: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            ginxDirMutex.withLock {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        cleanupDuplicateGinxReadmeMediaStore()

                        // If Documents/Ginx already exists on shared storage or via SAF, never create a duplicate README
                        @Suppress("DEPRECATION")
                        val extRoot = Environment.getExternalStorageDirectory()
                        val directGinxDir = extRoot?.let {
                            File(File(it, Environment.DIRECTORY_DOCUMENTS), GINX_HUB_FOLDER_NAME)
                        }
                        if (directGinxDir != null && directGinxDir.exists() && directGinxDir.isDirectory) {
                            return@withLock true
                        }
                        if (!hubTreeUriString.isNullOrBlank()) {
                            val treeUri = runCatching { Uri.parse(hubTreeUriString) }.getOrNull()
                            val rootDocId = treeUri?.let {
                                runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull()
                            }
                            if (treeUri != null && rootDocId != null) {
                                return@withLock true
                            }
                        }

                        val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        val projection = arrayOf(MediaStore.Files.FileColumns._ID)
                        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                        val selectionArgs = arrayOf("${Environment.DIRECTORY_DOCUMENTS}/$GINX_HUB_FOLDER_NAME%")
                        val alreadyHasEntry = resolver.query(collection, projection, selection, selectionArgs, null)
                            ?.use { it.moveToFirst() } == true
                        if (!alreadyHasEntry) {
                            val values = ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, GINX_README_FILENAME)
                                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                                put(
                                    MediaStore.MediaColumns.RELATIVE_PATH,
                                    "${Environment.DIRECTORY_DOCUMENTS}/$GINX_HUB_FOLDER_NAME/"
                                )
                                put(MediaStore.MediaColumns.IS_PENDING, 1)
                            }
                            val itemUri = resolver.insert(collection, values)
                            if (itemUri != null) {
                                resolver.openOutputStream(itemUri, "wt")?.use { out ->
                                    out.write(GINX_README_CONTENT.toByteArray(Charsets.UTF_8))
                                    out.flush()
                                }
                                values.clear()
                                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                                resolver.update(itemUri, values, null, null)
                            }
                        }
                        cleanupDuplicateGinxReadmeMediaStore()
                        true
                    }.getOrDefault(false)
                } else {
                    runCatching {
                        @Suppress("DEPRECATION")
                        val docsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                        val ginxDir = File(docsDir, GINX_HUB_FOLDER_NAME)
                        if (!ginxDir.exists()) ginxDir.mkdirs()
                        ginxDir.listFiles()?.forEach { f ->
                            if (f.isFile && GINX_README_DUP_REGEX.matches(f.name.lowercase(Locale.ROOT)) && f.length() <= 512L) {
                                runCatching { f.delete() }
                            }
                        }
                        val readme = File(ginxDir, GINX_README_FILENAME)
                        if (!readme.exists()) {
                            readme.writeText(GINX_README_CONTENT)
                        }
                        ginxDir.exists() && ginxDir.isDirectory
                    }.getOrDefault(false)
                }
            }
        }

    suspend fun scanGinxHub(
        hubTreeUriString: String?,
        linkedFolders: List<LinkedFolder> = emptyList()
    ): GinxHubScanResult = withContext(Dispatchers.IO) {
        val effectiveHubUri = hubTreeUriString?.takeIf { it.isNotBlank() }
            ?: linkedFolders.firstOrNull { folder ->
                if (!folder.isSafTree) return@firstOrNull false
                val rel = extractSafTreeRelativePath(folder)
                rel.equals(GINX_HUB_REL_PATH, ignoreCase = true) ||
                    rel.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true)
            }?.uriString

        ensureGinxDirectoryExists(effectiveHubUri)

        // 1. Prefer persisted SAF grant on Documents/Ginx (or Documents)
        if (!effectiveHubUri.isNullOrBlank()) {
            val treeUri = runCatching { Uri.parse(effectiveHubUri) }.getOrNull()
            if (treeUri != null) {
                val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                if (rootDocId != null) {
                    val treeRel = normalizeRelativeStoragePath(Uri.decode(rootDocId).substringAfter(':', ""))
                    val ginxDocId = if (treeRel.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true)) {
                        findOrCreateDirectory(treeUri, rootDocId, GINX_HUB_FOLDER_NAME)
                    } else {
                        rootDocId
                    }

                    if (ginxDocId != null) {
                        val results = mutableListOf<DiscoveredSaveFile>()
                        val subfolders = mutableListOf<String>()
                        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, ginxDocId)
                        val projection = arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE,
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED
                        )
                        val queried = runCatching {
                            val cursor = resolver.query(childrenUri, projection, null, null, null)
                                ?: throw IllegalStateException("SAF query returned a null cursor")
                            cursor.use {
                                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                                while (cursor.moveToNext() && results.size < MAX_SCAN_RESULTS) {
                                    val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "unknown" else "unknown"
                                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "" else ""
                                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L

                                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                        val lower = name.lowercase(Locale.ROOT)
                                        val skipDir = lower == GINX_RESTORED_DIR_NAME.lowercase(Locale.ROOT) ||
                                            (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                                            lower in IGNORED_APP_DATA_DIRS
                                        if (!skipDir) {
                                            subfolders.add(name)
                                            val (_, subPkg) = inferTitleFromManualPath("$GINX_HUB_REL_PATH/$name")
                                            walkTree(
                                                treeUri = treeUri,
                                                treeUriString = effectiveHubUri,
                                                parentDocId = docId,
                                                currentRelPath = "",
                                                folderLabel = name,
                                                depth = 0,
                                                results = results,
                                                includeAllAppData = true,
                                                appTitleOverride = null,
                                                packageHintOverride = subPkg
                                            )
                                        }
                                    } else {
                                        if (GINX_README_DUP_REGEX.matches(name.lowercase(Locale.ROOT)) && size <= 512L) {
                                            runCatching {
                                                DocumentsContract.deleteDocument(
                                                    resolver,
                                                    DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                                )
                                            }
                                            continue
                                        }
                                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                        val resolvedSize = if (size > 0L) size else {
                                            readLimitedBytesFromUri(docUri)?.size?.toLong() ?: 0L
                                        }
                                        val meta = inferUnifiedAppMetadata(
                                            uriString = docUri.toString(),
                                            folderLabel = GINX_HUB_FOLDER_NAME,
                                            relativePath = name,
                                            fileName = name
                                        )
                                        if (isEligibleSaveOrAppDataFile(name, ext, resolvedSize, meta.category)) {
                                            results.add(
                                                DiscoveredSaveFile(
                                                    uriString = docUri.toString(),
                                                    fileName = name.take(160),
                                                    relativePath = name.take(300),
                                                    extension = ext.take(24),
                                                    sizeBytes = resolvedSize,
                                                    lastModifiedMs = modified.coerceAtLeast(0L),
                                                    sourceLabel = "$GINX_HUB_REL_PATH/${meta.title}",
                                                    inferredGameTitle = meta.title,
                                                    inferredCategory = meta.category,
                                                    packageHint = meta.packageHint
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }.isSuccess

                        if (queried) {
                            return@withContext GinxHubScanResult(
                                files = results.sortedByDescending { it.lastModifiedMs },
                                subfolders = subfolders.distinct().sorted(),
                                hasSafGrant = true,
                                accessBlocked = false,
                                scannedVia = "SAF"
                            )
                        }
                    }
                }
            }
        }

        // 2. Fallback: direct File scan + MediaStore.Files scan (Android 10+ scoped storage compatibility)
        @Suppress("DEPRECATION")
        val extRoot = Environment.getExternalStorageDirectory()
        val ginxDir = if (extRoot != null) File(File(extRoot, Environment.DIRECTORY_DOCUMENTS), GINX_HUB_FOLDER_NAME) else null
        val children = runCatching { ginxDir?.listFiles() }.getOrNull()
        val results = mutableListOf<DiscoveredSaveFile>()
        val subfolders = LinkedHashSet<String>()
        if (ginxDir != null && children != null) {
            for (child in children) {
                if (results.size >= MAX_SCAN_RESULTS) break
                val name = child.name
                if (child.isDirectory) {
                    val lower = name.lowercase(Locale.ROOT)
                    val skipDir = lower == GINX_RESTORED_DIR_NAME.lowercase(Locale.ROOT) ||
                        (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                        lower in IGNORED_APP_DATA_DIRS
                    if (!skipDir) {
                        subfolders.add(name)
                        val (_, subPkg) = inferTitleFromManualPath("$GINX_HUB_REL_PATH/$name")
                        walkDirectDir(
                            rootDir = child,
                            currentDir = child,
                            baseRelPath = "$GINX_HUB_REL_PATH/$name",
                            appTitleOverride = "",
                            packageHintOverride = subPkg,
                            depth = 0,
                            results = results,
                            includeAllAppData = true
                        )
                    }
                } else if (child.isFile) {
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val size = child.length()
                    if (GINX_README_DUP_REGEX.matches(name.lowercase(Locale.ROOT)) && size <= 512L) {
                        runCatching { child.delete() }
                        continue
                    }
                    val meta = inferUnifiedAppMetadata(
                        uriString = "$GINX_HUB_REL_PATH/$name",
                        folderLabel = GINX_HUB_FOLDER_NAME,
                        relativePath = name,
                        fileName = name
                    )
                    if (isEligibleSaveOrAppDataFile(name, ext, size, meta.category)) {
                        results.add(
                            DiscoveredSaveFile(
                                uriString = Uri.fromFile(child).toString(),
                                fileName = name.take(160),
                                relativePath = name.take(300),
                                extension = ext.take(24),
                                sizeBytes = size,
                                lastModifiedMs = child.lastModified().coerceAtLeast(0L),
                                sourceLabel = "$GINX_HUB_REL_PATH/${meta.title}",
                                inferredGameTitle = meta.title,
                                inferredCategory = meta.category,
                                packageHint = meta.packageHint
                            )
                        )
                    }
                }
            }
        }

        val mediaStoreScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scanGinxHubViaMediaStore()
        } else {
            emptyList<DiscoveredSaveFile>() to emptyList<String>()
        }
        val mediaFiles = mediaStoreScan.first
        subfolders.addAll(mediaStoreScan.second)

        val scopedStorageHidesExternalFolders = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager() &&
            results.isEmpty() &&
            mediaFiles.isEmpty() &&
            subfolders.isEmpty()

        if ((children != null || mediaFiles.isNotEmpty()) && !scopedStorageHidesExternalFolders) {
            val byCanonicalRel = LinkedHashMap<String, DiscoveredSaveFile>()
            for (file in results) {
                val key = "${file.packageHint.orEmpty().lowercase(Locale.ROOT)}::${file.relativePath.lowercase(Locale.ROOT)}"
                byCanonicalRel[key] = file
            }
            for (file in mediaFiles) {
                val key = "${file.packageHint.orEmpty().lowercase(Locale.ROOT)}::${file.relativePath.lowercase(Locale.ROOT)}"
                val existing = byCanonicalRel[key]
                if (existing == null || file.lastModifiedMs > existing.lastModifiedMs) {
                    byCanonicalRel[key] = file
                }
            }
            return@withContext GinxHubScanResult(
                files = byCanonicalRel.values.sortedByDescending { it.lastModifiedMs },
                subfolders = subfolders.sorted(),
                hasSafGrant = false,
                accessBlocked = false,
                scannedVia = if (children != null) "DirectStorage" else "MediaStore"
            )
        }

        // On Android 11+, non-GINX files copied by ZArchiver into Documents/Ginx require one-time SAF access
        GinxHubScanResult(
            files = emptyList(),
            subfolders = emptyList(),
            hasSafGrant = false,
            accessBlocked = true,
            scannedVia = "NeedsAccess"
        )
    }

    suspend fun copyKnownSavesFromPathToGinxHub(
        sourceRelativePath: String,
        appTitle: String,
        packageName: String?,
        linkedFolders: List<LinkedFolder>,
        hubTreeUriString: String?
    ): AutoCopyToHubResult = withContext(Dispatchers.IO) {
        ensureGinxDirectoryExists(hubTreeUriString)
        val cleanSourceRel = normalizeRelativeStoragePath(sourceRelativePath)
        val targetSubdir = packageName?.trim()?.takeIf { it.isNotBlank() }
            ?: appTitle.trim().replace(Regex("[^a-zA-Z0-9._\\- ]"), "_").take(64).ifBlank { "Saves" }

        if (cleanSourceRel.isBlank()) {
            return@withContext AutoCopyToHubResult(
                copiedFiles = 0,
                ignoredNonSaveFiles = 0,
                targetSubdir = targetSubdir,
                sourceNotFound = true
            )
        }

        val effectiveHubUri = hubTreeUriString?.takeIf { it.isNotBlank() }
            ?: linkedFolders.firstOrNull { folder ->
                if (!folder.isSafTree) return@firstOrNull false
                val rel = extractSafTreeRelativePath(folder)
                rel.equals(GINX_HUB_REL_PATH, ignoreCase = true) ||
                    rel.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true)
            }?.uriString

        val isMyBoy = isMyBoyGbaContext(cleanSourceRel, appTitle, packageName)
        val androidDataRootFallback = if (!packageName.isNullOrBlank() &&
            cleanSourceRel.equals("Android/data/$packageName/files", ignoreCase = true)
        ) {
            "Android/data/$packageName"
        } else {
            null
        }
        val candidatePaths = buildList {
            add(cleanSourceRel)
            if (androidDataRootFallback != null) add(androidDataRootFallback)
            if (isMyBoy) addAll(MYBOY_SAF_PATHS)
        }.distinctBy { it.lowercase(Locale.ROOT) }

        // 1. Try reading from any persisted SAF grant covering the source folder
        val nonHubSafFolders = linkedFolders.filter { folder ->
            if (!folder.isSafTree) return@filter false
            val rel = extractSafTreeRelativePath(folder)
            !rel.equals(GINX_HUB_REL_PATH, ignoreCase = true) &&
                !rel.startsWith("$GINX_HUB_REL_PATH/", ignoreCase = true)
        }
        for (searchPath in candidatePaths) {
            for (safFolder in nonHubSafFolders) {
                val treeUri = runCatching { Uri.parse(safFolder.uriString) }.getOrNull() ?: continue
                val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: continue
                val treeRel = normalizeRelativeStoragePath(Uri.decode(rootDocId).substringAfter(':', ""))
                val matchesTree = treeRel.isBlank() ||
                    searchPath.equals(treeRel, ignoreCase = true) ||
                    searchPath.startsWith("$treeRel/", ignoreCase = true)
                if (!matchesTree) continue

                val subPath = if (treeRel.isBlank()) searchPath else searchPath.substring(treeRel.length).trimStart('/')
                var targetDocId: String? = rootDocId
                if (subPath.isNotBlank()) {
                    for (seg in subPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }) {
                        targetDocId = targetDocId?.let { findChildDirectoryByName(treeUri, it, seg) }
                        if (targetDocId == null) break
                    }
                }
                if (targetDocId != null) {
                    var copied = 0
                    var ignored = 0
                    suspend fun copySafWalk(parentId: String, relPrefix: String, depth: Int) {
                        if (depth > MAX_SCAN_DEPTH || copied >= MAX_SCAN_RESULTS) return
                        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                        val projection = arrayOf(
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_SIZE
                        )
                        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                            while (cursor.moveToNext() && copied < MAX_SCAN_RESULTS) {
                                val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                                val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: continue else continue
                                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                                val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                                val relPath = if (relPrefix.isBlank()) name else "$relPrefix/$name"
                                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                    val lowerDir = name.lowercase(Locale.ROOT)
                                    val skipDir = (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                                        lowerDir in IGNORED_APP_DATA_DIRS
                                    if (!skipDir) {
                                        copySafWalk(docId, relPath, depth + 1)
                                    }
                                } else {
                                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                                    val cat = inferUnifiedAppMetadata(
                                        uriString = searchPath,
                                        folderLabel = appTitle,
                                        relativePath = relPath,
                                        fileName = name,
                                        packageHintOverride = packageName
                                    ).category
                                    if (!isEligibleSaveOrAppDataFile(name, ext, size.coerceAtLeast(1L), cat)) {
                                        ignored++
                                        continue
                                    }
                                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                                    val bytes = readLimitedBytesFromUri(docUri)
                                    if (bytes != null && bytes.isNotEmpty()) {
                                        val res = writeBytesToGinxHub(
                                            hubTreeUriString = effectiveHubUri,
                                            targetSubdir = targetSubdir,
                                            relativePath = relPath,
                                            fileName = name,
                                            bytes = bytes
                                        )
                                        if (res.isSuccess) copied++
                                    } else {
                                        ignored++
                                    }
                                }
                            }
                        }
                    }
                    copySafWalk(targetDocId, "", 0)
                    return@withContext AutoCopyToHubResult(
                        copiedFiles = copied,
                        ignoredNonSaveFiles = ignored,
                        targetSubdir = targetSubdir
                    )
                }
            }
        }

        // 2. Try reading via direct File storage (works for shared-storage emulator folders, Android <= 10, or rooted)
        @Suppress("DEPRECATION")
        val extRoot = Environment.getExternalStorageDirectory()
            ?: return@withContext AutoCopyToHubResult(0, 0, targetSubdir, sourceAccessBlocked = true)

        var resolvedDirectDir: File? = null
        for (candidate in candidatePaths) {
            val exact = resolveExactStorageDir(extRoot, candidate)
            if (exact != null && runCatching { exact.listFiles() }.getOrNull() != null) {
                resolvedDirectDir = exact
                break
            }
            val ci = resolveCaseInsensitiveStorageDir(extRoot, candidate)?.first
            if (ci != null && runCatching { ci.listFiles() }.getOrNull() != null) {
                resolvedDirectDir = ci
                break
            }
        }

        if (resolvedDirectDir != null) {
            var copied = 0
            var ignored = 0
            suspend fun copyFileWalk(dir: File, rootDir: File, depth: Int) {
                if (depth > MAX_SCAN_DEPTH || copied >= MAX_SCAN_RESULTS) return
                val list = runCatching { dir.listFiles() }.getOrNull() ?: return
                for (child in list) {
                    if (copied >= MAX_SCAN_RESULTS) break
                    val name = child.name
                    if (child.isDirectory) {
                        val lowerDir = name.lowercase(Locale.ROOT)
                        val skipDir = (name.startsWith(".") && !name.equals(".minecraft", ignoreCase = true)) ||
                            lowerDir in IGNORED_APP_DATA_DIRS
                        if (!skipDir) {
                            copyFileWalk(child, rootDir, depth + 1)
                        }
                    } else if (child.isFile) {
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        val size = child.length()
                        val rel = child.relativeTo(rootDir).path.replace('\\', '/')
                        val cat = inferUnifiedAppMetadata(
                            uriString = "$cleanSourceRel/$rel",
                            folderLabel = appTitle,
                            relativePath = rel,
                            fileName = name,
                            packageHintOverride = packageName
                        ).category
                        if (!isEligibleSaveOrAppDataFile(name, ext, size, cat)) {
                            ignored++
                            continue
                        }
                        val bytes = runCatching { child.readBytes() }.getOrNull()
                        if (bytes != null && bytes.isNotEmpty()) {
                            val res = writeBytesToGinxHub(
                                hubTreeUriString = effectiveHubUri,
                                targetSubdir = targetSubdir,
                                relativePath = rel,
                                fileName = name,
                                bytes = bytes
                            )
                            if (res.isSuccess) copied++
                        } else {
                            ignored++
                        }
                    }
                }
            }
            copyFileWalk(resolvedDirectDir, resolvedDirectDir, 0)
            val scopedStorageHidFiles = copied == 0 && ignored == 0 &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                !Environment.isExternalStorageManager()
            return@withContext AutoCopyToHubResult(
                copiedFiles = copied,
                ignoredNonSaveFiles = ignored,
                targetSubdir = targetSubdir,
                sourceAccessBlocked = scopedStorageHidFiles
            )
        }

        val isProtected = cleanSourceRel.startsWith("Android/data", ignoreCase = true) ||
            cleanSourceRel.startsWith("Android/obb", ignoreCase = true)
        var rawDir = extRoot
        cleanSourceRel.split('/').filter { it.isNotBlank() }.forEach { rawDir = File(rawDir, it) }
        if (isProtected || (rawDir.exists() && !rawDir.canRead())) {
            AutoCopyToHubResult(0, 0, targetSubdir, sourceAccessBlocked = true)
        } else {
            AutoCopyToHubResult(0, 0, targetSubdir, sourceNotFound = true)
        }
    }

    private fun readLimitedBytesFromUri(uri: Uri): ByteArray? {
        return runCatching {
            resolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(chunk)
                    if (read == -1) break
                    total += read
                    if (total > MAX_SAVE_BYTES) return@runCatching null
                    buffer.write(chunk, 0, read)
                }
                buffer.toByteArray()
            }
        }.getOrNull()
    }

    private fun scanGinxHubViaMediaStore(): Pair<List<DiscoveredSaveFile>, List<String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList<DiscoveredSaveFile>() to emptyList()
        val results = mutableListOf<DiscoveredSaveFile>()
        val subfolders = LinkedHashSet<String>()
        val hubPrefix = "$GINX_HUB_REL_PATH/"
        runCatching {
            val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("$hubPrefix%")
            resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val relIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext() && results.size < MAX_SCAN_RESULTS) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.takeIf { it.isNotBlank() } ?: continue else continue
                    val rawRelDir = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else ""
                    val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    val modifiedSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L

                    val cleanRelDir = rawRelDir.replace('\\', '/').trim('/')
                    if (!cleanRelDir.startsWith(GINX_HUB_REL_PATH, ignoreCase = true)) continue
                    val insideHub = cleanRelDir.substring(GINX_HUB_REL_PATH.length).trim('/')
                    val segments = insideHub.split('/').filter { it.isNotBlank() }

                    if (segments.isNotEmpty()) {
                        val firstSeg = segments.first()
                        if (firstSeg.equals(GINX_RESTORED_DIR_NAME, ignoreCase = true)) continue
                        val shouldSkip = segments.any { seg ->
                            val lowerSeg = seg.lowercase(Locale.ROOT)
                            (seg.startsWith(".") && !seg.equals(".minecraft", ignoreCase = true)) ||
                                lowerSeg in IGNORED_APP_DATA_DIRS
                        }
                        if (shouldSkip) continue
                        subfolders.add(firstSeg)
                    } else if (GINX_README_DUP_REGEX.matches(name.lowercase(Locale.ROOT)) && size <= 512L) {
                        continue
                    }

                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val appFolder = segments.firstOrNull()
                    val relInsideApp = if (segments.size > 1) {
                        (segments.drop(1) + name).joinToString("/")
                    } else {
                        name
                    }
                    val subPkg = appFolder?.let { inferTitleFromManualPath("$GINX_HUB_REL_PATH/$it").second }
                    val meta = inferUnifiedAppMetadata(
                        uriString = if (insideHub.isNotBlank()) "$GINX_HUB_REL_PATH/$insideHub/$name" else "$GINX_HUB_REL_PATH/$name",
                        folderLabel = appFolder ?: GINX_HUB_FOLDER_NAME,
                        relativePath = relInsideApp,
                        fileName = name,
                        packageHintOverride = subPkg
                    )
                    if (isEligibleSaveOrAppDataFile(name, ext, size, meta.category)) {
                        val itemUri = ContentUris.withAppendedId(collection, id)
                        results.add(
                            DiscoveredSaveFile(
                                uriString = itemUri.toString(),
                                fileName = name.take(160),
                                relativePath = relInsideApp.take(300),
                                extension = ext.take(24),
                                sizeBytes = size,
                                lastModifiedMs = (modifiedSec * 1000L).coerceAtLeast(0L),
                                sourceLabel = "$GINX_HUB_REL_PATH/${meta.title}",
                                inferredGameTitle = meta.title,
                                inferredCategory = meta.category,
                                packageHint = meta.packageHint
                            )
                        )
                    }
                }
            }
        }
        return results to subfolders.sorted()
    }

    suspend fun writeBytesToGinxHub(
        hubTreeUriString: String?,
        targetSubdir: String,
        relativePath: String,
        fileName: String,
        bytes: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanSubdir = targetSubdir.replace('\\', '/').trim('/')
        // 1. Prefer persisted SAF grant so overwriting existing files never creates (1) duplicates
        if (!hubTreeUriString.isNullOrBlank()) {
            val treeUri = runCatching { Uri.parse(hubTreeUriString) }.getOrNull()
            val rootDocId = treeUri?.let { runCatching { DocumentsContract.getTreeDocumentId(it) }.getOrNull() }
            if (treeUri != null && rootDocId != null) {
                val treeRel = normalizeRelativeStoragePath(Uri.decode(rootDocId).substringAfter(':', ""))
                val effectivePrefix = if (treeRel.equals(Environment.DIRECTORY_DOCUMENTS, ignoreCase = true)) {
                    if (cleanSubdir.isBlank()) GINX_HUB_FOLDER_NAME else "$GINX_HUB_FOLDER_NAME/$cleanSubdir"
                } else {
                    cleanSubdir
                }
                val safRes = writeBytesToTree(
                    treeUriString = hubTreeUriString,
                    relativePath = relativePath,
                    fileName = fileName,
                    bytes = bytes,
                    targetSubdirPrefix = effectivePrefix.takeIf { it.isNotBlank() }
                )
                if (safRes.isSuccess) {
                    val displayDest = listOfNotNull(
                        GINX_HUB_REL_PATH,
                        cleanSubdir.takeIf { it.isNotBlank() }
                    ).joinToString("/")
                    return@withContext Result.success("$displayDest/$fileName")
                }
            }
        }

        // 2. Zero-permission MediaStore.Files write (Android 10+) or direct File write (Android <= 9)
        val subdirSegs = cleanSubdir.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        val rawRelSegs = relativePath.replace('\\', '/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        val rawRelDirs = if (rawRelSegs.size > 1) rawRelSegs.dropLast(1) else emptyList()
        val baseSegs = listOf(Environment.DIRECTORY_DOCUMENTS, GINX_HUB_FOLDER_NAME) + subdirSegs
        var relDirs = stripOverlappingRelPrefix(baseSegs, rawRelDirs)
        val lastBaseSeg = baseSegs.lastOrNull()
        if (lastBaseSeg != null && lastBaseSeg.contains('.')) {
            val pkgIdx = relDirs.indexOfFirst { it.equals(lastBaseSeg, ignoreCase = true) }
            if (pkgIdx >= 0) {
                relDirs = relDirs.drop(pkgIdx + 1)
            }
        }
        val combinedRelDir = (baseSegs + relDirs).joinToString("/")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return@withContext runCatching {
                val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relWithSlash = "$combinedRelDir/"
                val projection = arrayOf(MediaStore.Files.FileColumns._ID)
                val selection = "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?) AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ?"
                val selectionArgs = arrayOf(relWithSlash, combinedRelDir, fileName)

                val existingUri = resolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        ContentUris.withAppendedId(collection, id)
                    } else null
                }

                if (existingUri != null) {
                    val overwrote = runCatching {
                        resolver.openOutputStream(existingUri, "wt")?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } ?: error("Null output stream")
                    }.isSuccess
                    if (overwrote) {
                        return@runCatching "$combinedRelDir/$fileName"
                    }
                    runCatching { resolver.delete(existingUri, null, null) }
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(fileName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relWithSlash)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val itemUri = resolver.insert(collection, values)
                    ?: error("Unable to create file in $combinedRelDir")
                resolver.openOutputStream(itemUri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("Failed to write bytes to $combinedRelDir/$fileName")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                resolver.update(itemUri, values, null, null)
                val actualName = runCatching {
                    resolver.query(
                        itemUri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: fileName
                "$combinedRelDir/$actualName"
            }
        }

        return@withContext writeBytesToDirectStorage(
            deviceRelativeDest = combinedRelDir,
            relativePath = fileName,
            fileName = fileName,
            bytes = bytes
        )
    }

    fun resolveGinxHubAppFolderName(game: CloudGame): String {
        val pkg = game.packageHint?.trim()?.takeIf { it.isNotBlank() }
        if (pkg != null) return pkg
        val folder = game.folderLabel.trim()
        if (folder.isNotBlank() &&
            !folder.equals("Imported Save", ignoreCase = true) &&
            !folder.equals("Linked Folder", ignoreCase = true)
        ) {
            val cleanLast = folder.replace('\\', '/').trim('/').substringAfterLast('/')
            if (cleanLast.isNotBlank()) {
                return cleanLast.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_").take(64)
            }
        }
        return game.gameTitle.trim()
            .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
            .take(64)
            .ifBlank { "Saves" }
    }

    suspend fun writeBytesToDocumentUri(uri: Uri, bytes: ByteArray): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                resolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("Unable to write to destination file.")
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun prepareExternalRestoreUri(fileName: String, bytes: ByteArray): Result<Uri> =
        withContext(Dispatchers.IO) {
            try {
                val safeFileName = fileName.replace(Regex("[/\\\\]"), "_").ifBlank { "save.dat" }
                val restoreDir = File(context.cacheDir, "restored_saves").apply { mkdirs() }
                val outFile = File(restoreDir, safeFileName)
                outFile.writeBytes(bytes)
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    outFile
                )
                Result.success(uri)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    fun resolveTreeDisplayName(treeUri: Uri): String {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            resolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: docId.substringAfterLast(':')
        } catch (_: Exception) {
            treeUri.lastPathSegment?.substringAfterLast(':') ?: "Linked Folder"
        }
    }

    private fun findChildrenMatchingName(treeUri: Uri, parentDocId: String, targetName: String): List<String> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val matches = mutableListOf<Pair<String, Long>>()
        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val modified = cursor.getLong(2)
                    if (name == targetName || name.equals(targetName, ignoreCase = true)) {
                        matches.add(docId to modified)
                    }
                }
            }
        }
        return matches.sortedBy { it.second }.map { it.first }
    }

    private fun findChildByName(treeUri: Uri, parentDocId: String, targetName: String): String? {
        return findChildrenMatchingName(treeUri, parentDocId, targetName).firstOrNull()
    }

    private fun findChildDirectoryByName(treeUri: Uri, parentDocId: String, targetName: String): String? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR &&
                        (name == targetName || name.equals(targetName, ignoreCase = true))
                    ) {
                        return docId
                    }
                }
            }
        }
        return null
    }

    private fun findOrCreateDirectory(treeUri: Uri, parentDocId: String, dirName: String): String? {
        val existing = findChildDirectoryByName(treeUri, parentDocId, dirName)
        if (existing != null) return existing
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val createdUri = runCatching {
            DocumentsContract.createDocument(
                resolver,
                parentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                dirName
            )
        }.getOrNull() ?: return null
        return runCatching { DocumentsContract.getDocumentId(createdUri) }.getOrNull()
    }

    private data class UnifiedAppMetadata(
        val title: String,
        val category: GameCategory,
        val packageHint: String?,
        val sourceLabel: String
    )

    fun extractPackageNameFromPath(raw: String): String? {
        val decoded = Uri.decode(raw)
        val parsedUri = Uri.parse(decoded)
        val pathToInspect = if (parsedUri.scheme != null) parsedUri.encodedPath.orEmpty() else decoded
        val androidDataRegex = Regex("""Android/(?:data|obb|media)/([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)""", RegexOption.IGNORE_CASE)
        androidDataRegex.find(pathToInspect)?.groupValues?.getOrNull(1)?.let { return it }
        val pkgSegment = pathToInspect.split('/', ':', '\\')
            .firstOrNull { segment ->
                segment.contains('.') &&
                    segment.count { it == '.' } >= 1 &&
                    !segment.endsWith(".sav", true) &&
                    !segment.endsWith(".zip", true) &&
                    !segment.endsWith(".dat", true) &&
                    !segment.endsWith(".json", true) &&
                    segment.matches(Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+){1,5}$"))
            }
        return pkgSegment
    }

    private fun extractFolderNameFromUri(uri: Uri): String? {
        val decoded = Uri.decode(uri.toString())
        extractPackageNameFromPath(decoded)?.let { return it }
        val afterColon = decoded.substringAfter(':', "")
        if (afterColon.contains('/') && !afterColon.startsWith("//")) {
            val parentRel = normalizeRelativeStoragePath(afterColon.substringBeforeLast('/', ""))
            if (parentRel.isNotBlank() && parentRel.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS) {
                return parentRel
            }
        }
        val segments = decoded.substringAfter(':', decoded)
            .split('/', '\\')
            .filter { it.isNotBlank() && !it.startsWith("content") }
        val dirSegments = if (segments.size >= 2) segments.dropLast(1) else return null
        return dirSegments.lastOrNull { it.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS }
            ?: dirSegments.lastOrNull()
    }

    private fun extractRelativePathFromUri(uri: Uri, fileName: String): String {
        val decoded = Uri.decode(uri.toString()).replace('\\', '/')
        val pkg = extractPackageNameFromPath(decoded)
        if (pkg != null) {
            val idx = decoded.indexOf(pkg, ignoreCase = true)
            if (idx >= 0) {
                val afterPkg = decoded.substring(idx + pkg.length).trimStart('/', '\\', ':')
                if (afterPkg.isNotBlank() && afterPkg.endsWith(fileName)) {
                    return afterPkg
                }
            }
        }
        val knownSaveRoots = listOf(
            "psp/savedata/",
            "psp/ppsspp_state/",
            "myboy/save/",
            "myoldboy/save/",
            "retroarch/saves/",
            "retroarch/states/",
            "drastic/backup/",
            "melonds/saves/",
            "citra-emu/sdmc/",
            "documents/ginx/"
        )
        for (root in knownSaveRoots) {
            val idx = decoded.indexOf(root, ignoreCase = true)
            if (idx >= 0) {
                val afterRoot = decoded.substring(idx + root.length).trimStart('/', ':')
                if (afterRoot.isNotBlank() && afterRoot.endsWith(fileName, ignoreCase = true)) {
                    return afterRoot
                }
            }
        }
        return fileName
    }

    private fun isAndroidDataLocation(vararg inputs: String?): Boolean {
        val androidDataRegex = Regex("""(?:^|[/\\:])android/data(?:[/\\]|$)""", RegexOption.IGNORE_CASE)
        return inputs.any { raw ->
            if (raw.isNullOrBlank()) return@any false
            val decoded = Uri.decode(raw).replace('\\', '/')
            androidDataRegex.containsMatchIn(decoded)
        }
    }

    private fun isPcSaveLocationOrFile(
        searchScope: String,
        fileLower: String
    ): Boolean {
        val pcKeywords = listOf(
            "appdata", "my games", "saved games", "steam", "userdata",
            "winlator", "gamehub", "mobox", "horizon", "pc saves", "pc_saves"
        )
        if (pcKeywords.any { it in searchScope }) return true
        val pcExts = listOf(".sl2", ".es3", ".rpgsave", ".rvdata", ".rvdata2", ".rxdata")
        return pcExts.any { fileLower.endsWith(it) }
    }

    private fun inferUnifiedAppMetadata(
        uriString: String,
        folderLabel: String,
        relativePath: String,
        fileName: String,
        packageHintOverride: String? = null
    ): UnifiedAppMetadata {
        val packageFromOverride = packageHintOverride?.trim()?.takeIf { it.isNotBlank() }
        val packageFromUri = extractPackageNameFromPath(uriString)
        val packageFromLabel = extractPackageNameFromPath(folderLabel)
        val packageFromRel = extractPackageNameFromPath(relativePath)
        val resolvedPkg = packageFromOverride ?: packageFromUri ?: packageFromLabel ?: packageFromRel
        val isFromAndroidData = isAndroidDataLocation(uriString, folderLabel, relativePath)

        val knownByPkg = resolvedPkg?.let { pkg ->
            KNOWN_GAME_PROFILES.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
        }
        if (knownByPkg != null) {
            return UnifiedAppMetadata(
                title = knownByPkg.title,
                category = knownByPkg.category,
                packageHint = knownByPkg.packageName,
                sourceLabel = if (folderLabel.contains('/') && !isFromAndroidData) {
                    normalizeRelativeStoragePath(folderLabel)
                } else {
                    resolvedPkg
                }
            )
        }

        val cleanLabel = folderLabel.trim()
        val labelLeaf = cleanLabel.replace('\\', '/').trim('/').substringAfterLast('/')
        val isGenericRoot = labelLeaf.lowercase(Locale.ROOT) in GENERIC_CONTAINER_FOLDERS
        val meaningfulLabelSegment = cleanLabel.replace('\\', '/')
            .split('/')
            .lastOrNull { it.isNotBlank() && it.lowercase(Locale.ROOT) !in GENERIC_CONTAINER_FOLDERS }
        val appAnchor = when {
            !isGenericRoot && labelLeaf.isNotBlank() -> labelLeaf
            meaningfulLabelSegment != null -> meaningfulLabelSegment
            resolvedPkg != null -> resolvedPkg
            else -> {
                val firstDir = relativePath.substringBefore('/', "").takeIf {
                    it.isNotBlank() && it != fileName
                }
                firstDir ?: cleanLabel.ifBlank { "Game Saves" }
            }
        }

        val resolvedSource = when {
            cleanLabel.contains('/') && !isFromAndroidData -> normalizeRelativeStoragePath(cleanLabel)
            resolvedPkg != null && isGenericRoot -> resolvedPkg
            else -> appAnchor
        }
        val decodedUri = Uri.decode(uriString)
        val searchScope = "$decodedUri/$appAnchor/$folderLabel/$relativePath/${resolvedPkg.orEmpty()}".lowercase(Locale.ROOT)
        val fileLower = fileName.lowercase(Locale.ROOT)
        val ext = fileLower.substringAfterLast('.', "")
        val isPcSource = !isFromAndroidData && isPcSaveLocationOrFile(searchScope, fileLower)

        return when {
            "myoldboy" in searchScope || "my oldboy" in searchScope ->
                UnifiedAppMetadata("My OldBoy! (GBC)", GameCategory.EMULATOR, resolvedPkg ?: "com.fastemulator.gbc", resolvedSource)
            "myboy" in searchScope || "my boy" in searchScope || "fastemulator" in searchScope ->
                UnifiedAppMetadata("My Boy! GBA", GameCategory.EMULATOR, resolvedPkg ?: "com.fastemulator.gba", resolvedSource)
            "retroarch" in searchScope || "retroarch" in fileLower ->
                UnifiedAppMetadata("RetroArch", GameCategory.EMULATOR, resolvedPkg ?: "com.retroarch", resolvedSource)
            "ppsspp" in searchScope ||
                appAnchor.equals("PSP", ignoreCase = true) ||
                appAnchor.equals("SAVEDATA", ignoreCase = true) ||
                appAnchor.equals("PPSSPP_STATE", ignoreCase = true) ||
                "psp/savedata" in searchScope ||
                "psp/ppsspp_state" in searchScope ||
                ext == "ppst" ||
                fileLower == "param.sfo" ->
                UnifiedAppMetadata("PPSSPP", GameCategory.EMULATOR, resolvedPkg ?: "org.ppsspp.ppsspp", resolvedSource)
            "dolphin" in searchScope ->
                UnifiedAppMetadata("Dolphin Emulator", GameCategory.EMULATOR, resolvedPkg ?: "org.dolphinemu.dolphinemu", resolvedSource)
            "duckstation" in searchScope ->
                UnifiedAppMetadata("DuckStation", GameCategory.EMULATOR, resolvedPkg ?: "com.github.stenzek.duckstation", resolvedSource)
            "drastic" in searchScope || "melonds" in searchScope ->
                UnifiedAppMetadata(
                    if ("melonds" in searchScope) "melonDS" else "DraStic DS",
                    GameCategory.EMULATOR,
                    resolvedPkg ?: if ("melonds" in searchScope) "me.magnum.melonds" else "com.dsemu.drastic",
                    resolvedSource
                )
            "citra" in searchScope || "azahar" in searchScope ->
                UnifiedAppMetadata("Citra", GameCategory.EMULATOR, resolvedPkg ?: "org.citra.citra_emu", resolvedSource)
            "pizzaboy" in searchScope || "pizza boy" in searchScope ->
                UnifiedAppMetadata("Pizza Boy", GameCategory.EMULATOR, resolvedPkg, resolvedSource)
            "lemuroid" in searchScope ->
                UnifiedAppMetadata("Lemuroid", GameCategory.EMULATOR, resolvedPkg ?: "com.swordfish.lemuroid", resolvedSource)
            "aethersx2" in searchScope || "nethersx2" in searchScope ->
                UnifiedAppMetadata("AetherSX2", GameCategory.EMULATOR, resolvedPkg ?: "xyz.aethersx2.android", resolvedSource)
            "snes9x" in searchScope ->
                UnifiedAppMetadata("Snes9x EX+", GameCategory.EMULATOR, resolvedPkg, resolvedSource)
            "mupen" in searchScope ->
                UnifiedAppMetadata("M64Plus FZ", GameCategory.EMULATOR, resolvedPkg, resolvedSource)
            "minecraft" in searchScope || "mojang" in searchScope || fileLower.endsWith(".mcworld") ->
                UnifiedAppMetadata(
                    "Minecraft",
                    if (isPcSource) GameCategory.PC else GameCategory.ANDROID,
                    resolvedPkg ?: "com.mojang.minecraftpe",
                    resolvedSource
                )
            "stardew" in searchScope ->
                UnifiedAppMetadata(
                    "Stardew Valley",
                    if (isPcSource) GameCategory.PC else GameCategory.ANDROID,
                    resolvedPkg ?: "com.chucklefish.stardewvalley",
                    resolvedSource
                )
            "terraria" in searchScope ->
                UnifiedAppMetadata(
                    "Terraria",
                    if (isPcSource) GameCategory.PC else GameCategory.ANDROID,
                    resolvedPkg ?: "com.and.games505.TerrariaPaid",
                    resolvedSource
                )
            "deadcells" in searchScope ->
                UnifiedAppMetadata(
                    "Dead Cells",
                    if (isPcSource) GameCategory.PC else GameCategory.ANDROID,
                    resolvedPkg ?: "com.playdigious.deadcells.mobile",
                    resolvedSource
                )
            "balatro" in searchScope ->
                UnifiedAppMetadata(
                    "Balatro",
                    if (isPcSource) GameCategory.PC else GameCategory.ANDROID,
                    resolvedPkg ?: "com.playstack.balatro.android",
                    resolvedSource
                )
            resolvedPkg != null && (isFromAndroidData || resolvedPkg.count { it == '.' } >= 2 || tryResolveInstalledAppLabel(resolvedPkg) != null) -> {
                val appLabel = tryResolveInstalledAppLabel(resolvedPkg)
                    ?: formatPackageOrFolderTitle(resolvedPkg)
                UnifiedAppMetadata(appLabel, GameCategory.ANDROID, resolvedPkg, resolvedPkg)
            }
            isFromAndroidData -> {
                UnifiedAppMetadata(
                    title = formatPackageOrFolderTitle(appAnchor),
                    category = GameCategory.ANDROID,
                    packageHint = resolvedPkg,
                    sourceLabel = resolvedSource
                )
            }
            isPcSource -> {
                UnifiedAppMetadata(
                    title = formatPackageOrFolderTitle(appAnchor),
                    category = GameCategory.PC,
                    packageHint = null,
                    sourceLabel = resolvedSource
                )
            }
            ext in EMULATOR_ROM_SAVE_EXTENSIONS -> {
                UnifiedAppMetadata(
                    title = formatPackageOrFolderTitle(appAnchor),
                    category = GameCategory.EMULATOR,
                    packageHint = resolvedPkg,
                    sourceLabel = resolvedSource
                )
            }
            resolvedPkg != null -> {
                val appLabel = tryResolveInstalledAppLabel(resolvedPkg)
                    ?: formatPackageOrFolderTitle(resolvedPkg)
                UnifiedAppMetadata(appLabel, GameCategory.OTHER, resolvedPkg, resolvedPkg)
            }
            else -> {
                UnifiedAppMetadata(
                    title = formatPackageOrFolderTitle(appAnchor),
                    category = GameCategory.OTHER,
                    packageHint = null,
                    sourceLabel = resolvedSource
                )
            }
        }
    }

    private fun tryResolveInstalledAppLabel(packageName: String): String? {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(info).toString().takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun formatPackageOrFolderTitle(raw: String): String {
        val candidate = if (raw.contains('.') && raw.startsWith("com.", ignoreCase = true)) {
            raw.substringAfterLast('.')
        } else {
            raw
        }
        return candidate
            .replace('_', ' ')
            .replace('-', ' ')
            .trim()
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            .take(100)
            .ifBlank { "Game Saves" }
    }

    private fun computeSha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun gzipCompress(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun gzipDecompress(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            input.copyTo(out)
        }
        return out.toByteArray()
    }

    companion object {
        const val MAX_SAVE_BYTES = 10 * 1024 * 1024 // 10 MB
        const val MAX_COMPRESSED_BYTES = 8 * 1024 * 1024 // 8 MB
        const val MAX_ZIP_EXTRACTED_BYTES = 25 * 1024 * 1024L // 25 MB
        const val MAX_ZIP_ENTRIES = 100
        const val CHUNK_CHAR_LIMIT = 450_000
        const val MAX_CHUNKS = 20
        const val MAX_SCAN_DEPTH = 10
        const val MAX_SCAN_RESULTS = 500

        const val GINX_HUB_FOLDER_NAME = "Ginx"
        const val GINX_HUB_REL_PATH = "Documents/Ginx"
        const val GINX_RESTORED_DIR_NAME = "Restored"
        const val GINX_README_FILENAME = "GINX_README.txt"
        private const val GINX_README_CONTENT =
            "Ginx Save Hub\nCopy any game or app save folder into Documents/Ginx so Ginx can scan & sync it, or restore cloud saves here.\n"

        private val GENERIC_CONTAINER_FOLDERS = setOf(
            "data", "obb", "media", "files", "saves", "save", "savedata",
            "downloads", "download", "documents", "document", "android", "ginx",
            "0", "primary", "external", "restored", "imported save",
            "backup", "backups", "slot1", "slot2", "slot3", "config"
        )

        private val IGNORED_APP_DATA_DIRS = setOf(
            "cache", "code_cache", "image_cache", "video_cache", "shader_cache", "oat", "lib", ".trash"
        )

        private val GINX_README_DUP_REGEX = Regex("""^ginx_readme\s*\(\d+\)\.txt$""")
        private val IGNORED_APP_DATA_FILENAMES = setOf(
            ".nomedia", ".ds_store", "thumbs.db", "desktop.ini", "ginx_readme.txt"
        )

        private val ALLOWED_SAVE_EXTENSIONS = setOf(
            "sav", "srm", "state", "dat", "mcr", "gci", "dsv", "bin", "json"
        )

        private val EMULATOR_ROM_SAVE_EXTENSIONS = setOf(
            "sav", "srm", "mcr", "mcd", "ps2", "gci", "eep", "fla", "sra",
            "state", "st0", "st1", "st2", "st3", "st4", "st5", "st6", "st7", "st8", "st9",
            "ss0", "ss1", "ss2", "ss3", "ss4", "ss5", "ss6", "ss7", "ss8", "ss9",
            "state0", "state1", "state2", "state3", "state4", "state5", "state6", "state7", "state8", "state9",
            "dsv", "fc0", "sgm", "sram", "eeprom", "frz", "zst",
            "gs0", "gs1", "gs2", "gs3", "gs4", "vmu", "vmp", "mem", "ps1", "gmc", "cht", "oops",
            "ppst", "sfo"
        )

        val SAVE_EXTENSIONS = EMULATOR_ROM_SAVE_EXTENSIONS + setOf(
            "dat", "data", "json", "xml", "ini", "cfg",
            "db", "sqlite", "sqlite3", "mcworld", "mctemplate", "bin", "sl2", "bkp", "bak",
            "save", "game", "plr", "wld", "es3", "rpgsave", "rvdata",
            "rvdata2", "rxdata", "bytes", "sol", "nv", "rtc", "info", "slot", "mc"
        )

        private val MYBOY_DIRECT_PATHS = listOf(
            "MyBoy/save",
            "MyBoy/Save",
            "MyBoy/saves",
            "Documents/MyBoy/save",
            "MyBoy",
            "Documents/MyBoy"
        )

        private val MYBOY_SAF_PATHS = MYBOY_DIRECT_PATHS + listOf(
            "Android/data/com.fastemulator.gba/files",
            "Android/data/com.fastemulator.gba/files/save",
            "Android/data/com.fastemulator.gbafree/files",
            "Android/data/com.fastemulator.gbafree/files/save"
        )

        val KNOWN_GAME_PROFILES = listOf(
            KnownGameProfile("RetroArch", "com.retroarch", GameCategory.EMULATOR, "RetroArch/saves", false),
            KnownGameProfile("RetroArch (64-bit)", "com.retroarch.aarch64", GameCategory.EMULATOR, "RetroArch/saves", false),
            KnownGameProfile("PPSSPP", "org.ppsspp.ppsspp", GameCategory.EMULATOR, "PSP/SAVEDATA", false),
            KnownGameProfile("PPSSPP Gold", "org.ppsspp.ppssppgold", GameCategory.EMULATOR, "PSP/SAVEDATA", false),
            KnownGameProfile("Dolphin Emulator", "org.dolphinemu.dolphinemu", GameCategory.EMULATOR, "Android/data/org.dolphinemu.dolphinemu/files", false),
            KnownGameProfile("DuckStation", "com.github.stenzek.duckstation", GameCategory.EMULATOR, "Android/data/com.github.stenzek.duckstation/files/memcards", false),
            KnownGameProfile("DraStic DS", "com.dsemu.drastic", GameCategory.EMULATOR, "DraStic/backup", false),
            KnownGameProfile("melonDS", "me.magnum.melonds", GameCategory.EMULATOR, "melonDS/saves", false),
            KnownGameProfile("My Boy! GBA", "com.fastemulator.gba", GameCategory.EMULATOR, "MyBoy/save", false),
            KnownGameProfile("My Boy! Free (GBA)", "com.fastemulator.gbafree", GameCategory.EMULATOR, "MyBoy/save", false),
            KnownGameProfile("My OldBoy! (GBC)", "com.fastemulator.gbc", GameCategory.EMULATOR, "MyOldBoy/save", false),
            KnownGameProfile("My OldBoy! Free", "com.fastemulator.gbcfree", GameCategory.EMULATOR, "MyOldBoy/save", false),
            KnownGameProfile("Citra", "org.citra.citra_emu", GameCategory.EMULATOR, "citra-emu/sdmc", false),
            KnownGameProfile("Minecraft", "com.mojang.minecraftpe", GameCategory.ANDROID, "Android/data/com.mojang.minecraftpe/files/games/com.mojang/minecraftWorlds", false),
            KnownGameProfile("Stardew Valley", "com.chucklefish.stardewvalley", GameCategory.ANDROID, "Android/data/com.chucklefish.stardewvalley/files", false),
            KnownGameProfile("Terraria", "com.and.games505.TerrariaPaid", GameCategory.ANDROID, "Android/data/com.and.games505.TerrariaPaid/files", false),
            KnownGameProfile("Dead Cells", "com.playdigious.deadcells.mobile", GameCategory.ANDROID, "Android/data/com.playdigious.deadcells.mobile/files", false),
            KnownGameProfile("Slay the Spire", "com.humble.SlayTheSpire", GameCategory.ANDROID, "Android/data/com.humble.SlayTheSpire/files", false),
            KnownGameProfile("Vampire Survivors", "com.poncle.vampiresurvivors", GameCategory.ANDROID, "Android/data/com.poncle.vampiresurvivors/files", false),
            KnownGameProfile("Balatro", "com.playstack.balatro.android", GameCategory.ANDROID, "Android/data/com.playstack.balatro.android/files", false)
        )

        private val EMULATOR_KEYWORDS = setOf(
            "retroarch", "ppsspp", "dolphin", "duckstation", "drastic", "melonds",
            "fastemulator", "myboy", "myoldboy", "citra", "azahar", "pizzaboy",
            "lemuroid", "aethersx2", "nethersx2", "snes9x", "mupen", "flycast",
            "redream", "yuzu", "sudachi", "ryujinx", "winlator", "vita3k", "cemu", "lime3ds"
        )

        private val EXCLUDED_FILE_EXPLORER_PACKAGES = setOf(
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.google.android.apps.nbu.files",
            "com.sec.android.app.myfiles",
            "com.mi.android.globalFileexplorer",
            "ru.zdevs.zarchiver",
            "ru.zdevs.zarchiver.pro",
            "pl.solidexplorer2",
            "me.zhanghai.android.files",
            "com.cxinventor.file.explorer",
            "com.mixplorer",
            "com.mixplorer.silver",
            "com.ghisler.android.TotalCommander",
            "nextapp.fx",
            "com.folderv.file",
            "com.alphainventor.filemanager",
            "com.amaze.filemanager",
            "com.estrongs.android.pop",
            "com.lonelycatgames.Xplore",
            "com.rhmsoft.fm",
            "com.speedsoftware.rootexplorer",
            "com.jrummy.root.browserfree",
            "bin.mt.plus",
            "com.rarlab.rar"
        )

        private val EXCLUDED_PACKAGE_PREFIXES = setOf(
            // System & OEM suites
            "com.android.",
            "com.google.android.",
            "com.sec.android.",
            "com.samsung.android.",
            "com.miui.",
            "com.xiaomi.",
            "com.oneplus.",
            "com.oplus.",
            "com.oppo.",
            "com.coloros.",
            "com.huawei.",
            "com.motorola.",
            "com.lge.",
            "com.sonyericsson.",
            // Social media & messaging
            "com.facebook.",
            "com.instagram.",
            "com.whatsapp",
            "com.snapchat.",
            "com.twitter.",
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.reddit.",
            "com.pinterest",
            "com.linkedin.",
            "com.tumblr",
            "com.discord",
            "org.telegram.",
            "org.thoughtcrime.securesms",
            "com.viber.",
            "jp.naver.line.",
            "com.tencent.mm",
            "com.kakao.talk",
            "com.skype.",
            "us.zoom.",
            "com.slack",
            "com.microsoft.teams",
            "com.barcelona.",
            "xyz.blueskyweb.",
            "org.joinmastodon.",
            // Browsers
            "com.chrome.",
            "org.mozilla.",
            "com.opera.",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.duckduckgo.mobile.android",
            "com.vivaldi.browser",
            "com.kiwibrowser.browser",
            "com.ucmobile.",
            "com.ecosia.",
            "org.torproject.torbrowser",
            "com.cloudmosa.puffin",
            // App stores & package utilities
            "org.fdroid.fdroid",
            "com.aurora.store",
            "com.amazon.venezia",
            "com.apkpure.",
            "com.uptodown",
            "com.aptoide.",
            // Streaming & media players
            "com.spotify.",
            "com.netflix.",
            "com.amazon.avod",
            "com.disney.",
            "com.hulu.",
            "com.hbo.",
            "tv.twitch.",
            "com.pandora.",
            "com.soundcloud.",
            "org.videolan.vlc",
            "com.mxtech.videoplayer.",
            "com.plexapp.",
            // Office, cloud storage & productivity
            "com.microsoft.office.",
            "com.microsoft.word",
            "com.microsoft.excel",
            "com.microsoft.powerpoint",
            "com.microsoft.onenote",
            "com.microsoft.todos",
            "com.microsoft.launcher",
            "com.adobe.reader",
            "com.dropbox.",
            "com.box.android",
            "mega.privacy.android.app",
            "com.evernote",
            "notion.id",
            "md.obsidian",
            // Security, VPNs, keyboards, launchers & root/system utilities
            "com.bitwarden.",
            "com.x8bit.bitwarden",
            "com.agilebits.onepassword",
            "com.lastpass.",
            "keepass2android.",
            "com.wireguard.",
            "com.tailscale.",
            "net.mullvad.",
            "com.protonvpn.",
            "com.nordvpn.",
            "com.surfshark.",
            "rikka.shizuku",
            "com.topjohnwu.magisk",
            "io.github.vvb2060.magisk",
            "me.weishu.kernelsu",
            "com.cpuid.cpu_z",
            "com.aida64",
            "org.zwanoo.android.speedtest",
            "com.teslacoilsw.launcher",
            "bitpit.launcher",
            "ch.deletescape.lawnchair",
            "com.touchtype.swiftkey",
            // Shopping, finance, delivery & transit
            "com.amazon.mshop.",
            "com.ebay.",
            "com.walmart.",
            "com.target.",
            "com.paypal.",
            "com.venmo",
            "com.squareup.cash",
            "com.coinbase.",
            "com.robinhood.",
            "com.ubercab",
            "me.lyft.",
            "com.airbnb.",
            "com.waze",
            "com.dd.doordash"
        )

        private val EXCLUDED_EXACT_PACKAGES = setOf(
            "com.twitter.android",
            "com.instagram.android",
            "com.facebook.katana",
            "com.facebook.orca",
            "com.facebook.lite",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.snapchat.android",
            "com.reddit.frontpage",
            "com.pinterest",
            "com.linkedin.android",
            "com.discord",
            "org.telegram.messenger",
            "org.telegram.plus",
            "com.android.vending",
            "com.android.chrome",
            "com.google.android.youtube",
            "com.google.android.gm",
            "com.google.android.apps.maps",
            "com.google.android.apps.docs",
            "com.google.android.apps.photos",
            "com.google.android.apps.messaging",
            "com.google.android.apps.tachyon",
            "com.google.android.keep",
            "com.google.android.calendar",
            "com.google.android.calculator",
            "com.google.android.deskclock",
            "com.google.android.contacts",
            "com.google.android.dialer",
            "com.google.android.inputmethod.latin",
            "com.termux"
        )

        private val EXCLUDED_PACKAGE_TOKENS = setOf(
            "browser", "sbrowser", "webview",
            "filemanager", "fileexplorer", "explorer", "rootexplorer", "files",
            "calculator", "calendar", "clock", "deskclock", "weather",
            "contacts", "dialer", "messaging", "keyboard", "inputmethod",
            "launcher", "wallpaper", "flashlight", "compass",
            "authenticator", "vpn", "antivirus", "cleaner", "booster",
            "adblock", "speedtest", "banking", "wallet"
        )

        private val EXCLUDED_EXACT_TITLES = setOf(
            "settings", "calculator", "calendar", "clock", "camera", "contacts",
            "phone", "messages", "gallery", "files", "my files", "downloads",
            "chrome", "firefox", "brave", "opera", "microsoft edge", "edge", "duckduckgo",
            "facebook", "instagram", "threads", "tiktok", "snapchat", "reddit",
            "pinterest", "linkedin", "x", "twitter", "discord", "whatsapp",
            "telegram", "signal", "messenger", "spotify", "youtube", "netflix",
            "twitch", "gmail", "outlook", "google maps", "maps", "waze",
            "drive", "google drive", "photos", "google photos", "play store",
            "galaxy store", "zarchiver", "zarchiver pro", "solid explorer",
            "cx file explorer", "mixplorer", "fx", "total commander", "material files",
            "amaze", "gboard", "swiftkey", "shizuku", "magisk", "termux"
        )

        fun guessMimeType(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return when (ext) {
                "json" -> "application/json"
                "xml" -> "text/xml"
                "ini", "txt" -> "text/plain"
                "zip", "mcworld", "mctemplate" -> "application/zip"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            }
        }

        fun formatByteSize(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            }
        }
    }
}

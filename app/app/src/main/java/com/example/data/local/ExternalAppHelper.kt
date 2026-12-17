package com.example.data.local

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ExternalRestoreApp(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val viewComponent: ComponentName?,
    val sendComponent: ComponentName?,
    val launchIntent: Intent? = null,
    val isFileManager: Boolean = false
)

data class ExternalPickApp(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val getContentComponent: ComponentName?,
    val launchIntent: Intent? = null,
    val isFileManager: Boolean = false
)

data class ExternalExplorerApp(
    val packageName: String,
    val label: String,
    val icon: Drawable?,
    val isDedicatedFileManager: Boolean
)

object ExternalAppHelper {

    private val EXCLUDED_SYSTEM_PICKERS = setOf(
        "com.android.documentsui",
        "com.google.android.documentsui"
    )

    private val KNOWN_FILE_MANAGER_PACKAGES = listOf(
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
        "com.google.android.apps.nbu.files",
        "com.sec.android.app.myfiles",
        "com.mi.android.globalFileexplorer",
        "com.estrongs.android.pop",
        "com.lonelycatgames.Xplore",
        "com.rhmsoft.fm",
        "com.speedsoftware.rootexplorer",
        "com.jrummy.root.browserfree",
        "bin.mt.plus",
        "com.rarlab.rar"
    )

    private val NON_FILE_MANAGER_PACKAGE_HINTS = setOf(
        "browser", "chrome", "firefox", "opera", "brave", "vivaldi", "duckduckgo",
        "whatsapp", "telegram", "discord", "slack", "signal", "messenger",
        "facebook", "instagram", "reddit", "twitter", "tiktok",
        "gm", "gmail", "outlook", "mail", "docs", "dropbox", "box", "onedrive", "drive",
        "gallery", "photos", "music", "video", "player", "termux"
    )

    private val FILE_MANAGER_KEYWORDS = setOf(
        "file", "explorer", "manager", "commander", "archiver", "zip", "rar", "root", "browse"
    )

    fun discoverInstalledFileManagers(context: Context): List<ExternalExplorerApp> {
        return discoverAllExplorerApps(context).filter { it.isDedicatedFileManager }
    }

    fun discoverAllExplorerApps(context: Context): List<ExternalExplorerApp> {
        val pm = context.packageManager
        val appFilesIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES)
        val folderViewIntent = Intent(Intent.ACTION_VIEW).setType("resource/folder")
        val zipViewIntent = Intent(Intent.ACTION_VIEW).setType("application/zip")
        val getContentIntent = Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
        val sendIntent = Intent(Intent.ACTION_SEND).setType("*/*")

        val looksLikeFileManager = { info: ResolveInfo ->
            val pkgLower = info.activityInfo.packageName.lowercase()
            val labelLower = info.loadLabel(pm)?.toString().orEmpty().lowercase()
            val looksNonManager = NON_FILE_MANAGER_PACKAGE_HINTS.any { hint ->
                pkgLower.split('.').any { it == hint }
            }
            !looksNonManager && FILE_MANAGER_KEYWORDS.any { kw ->
                kw in pkgLower || kw in labelLower
            }
        }

        val zipFileManagers = queryActivities(pm, zipViewIntent)
            .filter(looksLikeFileManager)

        // Some file-explorer shortcut apps only expose a launcher activity.
        // Include those by their app/package name even if they do not handle file intents.
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val fileExplorerShortcuts = queryActivities(pm, launcherIntent)
            .filter(looksLikeFileManager)

        val dedicatedFileManagerPkgs = (
            queryActivities(pm, appFilesIntent) +
                queryActivities(pm, folderViewIntent) +
                zipFileManagers +
                fileExplorerShortcuts
            )
            .map { it.activityInfo.packageName }
            .toSet() + KNOWN_FILE_MANAGER_PACKAGES

        val allCandidates = (
            queryActivities(pm, appFilesIntent) +
                queryActivities(pm, folderViewIntent) +
                zipFileManagers +
                fileExplorerShortcuts +
                queryActivities(pm, getContentIntent) +
                queryActivities(pm, sendIntent)
            )
            .filter { it.activityInfo.packageName != context.packageName }
            .filter { it.activityInfo.packageName !in EXCLUDED_SYSTEM_PICKERS }

        val byPackage = LinkedHashMap<String, ExternalExplorerApp>()
        for (info in allCandidates) {
            val pkg = info.activityInfo.packageName
            if (byPackage.containsKey(pkg)) continue
            byPackage[pkg] = ExternalExplorerApp(
                packageName = pkg,
                label = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg,
                icon = runCatching { info.loadIcon(pm) }.getOrNull(),
                isDedicatedFileManager = pkg in dedicatedFileManagerPkgs
            )
        }

        for (pkg in KNOWN_FILE_MANAGER_PACKAGES) {
            if (byPackage.containsKey(pkg)) continue
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            if (launch.component == null) continue
            val appInfo = getAppInfo(pm, pkg) ?: continue
            byPackage[pkg] = ExternalExplorerApp(
                packageName = pkg,
                label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
                    ?.ifBlank { pkg } ?: pkg,
                icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull(),
                isDedicatedFileManager = true
            )
        }

        return byPackage.values.sortedWith(
            compareByDescending<ExternalExplorerApp> { it.packageName in KNOWN_FILE_MANAGER_PACKAGES }
                .thenByDescending { it.isDedicatedFileManager }
                .thenBy { it.label.lowercase() }
        )
    }

    fun findRestoreAppByPackage(
        context: Context,
        fileName: String,
        packageName: String
    ): ExternalRestoreApp? {
        if (packageName.isBlank()) return null
        val apps = discoverRestoreApps(context, fileName)
        apps.firstOrNull { it.packageName == packageName }?.let { return it }

        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage(packageName) ?: return null
        val appInfo = getAppInfo(pm, packageName) ?: return null
        return ExternalRestoreApp(
            packageName = packageName,
            label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
                ?.ifBlank { packageName } ?: packageName,
            icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull(),
            viewComponent = null,
            sendComponent = null,
            launchIntent = launch,
            isFileManager = true
        )
    }

    fun findPickAppByPackage(
        context: Context,
        packageName: String
    ): ExternalPickApp? {
        if (packageName.isBlank()) return null
        val apps = discoverPickApps(context)
        apps.firstOrNull { it.packageName == packageName }?.let { return it }

        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage(packageName) ?: return null
        val appInfo = getAppInfo(pm, packageName) ?: return null
        return ExternalPickApp(
            packageName = packageName,
            label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
                ?.ifBlank { packageName } ?: packageName,
            icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull(),
            getContentComponent = null,
            launchIntent = launch,
            isFileManager = true
        )
    }

    fun discoverRestoreApps(context: Context, fileName: String): List<ExternalRestoreApp> {
        val pm = context.packageManager
        val safeName = fileName.replace(Regex("[/\\\\]"), "_").ifBlank { "save.dat" }
        val probeFile = File(File(context.cacheDir, "restored_saves"), safeName)
        val probeUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            probeFile
        )
        val mimeType = SaveFileScanner.guessMimeType(safeName)

        val viewSpecificIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(probeUri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val viewGenericIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(probeUri, "*/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val sendGenericIntent = Intent(Intent.ACTION_SEND).apply {
            type = "*/*"
        }
        val sendBinaryIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
        }

        val appFilesPkgs = (
            queryActivities(pm, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES)) +
                queryActivities(pm, Intent(Intent.ACTION_VIEW).setType("resource/folder"))
            )
            .map { it.activityInfo.packageName }.toSet()

        val viewMatches = (queryActivities(pm, viewSpecificIntent) + queryActivities(pm, viewGenericIntent))
            .filter { it.activityInfo.packageName != context.packageName }
            .filter { it.activityInfo.packageName !in EXCLUDED_SYSTEM_PICKERS }

        val sendMatches = (queryActivities(pm, sendGenericIntent) + queryActivities(pm, sendBinaryIntent))
            .filter { it.activityInfo.packageName != context.packageName }
            .filter { it.activityInfo.packageName !in EXCLUDED_SYSTEM_PICKERS }

        val byPackage = LinkedHashMap<String, ExternalRestoreApp>()

        for (info in sendMatches) {
            val pkg = info.activityInfo.packageName
            val isFileMgr = pkg in KNOWN_FILE_MANAGER_PACKAGES || pkg in appFilesPkgs
            val component = if (isFileMgr) null else ComponentName(pkg, info.activityInfo.name)
            if (byPackage[pkg] == null) {
                byPackage[pkg] = ExternalRestoreApp(
                    packageName = pkg,
                    label = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg,
                    icon = runCatching { info.loadIcon(pm) }.getOrNull(),
                    viewComponent = null,
                    sendComponent = component,
                    launchIntent = pm.getLaunchIntentForPackage(pkg),
                    isFileManager = isFileMgr
                )
            }
        }

        for (info in viewMatches) {
            val pkg = info.activityInfo.packageName
            val isFileMgr = pkg in KNOWN_FILE_MANAGER_PACKAGES || pkg in appFilesPkgs
            val component = if (isFileMgr) null else ComponentName(pkg, info.activityInfo.name)
            val existing = byPackage[pkg]
            if (existing == null) {
                byPackage[pkg] = ExternalRestoreApp(
                    packageName = pkg,
                    label = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg,
                    icon = runCatching { info.loadIcon(pm) }.getOrNull(),
                    viewComponent = component,
                    sendComponent = null,
                    launchIntent = pm.getLaunchIntentForPackage(pkg),
                    isFileManager = isFileMgr
                )
            } else if (!isFileMgr && existing.viewComponent == null) {
                byPackage[pkg] = existing.copy(viewComponent = component)
            }
        }

        for (pkg in (KNOWN_FILE_MANAGER_PACKAGES + appFilesPkgs).distinct()) {
            if (byPackage.containsKey(pkg) || pkg in EXCLUDED_SYSTEM_PICKERS || pkg == context.packageName) continue
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val appInfo = getAppInfo(pm, pkg) ?: continue
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
                ?.ifBlank { pkg } ?: pkg
            val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
            byPackage[pkg] = ExternalRestoreApp(
                packageName = pkg,
                label = label,
                icon = icon,
                viewComponent = null,
                sendComponent = null,
                launchIntent = launch,
                isFileManager = true
            )
        }

        return byPackage.values.sortedWith(
            compareByDescending<ExternalRestoreApp> { it.packageName in KNOWN_FILE_MANAGER_PACKAGES }
                .thenByDescending { it.isFileManager }
                .thenByDescending { it.sendComponent != null && it.viewComponent != null }
                .thenBy { it.label.lowercase() }
        )
    }

    fun discoverPickApps(context: Context): List<ExternalPickApp> {
        val pm = context.packageManager
        val getContentGeneric = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
        }
        val getContentOpenable = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        val appFilesPkgs = queryActivities(pm, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_FILES))
            .map { it.activityInfo.packageName }.toSet()

        val matches = (queryActivities(pm, getContentGeneric) + queryActivities(pm, getContentOpenable))
            .filter { it.activityInfo.packageName != context.packageName }
            .filter { it.activityInfo.packageName !in EXCLUDED_SYSTEM_PICKERS }

        val byPackage = LinkedHashMap<String, ExternalPickApp>()
        for (info in matches) {
            val pkg = info.activityInfo.packageName
            if (byPackage.containsKey(pkg)) continue
            val component = ComponentName(pkg, info.activityInfo.name)
            byPackage[pkg] = ExternalPickApp(
                packageName = pkg,
                label = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg,
                icon = runCatching { info.loadIcon(pm) }.getOrNull(),
                getContentComponent = component,
                launchIntent = pm.getLaunchIntentForPackage(pkg),
                isFileManager = pkg in KNOWN_FILE_MANAGER_PACKAGES || pkg in appFilesPkgs
            )
        }

        for (pkg in (KNOWN_FILE_MANAGER_PACKAGES + appFilesPkgs).distinct()) {
            if (byPackage.containsKey(pkg) || pkg in EXCLUDED_SYSTEM_PICKERS || pkg == context.packageName) continue
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val appInfo = getAppInfo(pm, pkg) ?: continue
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrNull()
                ?.ifBlank { pkg } ?: pkg
            val icon = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
            byPackage[pkg] = ExternalPickApp(
                packageName = pkg,
                label = label,
                icon = icon,
                getContentComponent = null,
                launchIntent = launch,
                isFileManager = true
            )
        }

        return byPackage.values.sortedWith(
            compareByDescending<ExternalPickApp> { it.packageName in KNOWN_FILE_MANAGER_PACKAGES }
                .thenByDescending { it.isFileManager }
                .thenByDescending { it.getContentComponent != null }
                .thenBy { it.label.lowercase() }
        )
    }

    fun buildPickIntentForApp(app: ExternalPickApp): Intent? {
        val comp = app.getContentComponent ?: return null
        return Intent(Intent.ACTION_GET_CONTENT).apply {
            component = comp
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
    }

    suspend fun clearAutoExtractedStaging(context: Context) = withContext(Dispatchers.IO) {
        runCatching {
            val rootDir = context.getExternalFilesDir("Restored") ?: File(context.filesDir, "Restored")
            File(rootDir, "Extracted").deleteRecursively()
        }
    }

    fun getExtractedRootPath(context: Context): String {
        return "Android/data/${context.packageName}/files/Restored/Extracted"
    }

    suspend fun stageExtractedFileAtDestinationPath(
        context: Context,
        destinationRelativePath: String,
        bytes: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val cleanSegments = destinationRelativePath
                .replace('\\', '/')
                .split('/')
                .filter { it.isNotBlank() && it != "." && it != ".." }
                .ifEmpty { listOf("save.dat") }

            val rootDir = context.getExternalFilesDir("Restored") ?: File(context.filesDir, "Restored")
            val extractedRoot = File(rootDir, "Extracted").apply { mkdirs() }
            var currentDir = extractedRoot
            for (dirSeg in cleanSegments.dropLast(1)) {
                currentDir = File(currentDir, dirSeg)
            }
            currentDir.mkdirs()

            val targetFile = File(currentDir, cleanSegments.last())
            targetFile.writeBytes(bytes)

            val relPath = cleanSegments.joinToString("/")
            Result.success("Android/data/${context.packageName}/files/Restored/Extracted/$relPath")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun stageFileForExternalFileManager(
        context: Context,
        gameTitle: String,
        fileName: String,
        bytes: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val safeGameDir = gameTitle
                .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
                .trim()
                .take(48)
                .ifBlank { "Saves" }
            val safeFileName = fileName
                .replace(Regex("[/\\\\]"), "_")
                .ifBlank { "save.dat" }
            val rootDir = context.getExternalFilesDir("Restored") ?: File(context.filesDir, "Restored")
            val targetDir = File(rootDir, safeGameDir).apply { mkdirs() }
            val targetFile = File(targetDir, safeFileName)
            targetFile.writeBytes(bytes)
            Result.success("Android/data/${context.packageName}/files/Restored/$safeGameDir/$safeFileName")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun launchSpecificApp(
        context: Context,
        app: ExternalRestoreApp,
        uri: Uri,
        fileName: String,
        mimeType: String,
        preferSend: Boolean = app.sendComponent != null
    ): Boolean {
        val useSend = if (preferSend) app.sendComponent != null else app.viewComponent == null
        val targetComponent = if (useSend) app.sendComponent else app.viewComponent
        if (targetComponent == null) return false

        val intent = if (useSend) {
            Intent(Intent.ACTION_SEND).apply {
                component = targetComponent
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                putExtra(Intent.EXTRA_TITLE, fileName)
                clipData = ClipData.newUri(context.contentResolver, fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                component = targetComponent
                setDataAndType(uri, mimeType)
                clipData = ClipData.newUri(context.contentResolver, fileName, uri)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }

        return try {
            context.grantUriPermission(
                targetComponent.packageName,
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    if (!useSend) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
            )
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun launchRawIntent(context: Context, launchIntent: Intent?): Boolean {
        val intent = launchIntent ?: return false
        return try {
            context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun launchSendChooser(
        context: Context,
        uri: Uri,
        fileName: String
    ): Boolean {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            putExtra(Intent.EXTRA_TITLE, fileName)
            clipData = ClipData.newUri(context.contentResolver, fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "Open with")
        excludeDocumentsUiIfAlternativesExist(context, listOf(sendIntent), chooser)
        return try {
            context.startActivity(chooser)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun excludeDocumentsUiIfAlternativesExist(
        context: Context,
        intents: List<Intent>,
        chooser: Intent
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val allMatches = intents.flatMap { queryActivities(context.packageManager, it) }
        val nonExcludedCount = allMatches.count {
            it.activityInfo.packageName != context.packageName &&
                it.activityInfo.packageName !in EXCLUDED_SYSTEM_PICKERS
        }
        if (nonExcludedCount > 0) {
            val excluded = allMatches
                .filter { it.activityInfo.packageName in EXCLUDED_SYSTEM_PICKERS }
                .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
                .distinct()
                .toTypedArray()
            if (excluded.isNotEmpty()) {
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded)
            }
        }
    }

    private fun getAppInfo(pm: PackageManager, pkg: String) = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(pkg, 0)
        }
    }.getOrNull()

    private fun queryActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

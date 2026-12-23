package com.example.ui.vault

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.ExternalAppHelper
import com.example.data.local.ExternalRestoreApp
import com.example.data.local.LinkedFoldersStore
import com.example.data.local.SaveFileScanner
import com.example.data.model.CloudGame
import com.example.data.model.CloudSaveFile
import com.example.data.model.GameCategory
import com.example.data.model.LinkedFolder

private data class StagedRestorePrompt(
    val fileName: String,
    val stagedPath: String,
    val app: ExternalRestoreApp?,
    val targetFolderHint: String?,
    val save: CloudSaveFile? = null,
    val isZipBundle: Boolean = false
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GameDetailScreen(
    game: CloudGame?,
    gameId: String,
    allGames: List<CloudGame> = emptyList(),
    viewModel: VaultViewModel,
    linkedFolders: List<LinkedFolder>,
    restoringSaveId: String?,
    defaultExplorerPackage: String = LinkedFoldersStore.EXPLORER_ASK,
    defaultExplorerLabel: String = "Ask Every Time",
    onNavigateToGame: (String) -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val savesState by remember(gameId) {
        viewModel.observeSavesForGame(gameId)
    }.collectAsStateWithLifecycle()

    var pendingRestoreSave by remember { mutableStateOf<CloudSaveFile?>(null) }
    var pendingTreeRestoreSave by remember { mutableStateOf<CloudSaveFile?>(null) }
    var pendingExportSave by remember { mutableStateOf<CloudSaveFile?>(null) }
    var pendingDeleteSave by remember { mutableStateOf<CloudSaveFile?>(null) }
    var stagedRestorePrompt by remember { mutableStateOf<StagedRestorePrompt?>(null) }
    var restoreAllSummary by remember { mutableStateOf<RestoreAllSummary?>(null) }
    var pendingRetryRestoreAllSaves by remember { mutableStateOf<List<CloudSaveFile>?>(null) }
    var showMergeDialog by remember { mutableStateOf(false) }
    var showDeleteGameDialog by remember { mutableStateOf(false) }

    val restoreTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        val save = pendingTreeRestoreSave
        val retrySaves = pendingRetryRestoreAllSaves
        pendingTreeRestoreSave = null
        pendingRetryRestoreAllSaves = null
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            } catch (_: SecurityException) {
            }
            if (save != null) {
                viewModel.linkFolderAndRestoreSingleSave(
                    game = game,
                    gameId = gameId,
                    save = save,
                    targetTreeUri = treeUri
                )
            } else if (!retrySaves.isNullOrEmpty()) {
                viewModel.linkFolderAndRestoreAllForGame(
                    context = context,
                    game = game,
                    gameId = gameId,
                    saves = retrySaves,
                    targetTreeUri = treeUri
                ) { summary ->
                    restoreAllSummary = summary
                }
            } else {
                viewModel.onFolderLinked(treeUri)
            }
        }
    }

    val exportDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { destUri ->
        val save = pendingExportSave
        pendingExportSave = null
        if (destUri != null && save != null) {
            viewModel.exportSaveToDocumentUri(gameId, save, destUri)
        }
    }

    fun resolveTargetFolderHint(): String? {
        val pkg = game?.packageHint?.takeIf { it.isNotBlank() }
        val folder = game?.folderLabel?.takeIf {
            it.isNotBlank() &&
                !it.equals("Imported Save", ignoreCase = true) &&
                !it.equals("Linked Folder", ignoreCase = true)
        }
        return when {
            pkg != null && folder?.contains("Android/", ignoreCase = true) == true -> folder
            pkg != null -> "Android/data/$pkg"
            else -> folder
        }
    }

    fun copyFolderPathToClipboard(stagedPath: String) {
        val folderPath = stagedPath.substringBeforeLast('/', stagedPath)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("Restored save folder", folderPath))
    }

    fun stageAndOpenApp(save: CloudSaveFile, app: ExternalRestoreApp) {
        viewModel.restoreSingleSaveAutoOrStage(
            context = context,
            game = game,
            gameId = gameId,
            save = save
        ) { extractedPath, destFolder ->
            copyFolderPathToClipboard(extractedPath)
            stagedRestorePrompt = StagedRestorePrompt(
                fileName = save.fileName,
                stagedPath = extractedPath,
                app = app,
                targetFolderHint = destFolder,
                save = save,
                isZipBundle = false
            )
        }
    }

    fun restoreViaApp(
        save: CloudSaveFile,
        app: ExternalRestoreApp,
        preferSend: Boolean = app.sendComponent != null
    ) {
        if (app.sendComponent != null || app.viewComponent != null) {
            viewModel.prepareSaveForExternalApp(
                gameId = gameId,
                save = save
            ) { uri, fileName, mimeType ->
                val launched = ExternalAppHelper.launchSpecificApp(
                    context = context,
                    app = app,
                    uri = uri,
                    fileName = fileName,
                    mimeType = mimeType,
                    preferSend = preferSend
                )
                if (!launched) {
                    stageAndOpenApp(save, app)
                }
            }
        } else {
            stageAndOpenApp(save, app)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = game?.gameTitle ?: "App Saves",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (game != null) {
                            Text(
                                text = "${game.resolvedCategory().displayLabel} • ${game.saveCount} save(s)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("detail_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Vault"
                        )
                    }
                },
                actions = {
                    if (game != null) {
                        IconButton(
                            onClick = { showMergeDialog = true },
                            modifier = Modifier.testTag("merge_game_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.DriveFileMove,
                                contentDescription = "Move or merge into another app"
                            )
                        }
                        IconButton(
                            onClick = { showDeleteGameDialog = true },
                            modifier = Modifier.testTag("delete_game_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Delete app from cloud"
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            when (val state = savesState) {
                is UiState.Loading -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }

                is UiState.Error -> {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = state.message,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                is UiState.Success -> {
                    val saves = state.data
                    if (saves.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = "No cloud snapshots remaining for this app.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        val groupedBySubfolder = remember(saves) {
                            saves.groupBy { save ->
                                save.relativePath.substringBeforeLast('/', "").ifBlank { "Root Folder" }
                            }
                        }

                        LazyColumn(
                            modifier = Modifier
                                .widthIn(max = 840.dp)
                                .fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            item {
                                val targetHint = resolveTargetFolderHint()
                                val isBundling = restoringSaveId == "bundle_$gameId" ||
                                    restoringSaveId == "merge_$gameId"
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                                    ),
                                    shape = MaterialTheme.shapes.large,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(16.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = if (targetHint != null) {
                                                        "Origin: $targetHint"
                                                    } else {
                                                        "Unified App Backup"
                                                    },
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = "${saves.size} file(s) • ${groupedBySubfolder.size} folder(s) • ${SaveFileScanner.formatByteSize(game?.totalBytes ?: saves.sumOf { it.originalBytes })}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                                )
                                            }
                                        }
                                        if (game != null) {
                                            Spacer(modifier = Modifier.height(10.dp))
                                            val activeCategory = game.resolvedCategory()
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .horizontalScroll(rememberScrollState()),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                GameCategory.VAULT_FILTERS.forEach { cat ->
                                                    FilterChip(
                                                        selected = activeCategory == cat,
                                                        onClick = {
                                                            if (activeCategory != cat) {
                                                                viewModel.updateCloudGameCategory(gameId, cat)
                                                            }
                                                        },
                                                        label = { Text(cat.displayLabel) },
                                                        modifier = Modifier.testTag("detail_cat_${cat.name.lowercase()}")
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Button(
                                            onClick = {
                                                viewModel.restoreAllForGame(
                                                    context = context,
                                                    game = game,
                                                    gameId = gameId,
                                                    saves = saves
                                                ) { summary ->
                                                    restoreAllSummary = summary
                                                }
                                            },
                                            enabled = !isBundling,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("restore_all_zip_button")
                                        ) {
                                            if (isBundling) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(16.dp),
                                                    strokeWidth = 2.dp
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text("Restoring & Placing Files...")
                                            } else {
                                                Icon(
                                                    Icons.Filled.FolderZip,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text("Restore All Data (Auto-Place & Overwrite)")
                                            }
                                        }
                                    }
                                }
                            }

                            groupedBySubfolder.forEach { (subfolder, folderSaves) ->
                                item(key = "subfolder_header_$subfolder") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Folder,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = subfolder,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = "${folderSaves.size}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                items(folderSaves, key = { it.id }) { save ->
                                    SaveSnapshotCard(
                                        save = save,
                                        isRestoring = restoringSaveId == save.id,
                                        onRestoreClick = {
                                            val autoSafMatch = viewModel.findBestSafTarget(game)
                                            when (defaultExplorerPackage) {
                                                LinkedFoldersStore.EXPLORER_SYSTEM_PICKER -> {
                                                    if (autoSafMatch != null) {
                                                        viewModel.restoreSaveToLinkedTree(
                                                            gameId = gameId,
                                                            save = save,
                                                            targetTreeUri = Uri.parse(autoSafMatch.folder.uriString),
                                                            targetSubdirPrefix = autoSafMatch.subdirPrefix
                                                        )
                                                    } else if (linkedFolders.any { it.isSafTree }) {
                                                        pendingRestoreSave = save
                                                    } else {
                                                        pendingTreeRestoreSave = save
                                                        restoreTreeLauncher.launch(
                                                            viewModel.buildInitialTreeUriForPath(
                                                                viewModel.resolveDestinationFolderForGame(game)
                                                            )
                                                        )
                                                    }
                                                }
                                                LinkedFoldersStore.EXPLORER_ASK -> {
                                                    if (autoSafMatch != null) {
                                                        viewModel.restoreSaveToLinkedTree(
                                                            gameId = gameId,
                                                            save = save,
                                                            targetTreeUri = Uri.parse(autoSafMatch.folder.uriString),
                                                            targetSubdirPrefix = autoSafMatch.subdirPrefix
                                                        )
                                                    } else {
                                                        pendingRestoreSave = save
                                                    }
                                                }
                                                else -> {
                                                    val app = ExternalAppHelper.findRestoreAppByPackage(
                                                        context = context,
                                                        fileName = save.fileName,
                                                        packageName = defaultExplorerPackage
                                                    )
                                                    if (app != null && !app.isFileManager &&
                                                        (app.sendComponent != null || app.viewComponent != null)
                                                    ) {
                                                        restoreViaApp(save, app)
                                                    } else if (app != null) {
                                                        stageAndOpenApp(save, app)
                                                    } else {
                                                        viewModel.showStatusMessage("$defaultExplorerLabel is not installed. Choose another app.")
                                                        pendingRestoreSave = save
                                                    }
                                                }
                                            }
                                        },
                                        onOptionsClick = {
                                            pendingRestoreSave = save
                                        },
                                        onDelete = { pendingDeleteSave = save }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val saveForRestore = pendingRestoreSave
    if (saveForRestore != null) {
        val externalApps = remember(saveForRestore.id, saveForRestore.fileName) {
            ExternalAppHelper.discoverRestoreApps(context, saveForRestore.fileName)
        }
        val safFolders = remember(linkedFolders) { linkedFolders.filter { it.isSafTree } }

        AlertDialog(
            onDismissRequest = { pendingRestoreSave = null },
            title = { Text("Open with") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Select an app to restore ${saveForRestore.fileName} (SHA-256 verified):",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    FilledTonalButton(
                        onClick = {
                            pendingRestoreSave = null
                            viewModel.prepareSaveForExternalApp(
                                gameId = gameId,
                                save = saveForRestore
                            ) { uri, fileName, _ ->
                                val launched = ExternalAppHelper.launchSendChooser(
                                    context = context,
                                    uri = uri,
                                    fileName = fileName
                                )
                                if (!launched) {
                                    viewModel.showStatusMessage("No compatible app found to receive $fileName.")
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("restore_open_with_app_option")
                    ) {
                        Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("System Share Sheet (All Apps)")
                    }

                    if (externalApps.isNotEmpty()) {
                        Text(
                            text = "Installed Apps (${externalApps.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        externalApps.forEach { app ->
                            ExternalAppRestoreRow(
                                app = app,
                                onSelect = { preferSend ->
                                    pendingRestoreSave = null
                                    restoreViaApp(saveForRestore, app, preferSend)
                                }
                            )
                        }
                    }

                    Text(
                        text = if (safFolders.isNotEmpty()) "Linked SAF Folders" else "Direct Folder Restore (if supported)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    safFolders.forEach { folder ->
                        val safMatch = remember(game, linkedFolders) { viewModel.findBestSafTarget(game) }
                        Surface(
                            onClick = {
                                pendingRestoreSave = null
                                viewModel.restoreSaveToLinkedTree(
                                    gameId = gameId,
                                    save = saveForRestore,
                                    targetTreeUri = Uri.parse(folder.uriString),
                                    targetSubdirPrefix = if (safMatch?.folder?.uriString == folder.uriString) safMatch.subdirPrefix else null
                                )
                            },
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Filled.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(folder.displayName, style = MaterialTheme.typography.titleSmall)
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            pendingTreeRestoreSave = saveForRestore
                            pendingRestoreSave = null
                            restoreTreeLauncher.launch(null)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("restore_pick_folder_button")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Pick Device Folder (System Picker)")
                    }
                    OutlinedButton(
                        onClick = {
                            pendingRestoreSave = null
                            pendingExportSave = saveForRestore
                            exportDocLauncher.launch(saveForRestore.fileName)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("export_save_${saveForRestore.id}")
                    ) {
                        Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Export File As...")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingRestoreSave = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    val stagedPrompt = stagedRestorePrompt
    if (stagedPrompt != null) {
        var copiedPath by remember(stagedPrompt) { mutableStateOf(true) }
        val appLabel = stagedPrompt.app?.label ?: "File Manager"
        AlertDialog(
            onDismissRequest = { stagedRestorePrompt = null },
            title = { Text(if (stagedPrompt.isZipBundle) "Folder Bundle Ready" else "Save Ready to Move") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "${stagedPrompt.fileName} is SHA-256 verified and saved to:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stagedPrompt.stagedPath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                    if (!stagedPrompt.targetFolderHint.isNullOrBlank()) {
                        Text(
                            text = "Target folder: ${stagedPrompt.targetFolderHint}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    val isAndroidDataDest = !stagedPrompt.targetFolderHint.isNullOrBlank() && (
                        stagedPrompt.targetFolderHint.startsWith("Android/data", ignoreCase = true) ||
                            stagedPrompt.targetFolderHint.startsWith("Android/obb", ignoreCase = true)
                        )
                    val isUnlinkedRestoreTarget = stagedPrompt.targetFolderHint.equals(
                        "${SaveFileScanner.GINX_HUB_REL_PATH}/Restored",
                        ignoreCase = true
                    )
                    val isAndroid14Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    Text(
                        text = when {
                            stagedPrompt.isZipBundle ->
                                "Open $appLabel, browse to the folder above, and extract ${stagedPrompt.fileName} into your game's save folder."
                            isUnlinkedRestoreTarget ->
                                "This game's save path is not linked in Find Saves. Move ${stagedPrompt.fileName} from the folder above into Documents/Ginx/Restored."
                            isAndroidDataDest && isAndroid14Plus ->
                                "Android 14+ blocks apps from writing directly to Android/data on non-rooted devices (even if saves were copied to Documents/Ginx). Open $appLabel, browse to the folder above, and move ${stagedPrompt.fileName} into ${stagedPrompt.targetFolderHint}."
                            else ->
                                "Open $appLabel, browse to the folder above, and move ${stagedPrompt.fileName} into your game's save folder—or grant direct folder access below so Ginx places it automatically."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (stagedPrompt.save != null && !stagedPrompt.isZipBundle) {
                        OutlinedButton(
                            onClick = {
                                pendingTreeRestoreSave = stagedPrompt.save
                                stagedRestorePrompt = null
                                restoreTreeLauncher.launch(
                                    viewModel.buildInitialTreeUriForPath(stagedPrompt.targetFolderHint)
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("staged_grant_direct_folder_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Grant Direct Folder Access")
                        }
                    }
                }
            },
            confirmButton = {
                if (stagedPrompt.app != null) {
                    Button(
                        onClick = {
                            stagedRestorePrompt = null
                            val fallbackLaunch = stagedPrompt.app.launchIntent
                                ?: context.packageManager.getLaunchIntentForPackage(stagedPrompt.app.packageName)
                            val opened = ExternalAppHelper.launchRawIntent(context, fallbackLaunch)
                            if (!opened) {
                                viewModel.showStatusMessage("Could not open $appLabel. File saved at ${stagedPrompt.stagedPath}")
                            }
                        },
                        modifier = Modifier.testTag("open_staged_explorer_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Open $appLabel")
                    }
                } else {
                    TextButton(onClick = { stagedRestorePrompt = null }) {
                        Text("Done")
                    }
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            copyFolderPathToClipboard(stagedPrompt.stagedPath)
                            copiedPath = true
                        },
                        modifier = Modifier.testTag("copy_staged_path_button")
                    ) {
                        Text(if (copiedPath) "Path Copied" else "Copy Path")
                    }
                    TextButton(onClick = { stagedRestorePrompt = null }) {
                        Text("Close")
                    }
                }
            }
        )
    }

    val summary = restoreAllSummary
    if (summary != null) {
        val currentSaves = (savesState as? UiState.Success)?.data.orEmpty()
        RestoreAllSummaryDialog(
            summary = summary,
            defaultExplorerPackage = defaultExplorerPackage,
            defaultExplorerLabel = defaultExplorerLabel,
            onGrantTargetFolder = summary.primaryDestinationHint?.let { hint ->
                {
                    restoreAllSummary = null
                    pendingRetryRestoreAllSaves = currentSaves
                    restoreTreeLauncher.launch(viewModel.buildInitialTreeUriForPath(hint))
                }
            },
            onDismiss = { restoreAllSummary = null }
        )
    }

    if (showMergeDialog && game != null) {
        val otherGames = remember(allGames, gameId) { allGames.filter { it.id != gameId } }
        var customTargetName by remember(game) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showMergeDialog = false },
            title = { Text("Unify Into App") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Move all saves from \"${game.gameTitle}\" into another app so its folders stay together:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (otherGames.isNotEmpty()) {
                        Text(
                            text = "Existing Apps in Vault",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        otherGames.forEach { target ->
                            Surface(
                                onClick = {
                                    showMergeDialog = false
                                    viewModel.mergeGameInto(gameId, target, target.gameTitle) { newId ->
                                        onNavigateToGame(newId)
                                    }
                                },
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.DriveFileMove,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(target.gameTitle, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "${target.saveCount} save(s)",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = customTargetName,
                        onValueChange = { if (it.length <= 100) customTargetName = it },
                        label = { Text("Or Rename / New Unified App Name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("merge_custom_title_input")
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = customTargetName.trim().isNotBlank(),
                    onClick = {
                        val name = customTargetName.trim()
                        showMergeDialog = false
                        viewModel.mergeGameInto(gameId, null, name) { newId ->
                            onNavigateToGame(newId)
                        }
                    },
                    modifier = Modifier.testTag("confirm_merge_button")
                ) {
                    Text("Move & Rename")
                }
            },
            dismissButton = {
                TextButton(onClick = { showMergeDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    val deleteTarget = pendingDeleteSave
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteSave = null },
            title = { Text("Delete Snapshot?") },
            text = {
                Text("Remove \"${deleteTarget.fileName}\" from your cloud vault? Local files on your devices will not be affected.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingDeleteSave = null
                        viewModel.deleteSaveSnapshot(gameId, deleteTarget)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSave = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showDeleteGameDialog && game != null) {
        AlertDialog(
            onDismissRequest = { showDeleteGameDialog = false },
            title = { Text("Remove ${game.gameTitle}?") },
            text = {
                Text("Delete all ${game.saveCount} cloud save snapshot(s) for ${game.gameTitle}?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteGameDialog = false
                        viewModel.deleteCloudGame(gameId, game.gameTitle)
                        onBack()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Delete All")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteGameDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun SaveSnapshotCard(
    save: CloudSaveFile,
    isRestoring: Boolean,
    onRestoreClick: () -> Unit,
    onOptionsClick: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = save.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            Icons.Filled.Verified,
                            contentDescription = "SHA-256 verified",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${SaveFileScanner.formatByteSize(save.originalBytes)} • ${save.deviceName} • ${formatFirestoreTimestamp(save.updatedAt ?: save.createdAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_snapshot_${save.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete snapshot ${save.fileName}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!save.syncNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = save.syncNote,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = onRestoreClick,
                    enabled = !isRestoring,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .testTag("restore_folder_${save.id}")
                ) {
                    if (isRestoring) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(Icons.Filled.DownloadForOffline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Restore", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                OutlinedButton(
                    onClick = onOptionsClick,
                    enabled = !isRestoring,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .testTag("restore_options_${save.id}")
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open With", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ExternalAppRestoreRow(
    app: ExternalRestoreApp,
    onSelect: (preferSend: Boolean) -> Unit
) {
    val iconBitmap = remember(app.packageName) {
        runCatching { app.icon?.toBitmap(width = 96, height = 96)?.asImageBitmap() }.getOrNull()
    }
    val defaultPreferSend = app.sendComponent != null
    val subtitleText = when {
        app.sendComponent != null -> "Send save file to app"
        app.viewComponent != null -> "Open save file in app"
        else -> "Stage save & open ${app.label}"
    }

    Surface(
        onClick = { onSelect(defaultPreferSend) },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("external_app_${app.packageName}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap,
                    contentDescription = "${app.label} icon",
                    modifier = Modifier.size(32.dp)
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            if (app.sendComponent != null && app.viewComponent != null) {
                TextButton(
                    onClick = { onSelect(false) },
                    modifier = Modifier.testTag("external_app_open_${app.packageName}")
                ) {
                    Text("Open")
                }
            }
        }
    }
}

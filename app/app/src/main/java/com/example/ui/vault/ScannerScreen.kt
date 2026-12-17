package com.example.ui.vault

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.local.ExternalAppHelper
import com.example.data.local.ExternalPickApp
import com.example.data.local.LinkedFoldersStore
import com.example.data.local.SaveFileScanner
import com.example.data.model.DiscoveredSaveFile
import com.example.data.model.GameCategory
import com.example.data.model.KnownGameProfile
import com.example.data.model.LinkedFolder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class PickMode {
    FOLDER,
    FILES
}

private data class ExplorerLinkDraft(
    val appTitle: String = "",
    val pathHint: String = "",
    val packageHint: String? = null
)

@Composable
fun ScannerScreen(
    scannerState: ScannerUiState,
    onFolderLinked: (Uri) -> Unit,
    onFolderLinkedForApp: (Uri, appTitle: String, pathHint: String, packageHint: String?) -> Unit =
        { uri, _, _, _ -> onFolderLinked(uri) },
    onGinxHubFolderLinked: (Uri) -> Unit = {},
    onUnlinkGinxHub: () -> Unit = {},
    onScanGinxHub: () -> Unit = {},
    onBuildGinxHubUri: () -> Uri? = { null },
    onLinkExplorerFolder: (appTitle: String, pathHint: String, packageHint: String?) -> Unit,
    onLinkAndScanExplorerFolder: (appTitle: String, pathHint: String, packageHint: String?) -> Unit = onLinkExplorerFolder,
    onLinkDetectedGameAutoCopy: (KnownGameProfile) -> Unit = {},
    onScanLinkedFolderNow: (LinkedFolder) -> Unit = {},
    onDismissManualScanPrompt: () -> Unit = {},
    onSelectImportTarget: (LinkedFolder?) -> Unit,
    onFilesPicked: (List<Uri>) -> Unit,
    onReassignSavesApp: (fileUris: List<String>, newAppTitle: String, newPackageHint: String?, newCategory: GameCategory?) -> Unit,
    onUnlinkFolder: (String) -> Unit,
    onRescan: () -> Unit,
    onUploadSave: (DiscoveredSaveFile, String?, String?, GameCategory?) -> Unit,
    onSyncGroup: (List<DiscoveredSaveFile>) -> Unit,
    onRemoveSyncGroup: (appTitle: String, List<DiscoveredSaveFile>) -> Unit = { _, _ -> },
    onSyncAll: () -> Unit,
    onStatusMessage: (String) -> Unit,
    onParseClipboardFolder: (String) -> SaveFileScanner.FolderPathCandidate? = { null },
    onBuildInitialTreeUri: (String?) -> Uri? = { null },
    onOpenSettings: () -> Unit = {},
    onHideApp: (KnownGameProfile) -> Unit = {},
    onSilentRefresh: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var pendingUploadFile by remember { mutableStateOf<DiscoveredSaveFile?>(null) }
    var pendingPickMode by remember { mutableStateOf<PickMode?>(null) }
    var explorerLinkDraft by remember { mutableStateOf<ExplorerLinkDraft?>(null) }
    var pendingSafLink by remember { mutableStateOf<ExplorerLinkDraft?>(null) }
    var pendingRenameGroup by remember { mutableStateOf<Pair<String, List<DiscoveredSaveFile>>?>(null) }
    var clipboardCandidate by remember { mutableStateOf<SaveFileScanner.FolderPathCandidate?>(null) }
    var dismissedCandidatePath by remember { mutableStateOf<String?>(null) }
    var expandedGroups by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun refreshClipboardCandidate() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clipText = runCatching {
            if (!clipboard.hasPrimaryClip()) null
            else clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        }.getOrNull() ?: return
        val parsed = onParseClipboardFolder(clipText)
        if (parsed != null &&
            parsed.relativePath != dismissedCandidatePath &&
            scannerState.linkedFolders.none {
                it.explorerPathHint.equals(parsed.relativePath, ignoreCase = true)
            }
        ) {
            clipboardCandidate = parsed
        }
    }

    LaunchedEffect(Unit) {
        onSilentRefresh()
    }

    LaunchedEffect(scannerState.linkedFolders) {
        refreshClipboardCandidate()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshClipboardCandidate()
                onSilentRefresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) {
                    // Folder may grant temporary read access
                }
            }
            val appLink = pendingSafLink
            pendingSafLink = null
            if (appLink != null) {
                onFolderLinkedForApp(uri, appLink.appTitle, appLink.pathHint, appLink.packageHint)
            } else {
                onFolderLinked(uri)
            }
        } else {
            pendingSafLink = null
        }
    }

    val ginxHubPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                context.contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) {
                    // Temporary access only
                }
            }
            onGinxHubFolderLinked(uri)
        }
    }

    val systemFilesPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onFilesPicked(uris)
        }
    }

    val externalAppPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val picked = mutableListOf<Uri>()
            data?.data?.let { picked.add(it) }
            val clip = data?.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { picked.add(it) }
                }
            }
            if (picked.isNotEmpty()) {
                onFilesPicked(picked.distinct())
            }
        }
    }

    fun launchWithPickApp(app: ExternalPickApp, folderHintMessage: Boolean = false) {
        val pickIntent = ExternalAppHelper.buildPickIntentForApp(app)
        if (pickIntent != null) {
            try {
                externalAppPickerLauncher.launch(pickIntent)
                return
            } catch (_: Exception) {
                // Fall back to direct app launch below
            }
        }
        val fallbackLaunch = app.launchIntent
            ?: context.packageManager.getLaunchIntentForPackage(app.packageName)
        val launched = ExternalAppHelper.launchRawIntent(context, fallbackLaunch)
        if (launched) {
            val hint = if (folderHintMessage) {
                "In ${app.label}, long-press a folder → Compress (.zip) → Share → Ginx, or share its files directly."
            } else {
                "In ${app.label}, select save files or a folder .zip → Share → Ginx to import."
            }
            onStatusMessage(hint)
        } else {
            onStatusMessage("Could not open ${app.label}.")
        }
    }

    fun openPreferredExplorerForFiles() {
        when (val explorerPkg = scannerState.defaultExplorerPackage) {
            LinkedFoldersStore.EXPLORER_SYSTEM_PICKER -> systemFilesPickerLauncher.launch(arrayOf("*/*"))
            LinkedFoldersStore.EXPLORER_ASK -> pendingPickMode = PickMode.FILES
            else -> {
                val app = ExternalAppHelper.findPickAppByPackage(context, explorerPkg)
                if (app != null) {
                    launchWithPickApp(app)
                } else {
                    onStatusMessage("${scannerState.defaultExplorerLabel} is not available. Choose another explorer.")
                    pendingPickMode = PickMode.FILES
                }
            }
        }
    }

    fun handleLinkFolderClick(prefillProfile: KnownGameProfile? = null) {
        when (scannerState.defaultExplorerPackage) {
            LinkedFoldersStore.EXPLORER_SYSTEM_PICKER -> {
                val protectedPath = prefillProfile?.let {
                    val path = it.expectedSavePathHint
                        .replace('\\', '/')
                        .removePrefix("/storage/emulated/0/")
                        .removePrefix("/sdcard/")
                        .trim('/')
                    path.startsWith("Android/data/", ignoreCase = true) ||
                        path.equals("Android/data", ignoreCase = true) ||
                        path.startsWith("Android/obb/", ignoreCase = true) ||
                        path.equals("Android/obb", ignoreCase = true)
                } == true
                if (prefillProfile != null && protectedPath && Build.VERSION.SDK_INT >= 36) {
                    onLinkAndScanExplorerFolder(
                        prefillProfile.title,
                        prefillProfile.expectedSavePathHint,
                        prefillProfile.packageName
                    )
                } else {
                    pendingSafLink = prefillProfile?.let {
                        ExplorerLinkDraft(it.title, it.expectedSavePathHint, it.packageName)
                    }
                    folderPickerLauncher.launch(
                        prefillProfile?.let { onBuildInitialTreeUri(it.expectedSavePathHint) }
                    )
                }
            }
            LinkedFoldersStore.EXPLORER_ASK -> {
                if (prefillProfile != null) {
                    explorerLinkDraft = ExplorerLinkDraft(
                        appTitle = prefillProfile.title,
                        pathHint = prefillProfile.expectedSavePathHint,
                        packageHint = prefillProfile.packageName
                    )
                } else {
                    pendingPickMode = PickMode.FOLDER
                }
            }
            else -> {
                if (prefillProfile != null) {
                    dismissedCandidatePath = prefillProfile.expectedSavePathHint
                        .replace('\\', '/')
                        .removePrefix("/storage/emulated/0/")
                        .removePrefix("/sdcard/")
                        .trim('/')
                    clipboardCandidate = null
                    onLinkAndScanExplorerFolder(
                        prefillProfile.title,
                        prefillProfile.expectedSavePathHint,
                        prefillProfile.packageName
                    )
                } else {
                    val clip = clipboardCandidate
                    explorerLinkDraft = if (clip != null) {
                        ExplorerLinkDraft(
                            appTitle = clip.appTitle,
                            pathHint = clip.relativePath,
                            packageHint = clip.packageHint
                        )
                    } else {
                        ExplorerLinkDraft()
                    }
                }
            }
        }
    }

    val groupedSaves = remember(scannerState.discoveredSaves) {
        scannerState.discoveredSaves.groupBy { it.inferredGameTitle.ifBlank { "Game Saves" } }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 840.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Discover Save Files",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Link an app save folder or import save files and zipped folders (.zip) directly from your file explorer.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { handleLinkFolderClick() },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                                .testTag("link_folder_button")
                        ) {
                            Icon(Icons.Filled.CreateNewFolder, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Link Folder", maxLines = 1)
                        }

                        FilledTonalButton(
                            onClick = { openPreferredExplorerForFiles() },
                            modifier = Modifier
                                .weight(1f)
                                .height(52.dp)
                                .testTag("pick_files_button")
                        ) {
                            Icon(Icons.Filled.FileOpen, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Pick / .zip", maxLines = 1)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Explorer: ${scannerState.defaultExplorerLabel}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = when (scannerState.defaultExplorerPackage) {
                                        LinkedFoldersStore.EXPLORER_ASK ->
                                            "Prompts for an app each time, or copy a folder path in ZArchiver and return here."
                                        LinkedFoldersStore.EXPLORER_SYSTEM_PICKER ->
                                            "Using Android's built-in picker directly."
                                        else ->
                                            "Using ${scannerState.defaultExplorerLabel}. Copy any folder path in ${scannerState.defaultExplorerLabel} and switch back to tap \"Use This Folder\"."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = onOpenSettings,
                                modifier = Modifier.testTag("scanner_open_settings_button")
                            ) {
                                Icon(
                                    Icons.Filled.Settings,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Settings")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = "Some emulators (including My Boy!) may not link correctly through third-party file managers. If linking or restoring doesn't work, open Settings and select System File Picker (DocumentsUI), then link the emulator's save folder again and grant access.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }

            item(key = "ginx_hub_card") {
                val hubLinked = scannerState.ginxHubTreeUri != null
                val needsSafGrant = !hubLinked && scannerState.ginxHubAccessBlocked
                val preferredExplorerPkg = scannerState.defaultExplorerPackage
                    .takeIf { it.isNotBlank() && it != LinkedFoldersStore.EXPLORER_SYSTEM_PICKER }
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f)
                    ),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ginx_hub_card")
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Documents/Ginx Save Hub",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = when {
                                        hubLinked -> "Linked • auto-scans copied folders & restores saves cleanly"
                                        !needsSafGrant -> "Active • tap Grant SAF if explorer-copied folders don't show yet"
                                        else -> "Folder created • tap Grant Access and choose \"Use this folder\""
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                )
                            }
                            Surface(
                                color = if (needsSafGrant) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.primaryContainer
                                },
                                shape = MaterialTheme.shapes.small
                            ) {
                                Text(
                                    text = if (needsSafGrant) "SETUP" else "ACTIVE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (needsSafGrant) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Copy any game or app folder into Documents/Ginx with your explorer, then scan it here—even when Android/data is blocked.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.9f)
                        )

                        if (scannerState.ginxHubSubfolders.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Detected in Documents/Ginx: ${scannerState.ginxHubSubfolders.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (needsSafGrant) {
                                Button(
                                    onClick = { ginxHubPickerLauncher.launch(onBuildGinxHubUri()) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("grant_ginx_hub_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.CreateNewFolder,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Grant Documents/Ginx Access", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            } else {
                                Button(
                                    onClick = onScanGinxHub,
                                    enabled = !scannerState.isScanning,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("scan_ginx_hub_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Search,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Scan Documents/Ginx", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            if (!hubLinked && !needsSafGrant) {
                                OutlinedButton(
                                    onClick = { ginxHubPickerLauncher.launch(onBuildGinxHubUri()) },
                                    modifier = Modifier.testTag("link_ginx_hub_saf_button")
                                ) {
                                    Text("Grant SAF", maxLines = 1)
                                }
                            } else if (preferredExplorerPkg != null) {
                                OutlinedButton(
                                    onClick = {
                                        val launch = context.packageManager.getLaunchIntentForPackage(preferredExplorerPkg)
                                        if (ExternalAppHelper.launchRawIntent(context, launch)) {
                                            onStatusMessage("Copy any game folder into Documents/Ginx, then return and tap Scan Documents/Ginx.")
                                        } else {
                                            onStatusMessage("Open ${scannerState.defaultExplorerLabel} and copy folders into Documents/Ginx.")
                                        }
                                    },
                                    modifier = Modifier.testTag("open_explorer_for_ginx_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Explorer", maxLines = 1)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { ginxHubPickerLauncher.launch(onBuildGinxHubUri()) },
                                    modifier = Modifier.testTag("relink_ginx_hub_button")
                                ) {
                                    Text("Re-link", maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }

            val detectedFolder = clipboardCandidate
            if (detectedFolder != null) {
                item(key = "clipboard_folder_banner") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        ),
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Folder,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Detected Folder: ${detectedFolder.appTitle}",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    Text(
                                        text = detectedFolder.relativePath,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        dismissedCandidatePath = detectedFolder.relativePath
                                        clipboardCandidate = null
                                    },
                                    modifier = Modifier.testTag("dismiss_clipboard_folder_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = "Dismiss detected folder",
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = {
                                        dismissedCandidatePath = detectedFolder.relativePath
                                        clipboardCandidate = null
                                        onLinkExplorerFolder(
                                            detectedFolder.appTitle,
                                            detectedFolder.relativePath,
                                            detectedFolder.packageHint
                                        )
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("use_clipboard_folder_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.CheckCircle,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("USE THIS FOLDER", maxLines = 1)
                                }
                                OutlinedButton(
                                    onClick = {
                                        dismissedCandidatePath = detectedFolder.relativePath
                                        clipboardCandidate = null
                                        folderPickerLauncher.launch(
                                            onBuildInitialTreeUri(detectedFolder.relativePath)
                                        )
                                    },
                                    modifier = Modifier.testTag("grant_clipboard_saf_button")
                                ) {
                                    Text("System Tree", maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }

            val manualPrompt = scannerState.manualScanPrompt
            if (manualPrompt != null) {
                item(key = "manual_scan_prompt_card") {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer
                        ),
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("manual_scan_access_prompt")
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (manualPrompt.accessBlocked) {
                                            "Folder Access Required: ${manualPrompt.appTitle}"
                                        } else {
                                            "Folder Not Found: ${manualPrompt.appTitle}"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer
                                    )
                                    Text(
                                        text = if (manualPrompt.accessBlocked) {
                                            "Android blocks direct reading of \"${manualPrompt.folderPath}\". Grant folder access below so Ginx can scan and pull its app & save data, or import files via ${scannerState.defaultExplorerLabel}."
                                        } else {
                                            "\"${manualPrompt.folderPath}\" was not found directly on shared storage. On Android 11+, select your folder with the System Picker or try an alternate path below."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f)
                                    )
                                }
                                IconButton(onClick = onDismissManualScanPrompt) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = "Dismiss folder scan notice",
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                                    )
                                }
                            }
                            val promptScope = "${manualPrompt.folderPath} ${manualPrompt.appTitle} ${manualPrompt.packageHint.orEmpty()}".lowercase(Locale.ROOT)
                            val myBoyChips = if (("myboy" in promptScope || "my boy" in promptScope || "com.fastemulator.gba" in promptScope) &&
                                "myoldboy" !in promptScope
                            ) {
                                listOf(
                                    "MyBoy/save",
                                    "MyBoy",
                                    "Documents/MyBoy",
                                    "Android/data/com.fastemulator.gba/files"
                                ).filterNot { it.equals(manualPrompt.folderPath.trim('/'), ignoreCase = false) }
                            } else {
                                emptyList()
                            }
                            if (myBoyChips.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "Try alternate My Boy! locations:",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    myBoyChips.forEach { altPath ->
                                        FilterChip(
                                            selected = false,
                                            onClick = {
                                                onLinkAndScanExplorerFolder(
                                                    manualPrompt.appTitle,
                                                    altPath,
                                                    manualPrompt.packageHint ?: "com.fastemulator.gba"
                                                )
                                            },
                                            label = { Text(altPath) },
                                            modifier = Modifier.testTag("manual_prompt_try_path_$altPath")
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            if (manualPrompt.folderNotFound) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            onDismissManualScanPrompt()
                                            pendingSafLink = ExplorerLinkDraft(
                                                manualPrompt.appTitle,
                                                manualPrompt.folderPath,
                                                manualPrompt.packageHint
                                            )
                                            folderPickerLauncher.launch(onBuildInitialTreeUri(manualPrompt.folderPath))
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .testTag("manual_prompt_grant_saf_button")
                                    ) {
                                        Text("Pick Folder (SAF)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                onDismissManualScanPrompt()
                                                explorerLinkDraft = ExplorerLinkDraft(
                                                    appTitle = manualPrompt.appTitle,
                                                    pathHint = manualPrompt.folderPath,
                                                    packageHint = manualPrompt.packageHint
                                                )
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp)
                                                .testTag("manual_prompt_edit_path_button")
                                        ) {
                                            Text("Edit Path", maxLines = 1)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                onDismissManualScanPrompt()
                                                openPreferredExplorerForFiles()
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp)
                                                .testTag("manual_prompt_pick_files_button")
                                        ) {
                                            Text("Pick / .zip", maxLines = 1)
                                        }
                                    }
                                }
                            } else {
                                val preferredExplorerPkg = scannerState.defaultExplorerPackage
                                    .takeIf { it.isNotBlank() && it != LinkedFoldersStore.EXPLORER_SYSTEM_PICKER }
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (preferredExplorerPkg != null) {
                                        Button(
                                            onClick = {
                                                onDismissManualScanPrompt()
                                                val launch = context.packageManager.getLaunchIntentForPackage(preferredExplorerPkg)
                                                val destHint = manualPrompt.packageHint ?: manualPrompt.appTitle
                                                if (ExternalAppHelper.launchRawIntent(context, launch)) {
                                                    onStatusMessage("Path copied! Copy known saves from ${manualPrompt.folderPath} into Documents/Ginx/$destHint, then tap Scan Documents/Ginx.")
                                                } else {
                                                    onStatusMessage("Open ${scannerState.defaultExplorerLabel} and copy saves into Documents/Ginx/$destHint.")
                                                }
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .testTag("manual_prompt_open_explorer_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Open ${scannerState.defaultExplorerLabel}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                onDismissManualScanPrompt()
                                                pendingSafLink = ExplorerLinkDraft(
                                                    manualPrompt.appTitle,
                                                    manualPrompt.folderPath,
                                                    manualPrompt.packageHint
                                                )
                                                folderPickerLauncher.launch(onBuildInitialTreeUri(manualPrompt.folderPath))
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp)
                                                .testTag("manual_prompt_grant_saf_button")
                                        ) {
                                            Text("Grant Access & Scan", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                onDismissManualScanPrompt()
                                                openPreferredExplorerForFiles()
                                            },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("manual_prompt_pick_files_button")
                                        ) {
                                            Text("Pick / .zip", maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (scannerState.isScanning || scannerState.isBatchSyncing || scannerState.syncingFileUri != null) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        val progressMsg = scannerState.syncProgressText
                        if (!progressMsg.isNullOrBlank()) {
                            Text(
                                text = progressMsg,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("sync_progress_text")
                            )
                        }
                    }
                }
            }

            // Linked Folders (including Documents/Ginx Save Hub & discovered subfolders)
            val hubAlreadyInLinkedFolders = scannerState.linkedFolders.any { folder ->
                val rel = if (folder.isSafTree) {
                    Uri.decode(folder.uriString).substringAfterLast(':').replace('\\', '/').trim('/')
                } else {
                    folder.explorerPathHint.replace('\\', '/').trim('/')
                }
                rel.equals(SaveFileScanner.GINX_HUB_REL_PATH, ignoreCase = true)
            }
            val showHubRootInLinked = !hubAlreadyInLinkedFolders && (
                scannerState.ginxHubTreeUri != null ||
                    scannerState.ginxHubFolderEntries.isNotEmpty() ||
                    !scannerState.ginxHubAccessBlocked
                )
            val hubSubfolderEntries = scannerState.ginxHubFolderEntries.filter { entry ->
                scannerState.linkedFolders.none { folder ->
                    val folderRel = if (folder.isSafTree) {
                        Uri.decode(folder.uriString).substringAfterLast(':').replace('\\', '/').trim('/')
                    } else {
                        folder.explorerPathHint.replace('\\', '/').trim('/')
                    }
                    folderRel.equals(entry.relativePath, ignoreCase = true)
                }
            }
            val totalLinkedCount = scannerState.linkedFolders.size +
                (if (showHubRootInLinked) 1 else 0) +
                hubSubfolderEntries.size

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Linked Folders ($totalLinkedCount)",
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(
                        onClick = onRescan,
                        modifier = Modifier.testTag("rescan_folders_button")
                    ) {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rescan")
                    }
                }
            }

            if (totalLinkedCount == 0) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No folders linked yet. Tap \"Link Folder\" to add an app save folder (or select one below) so all files stay grouped under one app in your Vault.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(scannerState.linkedFolders, key = { it.uriString }) { folder ->
                    LinkedFolderRow(
                        folder = folder,
                        isActiveTarget = scannerState.activeImportFolder?.uriString == folder.uriString,
                        isScanning = scannerState.isScanning,
                        onScanNow = { onScanLinkedFolderNow(folder) },
                        onImportForFolder = {
                            onSelectImportTarget(folder)
                            openPreferredExplorerForFiles()
                        },
                        onToggleActive = {
                            onSelectImportTarget(
                                if (scannerState.activeImportFolder?.uriString == folder.uriString) null else folder
                            )
                        },
                        onUnlink = { onUnlinkFolder(folder.uriString) }
                    )
                }

                if (showHubRootInLinked) {
                    item(key = "linked_ginx_hub_root") {
                        GinxHubLinkedFolderRow(
                            title = "Documents/Ginx",
                            subtitle = if (scannerState.ginxHubTreeUri != null) {
                                "Documents/Ginx Save Hub • SAF linked"
                            } else {
                                "Documents/Ginx Save Hub • Active"
                            },
                            isScanning = scannerState.isScanning,
                            onScanNow = onScanGinxHub,
                            onUnlink = if (scannerState.ginxHubTreeUri != null) onUnlinkGinxHub else null,
                            testTag = "linked_ginx_hub_root_row"
                        )
                    }
                }

                items(hubSubfolderEntries, key = { "ginx_hub_${it.relativePath}" }) { entry ->
                    GinxHubLinkedFolderRow(
                        title = entry.displayTitle,
                        subtitle = "${entry.relativePath} • ${entry.fileCount} save file(s)",
                        isScanning = scannerState.isScanning,
                        onScanNow = onScanGinxHub,
                        onUnlink = null,
                        testTag = "linked_ginx_subfolder_${entry.folderName}"
                    )
                }
            }

            // Discovered Save Files grouped by App
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Ready to Sync (${scannerState.discoveredSaves.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (scannerState.discoveredSaves.size >= 2) {
                        FilledTonalButton(
                            onClick = onSyncAll,
                            enabled = !scannerState.isBatchSyncing && scannerState.syncingFileUri == null,
                            modifier = Modifier.testTag("sync_all_button")
                        ) {
                            Icon(
                                Icons.Filled.CloudUpload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Sync All")
                        }
                    }
                }
            }

            if (scannerState.discoveredSaves.isEmpty()) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Picked saves, scanned folders, and extracted .zip folder backups appear here grouped by app.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                groupedSaves.forEach { (appTitle, files) ->
                    val isExpanded = appTitle in expandedGroups
                    item(key = "group_header_$appTitle") {
                        Surface(
                            onClick = {
                                expandedGroups = if (isExpanded) {
                                    expandedGroups - appTitle
                                } else {
                                    expandedGroups + appTitle
                                }
                            },
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("group_header_$appTitle")
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (isExpanded) Icons.Filled.FolderOpen else Icons.Filled.Folder,
                                        contentDescription = if (isExpanded) "Collapse $appTitle" else "Expand $appTitle",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = appTitle,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${files.first().inferredCategory.displayLabel} • ${files.size} file(s) • ${if (isExpanded) "Tap to hide" else "Tap to show files"}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    IconButton(
                                        onClick = { pendingRenameGroup = appTitle to files },
                                        modifier = Modifier.testTag("rename_group_$appTitle")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Edit,
                                            contentDescription = "Change app name for $appTitle",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            expandedGroups = expandedGroups - appTitle
                                            onRemoveSyncGroup(appTitle, files)
                                        },
                                        enabled = !scannerState.isBatchSyncing && scannerState.syncingFileUri == null,
                                        modifier = Modifier.testTag("remove_group_$appTitle")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.DeleteOutline,
                                            contentDescription = "Remove $appTitle from Ready to Sync",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Icon(
                                        imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                        contentDescription = if (isExpanded) "Collapse $appTitle" else "Expand $appTitle",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                if (files.size >= 2) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        FilledTonalButton(
                                            onClick = { onSyncGroup(files) },
                                            enabled = !scannerState.isBatchSyncing && scannerState.syncingFileUri == null,
                                            modifier = Modifier.testTag("sync_group_$appTitle")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.CloudUpload,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Sync Group (${files.size})")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isExpanded) {
                        items(files, key = { it.uriString }) { saveFile ->
                            DiscoveredSaveCard(
                                file = saveFile,
                                isSyncing = scannerState.syncingFileUri == saveFile.uriString ||
                                    scannerState.isBatchSyncing,
                                onUploadClick = { pendingUploadFile = saveFile }
                            )
                        }
                    }
                }
            }

            // Detected Installed Games / Save Path Hints
            item {
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    Text(
                        text = "Detected Games & Known Save Paths",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Installed games and linkable apps appear first. Tap Link to bind a folder, or Hide to move non-game apps to Settings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            items(scannerState.knownGames, key = { it.packageName }) { profile ->
                KnownGameProfileRow(
                    profile = profile,
                    onLinkClick = { handleLinkFolderClick(profile) },
                    onHideClick = if (!profile.hasGameFlag) {
                        { onHideApp(profile) }
                    } else {
                        null
                    }
                )
            }
        }
    }

    val linkDraft = explorerLinkDraft
    if (linkDraft != null) {
        ExplorerLinkFolderDialog(
            explorerLabel = scannerState.defaultExplorerLabel,
            initialDraft = linkDraft,
            installedProfiles = scannerState.knownGames.filter { it.isInstalled },
            onDismiss = { explorerLinkDraft = null },
            onScanNow = { title, path, pkg ->
                explorerLinkDraft = null
                onLinkAndScanExplorerFolder(title, path, pkg)
            },
            onSaveOnly = { title, path, pkg ->
                explorerLinkDraft = null
                onLinkExplorerFolder(title, path, pkg)
            },
            onSaveAndPick = { title, path, pkg ->
                explorerLinkDraft = null
                onLinkExplorerFolder(title, path, pkg)
                val explorerPkg = scannerState.defaultExplorerPackage
                if (explorerPkg.isNotBlank() && explorerPkg != LinkedFoldersStore.EXPLORER_SYSTEM_PICKER) {
                    val app = ExternalAppHelper.findPickAppByPackage(context, explorerPkg)
                    if (app != null) {
                        launchWithPickApp(app, folderHintMessage = true)
                    } else {
                        pendingPickMode = PickMode.FILES
                    }
                } else {
                    pendingPickMode = PickMode.FILES
                }
            },
            onSaveAndOpenExplorer = { title, path, pkg ->
                explorerLinkDraft = null
                if (path.isNotBlank()) {
                    onLinkExplorerFolder(title, path, pkg)
                }
                val explorerPkg = scannerState.defaultExplorerPackage
                val launch = context.packageManager.getLaunchIntentForPackage(explorerPkg)
                if (ExternalAppHelper.launchRawIntent(context, launch)) {
                    onStatusMessage("In ${scannerState.defaultExplorerLabel}, long-press any folder → Properties / Copy path → return here to tap \"USE THIS FOLDER\".")
                } else {
                    onStatusMessage("Open ${scannerState.defaultExplorerLabel} to copy a folder path or share saves into Ginx.")
                }
            },
            onGrantDirectSystemAccess = { path ->
                explorerLinkDraft = null
                pendingSafLink = ExplorerLinkDraft(
                    appTitle = linkDraft.appTitle,
                    pathHint = path,
                    packageHint = linkDraft.packageHint
                )
                folderPickerLauncher.launch(onBuildInitialTreeUri(path))
            }
        )
    }

    val activePickMode = pendingPickMode
    if (activePickMode != null) {
        val pickApps = remember(activePickMode) {
            ExternalAppHelper.discoverPickApps(context)
        }
        AlertDialog(
            onDismissRequest = { pendingPickMode = null },
            title = { Text("Open with") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 400.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = if (activePickMode == PickMode.FOLDER) {
                            "Create an App Folder Link for ZArchiver (or pick a .zip folder / use the System Folder Picker):"
                        } else {
                            "Choose an app to pick save files or a compressed folder (.zip):"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (activePickMode == PickMode.FOLDER) {
                        FilledTonalButton(
                            onClick = {
                                pendingPickMode = null
                                explorerLinkDraft = ExplorerLinkDraft()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("create_explorer_folder_link_button")
                        ) {
                            Icon(Icons.Filled.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Link App Folder / .zip (ZArchiver)")
                        }
                    }

                    if (pickApps.isNotEmpty()) {
                        Text(
                            text = "Installed Apps (${pickApps.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        pickApps.forEach { app ->
                            ExternalPickAppRow(
                                app = app,
                                onClick = {
                                    pendingPickMode = null
                                    launchWithPickApp(app, folderHintMessage = activePickMode == PickMode.FOLDER)
                                }
                            )
                        }
                    }

                    Text(
                        text = "Built-in Android Picker",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (activePickMode == PickMode.FOLDER) {
                        OutlinedButton(
                            onClick = {
                                pendingPickMode = null
                                folderPickerLauncher.launch(null)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("link_system_folder_button")
                        ) {
                            Icon(Icons.Filled.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("System Folder Picker (\"Use this folder\")")
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            pendingPickMode = null
                            systemFilesPickerLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("pick_system_files_button")
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("System File Picker")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingPickMode = null }) {
                    Text("Cancel")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingPickMode = null
                        onOpenSettings()
                    },
                    modifier = Modifier.testTag("pick_dialog_open_settings")
                ) {
                    Text("Set Default")
                }
            }
        )
    }

    val renameTarget = pendingRenameGroup
    if (renameTarget != null) {
        val (currentTitle, groupFiles) = renameTarget
        var newAppTitle by remember(currentTitle) { mutableStateOf(currentTitle) }
        var selectedCategory by remember(currentTitle, groupFiles) {
            mutableStateOf(
                groupFiles.firstOrNull()?.inferredCategory?.takeIf { it in GameCategory.VAULT_FILTERS }
            )
        }
        AlertDialog(
            onDismissRequest = { pendingRenameGroup = null },
            title = { Text("Assign App Name & Category") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Keep all ${groupFiles.size} file(s) unified under one App in your Vault:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = newAppTitle,
                        onValueChange = { if (it.length <= 100) newAppTitle = it },
                        label = { Text("App / Game Name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("rename_group_input")
                    )
                    Text(
                        text = "Category",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GameCategory.VAULT_FILTERS.forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                                label = { Text(cat.displayLabel) },
                                modifier = Modifier.testTag("rename_group_cat_${cat.name.lowercase()}")
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cleaned = newAppTitle.trim()
                        pendingRenameGroup = null
                        if (cleaned.isNotBlank()) {
                            onReassignSavesApp(
                                groupFiles.map { it.uriString },
                                cleaned,
                                null,
                                selectedCategory
                            )
                        }
                    },
                    modifier = Modifier.testTag("confirm_rename_group_button")
                ) {
                    Text("Apply")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRenameGroup = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    val fileToUpload = pendingUploadFile
    if (fileToUpload != null) {
        UploadSaveDialog(
            file = fileToUpload,
            onDismiss = { pendingUploadFile = null },
            onConfirm = { gameTitle, note, chosenCategory ->
                pendingUploadFile = null
                onUploadSave(fileToUpload, gameTitle, note, chosenCategory)
            }
        )
    }
}

@Composable
private fun ExplorerLinkFolderDialog(
    explorerLabel: String,
    initialDraft: ExplorerLinkDraft,
    installedProfiles: List<KnownGameProfile>,
    onDismiss: () -> Unit,
    onScanNow: (title: String, path: String, pkg: String?) -> Unit,
    onSaveOnly: (title: String, path: String, pkg: String?) -> Unit,
    onSaveAndPick: (title: String, path: String, pkg: String?) -> Unit,
    onSaveAndOpenExplorer: (title: String, path: String, pkg: String?) -> Unit,
    onGrantDirectSystemAccess: (path: String) -> Unit
) {
    var appTitle by remember(initialDraft) { mutableStateOf(initialDraft.appTitle) }
    var pathHint by remember(initialDraft) { mutableStateOf(initialDraft.pathHint) }
    var packageHint by remember(initialDraft) { mutableStateOf(initialDraft.packageHint) }

    val cleanManualPath = pathHint.trim().replace('\\', '/').trim('/')
    val resolvedTitle = remember(appTitle, cleanManualPath) {
        if (appTitle.trim().isNotBlank()) {
            appTitle.trim()
        } else {
            val generic = setOf("files", "saves", "save", "savedata", "data", "backup", "backups")
            val segments = cleanManualPath.split('/').filter { it.isNotBlank() }
            segments.lastOrNull { it.lowercase(Locale.ROOT) !in generic }
                ?: segments.lastOrNull()
                ?: "App Saves"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Link Folder with $explorerLabel") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Enter a folder path manually and tap Scan Now to pull app & save data, or open $explorerLabel to copy a folder path:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (installedProfiles.isNotEmpty()) {
                    Text(
                        text = "Quick Select Installed App",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        installedProfiles.take(8).forEach { profile ->
                            FilterChip(
                                selected = appTitle.equals(profile.title, ignoreCase = true),
                                onClick = {
                                    appTitle = profile.title
                                    pathHint = profile.expectedSavePathHint
                                    packageHint = profile.packageName
                                },
                                label = { Text(profile.title) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = appTitle,
                    onValueChange = { appTitle = it.take(100) },
                    label = { Text("App / Folder Name") },
                    placeholder = { Text("e.g., Stardew Valley or com.mygame") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("explorer_link_app_input")
                )

                OutlinedTextField(
                    value = pathHint,
                    onValueChange = { pathHint = it.take(240) },
                    label = { Text("Folder Path (for auto-scan & restore)") },
                    placeholder = { Text("Android/data/com.example.app/files") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("explorer_link_path_input")
                )

                if (cleanManualPath.isNotBlank()) {
                    Button(
                        onClick = { onScanNow(resolvedTitle, pathHint.trim(), packageHint) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("explorer_link_scan_now_button")
                    ) {
                        Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Scan Now")
                    }

                    FilledTonalButton(
                        onClick = { onGrantDirectSystemAccess(cleanManualPath) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("explorer_link_direct_saf_button")
                    ) {
                        Icon(Icons.Filled.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Try Direct \"Use This Folder\" at Path")
                    }
                }

                OutlinedButton(
                    onClick = { onSaveAndOpenExplorer(resolvedTitle, pathHint, packageHint) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("explorer_link_open_app_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Open $explorerLabel to Copy Folder Path")
                }

                OutlinedButton(
                    onClick = { onSaveAndPick(resolvedTitle, pathHint, packageHint) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("explorer_link_pick_zip_button")
                ) {
                    Icon(Icons.Filled.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Pick Files / Folder .zip")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSaveOnly(resolvedTitle, pathHint, packageHint) },
                modifier = Modifier.testTag("explorer_link_save_only_button")
            ) {
                Text("Save Link")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun LinkedFolderRow(
    folder: LinkedFolder,
    isActiveTarget: Boolean,
    isScanning: Boolean,
    onScanNow: () -> Unit,
    onImportForFolder: () -> Unit,
    onToggleActive: () -> Unit,
    onUnlink: () -> Unit
) {
    val canScan = folder.isSafTree || folder.explorerPathHint.isNotBlank()
    Surface(
        onClick = { if (!folder.isSafTree) onToggleActive() },
        color = if (isActiveTarget) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (folder.isSafTree) Icons.Filled.Folder else Icons.Filled.FolderZip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = folder.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val subtitle = if (folder.isSafTree) {
                        "Persisted SAF folder"
                    } else {
                        val path = folder.explorerPathHint.ifBlank { "Explorer folder target" }
                        if (isActiveTarget) "Active target • $path" else path
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onUnlink,
                    modifier = Modifier.testTag("unlink_folder_${folder.displayName}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Unlink ${folder.displayName}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (canScan || !folder.isSafTree) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canScan) {
                        FilledTonalButton(
                            onClick = onScanNow,
                            enabled = !isScanning,
                            modifier = Modifier.testTag("scan_folder_now_${folder.displayName}")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Search,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Scan Now")
                        }
                    }
                    if (!folder.isSafTree) {
                        OutlinedButton(
                            onClick = onImportForFolder,
                            modifier = Modifier.testTag("import_for_folder_${folder.displayName}")
                        ) {
                            Text("Import / .zip")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GinxHubLinkedFolderRow(
    title: String,
    subtitle: String,
    isScanning: Boolean,
    onScanNow: () -> Unit,
    onUnlink: (() -> Unit)?,
    testTag: String
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (onUnlink != null) {
                    IconButton(
                        onClick = onUnlink,
                        modifier = Modifier.testTag("${testTag}_unlink")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Unlink $title",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = onScanNow,
                    enabled = !isScanning,
                    modifier = Modifier.testTag("${testTag}_scan_now")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Scan Now")
                }
            }
        }
    }
}

@Composable
private fun DiscoveredSaveCard(
    file: DiscoveredSaveFile,
    isSyncing: Boolean,
    onUploadClick: () -> Unit
) {
    val modifiedText = remember(file.lastModifiedMs) {
        if (file.lastModifiedMs > 0L) {
            SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(file.lastModifiedMs))
        } else {
            "Local file"
        }
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.small
            ) {
                Text(
                    text = ".${file.extension.ifBlank { "dat" }}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${file.relativePath} • ${SaveFileScanner.formatByteSize(file.sizeBytes)} • $modifiedText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            FilledTonalButton(
                onClick = onUploadClick,
                enabled = !isSyncing,
                modifier = Modifier.testTag("upload_save_${file.fileName}")
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        Icons.Filled.CloudUpload,
                        contentDescription = "Sync ${file.fileName}",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Sync")
                }
            }
        }
    }
}

@Composable
private fun KnownGameProfileRow(
    profile: KnownGameProfile,
    onLinkClick: () -> Unit,
    onHideClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val appIconBitmap = remember(profile.packageName, profile.isInstalled) {
        if (!profile.isInstalled) {
            null
        } else {
            runCatching {
                context.packageManager.getApplicationIcon(profile.packageName)
                    .toBitmap(width = 96, height = 96)
                    .asImageBitmap()
            }.getOrNull()
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (appIconBitmap != null) {
                Image(
                    bitmap = appIconBitmap,
                    contentDescription = "${profile.title} icon",
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            } else {
                Icon(
                    imageVector = if (profile.isKnownProfile || profile.hasGameFlag) {
                        Icons.Filled.SportsEsports
                    } else {
                        Icons.Filled.Apps
                    },
                    contentDescription = null,
                    tint = if (profile.isInstalled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(26.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = profile.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (profile.isInstalled) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = "INSTALLED",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (profile.hasGameFlag) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = "GAME",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = "Path: ${profile.expectedSavePathHint}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onHideClick != null) {
                    TextButton(
                        onClick = onHideClick,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("hide_app_${profile.packageName}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VisibilityOff,
                            contentDescription = "Hide ${profile.title}",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Hide", maxLines = 1)
                    }
                }
                OutlinedButton(
                    onClick = onLinkClick,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("link_app_${profile.packageName}")
                ) {
                    Text("Link", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun UploadSaveDialog(
    file: DiscoveredSaveFile,
    onDismiss: () -> Unit,
    onConfirm: (gameTitle: String, note: String?, category: GameCategory) -> Unit
) {
    var gameTitle by remember(file) { mutableStateOf(file.inferredGameTitle) }
    var syncNote by remember(file) { mutableStateOf("") }
    var selectedCategory by remember(file) { mutableStateOf(file.inferredCategory) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sync Save to Cloud") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "${file.fileName} (${SaveFileScanner.formatByteSize(file.sizeBytes)}) will be GZIP-compressed, SHA-256 verified, and synced to your private Firestore vault.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = gameTitle,
                    onValueChange = { if (it.length <= 100) gameTitle = it },
                    label = { Text("Game / App Title") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("upload_game_title_input")
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Category",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GameCategory.VAULT_FILTERS.forEach { cat ->
                            FilterChip(
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                                label = { Text(cat.displayLabel) },
                                modifier = Modifier.testTag("upload_cat_${cat.name.lowercase()}")
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = syncNote,
                    onValueChange = { if (it.length <= 200) syncNote = it },
                    label = { Text("Snapshot Note (optional)") },
                    placeholder = { Text("e.g., Chapter 4 boss checkpoint") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("upload_sync_note_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(
                        gameTitle.ifBlank { file.inferredGameTitle },
                        syncNote,
                        selectedCategory
                    )
                },
                modifier = Modifier.testTag("confirm_upload_button")
            ) {
                Text("Upload Snapshot")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun ExternalPickAppRow(
    app: ExternalPickApp,
    onClick: () -> Unit
) {
    val iconBitmap = remember(app.packageName) {
        runCatching { app.icon?.toBitmap(width = 96, height = 96)?.asImageBitmap() }.getOrNull()
    }
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pick_app_${app.packageName}")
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
                    text = if (app.getContentComponent != null) {
                        "Pick files or .zip folder with ${app.label}"
                    } else {
                        "Open ${app.label} & share saves / .zip to Ginx"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

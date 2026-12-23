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
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.example.R
import com.example.data.local.ExternalAppHelper
import com.example.data.local.LinkedFoldersStore
import com.example.data.local.SaveFileScanner
import com.example.data.model.CloudGame
import com.example.data.model.GameCategory
import com.example.data.remote.VaultRepository
import com.google.firebase.Timestamp
import java.text.SimpleDateFormat
import java.util.Locale

@Composable
fun VaultScreen(
    gamesState: UiState<List<CloudGame>>,
    searchQuery: String,
    selectedCategory: GameCategory?,
    isRestoringAll: Boolean = false,
    defaultExplorerPackage: String = LinkedFoldersStore.EXPLORER_ASK,
    defaultExplorerLabel: String = "Ask Every Time",
    onSearchQueryChange: (String) -> Unit,
    onCategorySelected: (GameCategory?) -> Unit,
    onGameClick: (CloudGame) -> Unit,
    onRestoreAllData: (List<CloudGame>, onComplete: (RestoreAllSummary) -> Unit) -> Unit = { _, _ -> },
    onBuildInitialTreeUri: (String?) -> Uri? = { null },
    onLinkFolderAndRetry: (Uri, List<CloudGame>, onComplete: (RestoreAllSummary) -> Unit) -> Unit = { _, _, _ -> },
    onOpenScanner: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var restoreAllSummary by remember { mutableStateOf<RestoreAllSummary?>(null) }
    var lastRestoredGames by remember { mutableStateOf<List<CloudGame>>(emptyList()) }
    val targetFolderGrantLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                context.contentResolver.takePersistableUriPermission(treeUri, flags)
            } catch (_: SecurityException) {
            }
            if (lastRestoredGames.isNotEmpty()) {
                onLinkFolderAndRetry(treeUri, lastRestoredGames) { summary ->
                    restoreAllSummary = summary
                }
            }
        }
    }
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        when (gamesState) {
            is UiState.Loading -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Syncing cloud vault...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            is UiState.Error -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        modifier = Modifier.widthIn(max = 500.dp)
                    ) {
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                text = "Unable to sync vault",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = gamesState.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }

            is UiState.Success -> {
                val allGames = gamesState.data
                val filteredGames = remember(allGames, searchQuery, selectedCategory) {
                    allGames.filter { game ->
                        val matchesCategory = selectedCategory == null ||
                            game.resolvedCategory() == selectedCategory
                        val matchesQuery = searchQuery.isBlank() ||
                            game.gameTitle.contains(searchQuery, ignoreCase = true) ||
                            game.folderLabel.contains(searchQuery, ignoreCase = true) ||
                            (game.packageHint?.contains(searchQuery, ignoreCase = true) == true)
                        matchesCategory && matchesQuery
                    }
                }

                val totalSaves = remember(allGames) { allGames.sumOf { it.saveCount } }
                val totalBytes = remember(allGames) { allGames.sumOf { it.totalBytes } }

                LazyColumn(
                    modifier = Modifier
                        .widthIn(max = 840.dp)
                        .fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    item {
                        VaultSummaryBanner(
                            gameCount = allGames.size,
                            saveCount = totalSaves,
                            totalBytes = totalBytes,
                            deviceName = VaultRepository.currentDeviceName()
                        )
                    }

                    if (allGames.isNotEmpty()) {
                        item {
                            FilledTonalButton(
                                onClick = {
                                    lastRestoredGames = allGames
                                    onRestoreAllData(allGames) { summary ->
                                        restoreAllSummary = summary
                                    }
                                },
                                enabled = !isRestoringAll,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp)
                                    .testTag("vault_restore_all_button")
                            ) {
                                if (isRestoringAll) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Restoring All Vault Data...")
                                } else {
                                    Icon(
                                        Icons.Filled.DownloadForOffline,
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Restore All Data (Auto-Place & Overwrite)")
                                }
                            }
                        }

                        item {
                            var allowPointerFocus by remember { mutableStateOf(false) }
                            var isSearchFocused by remember { mutableStateOf(false) }
                            val searchFocusRequester = remember { FocusRequester() }
                            val focusManager = LocalFocusManager.current

                            LaunchedEffect(allowPointerFocus, isSearchFocused) {
                                if (allowPointerFocus && !isSearchFocused) {
                                    delay(300)
                                    if (!isSearchFocused) {
                                        allowPointerFocus = false
                                    }
                                }
                            }

                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = onSearchQueryChange,
                                placeholder = { Text("Search games, folders, or packages...") },
                                leadingIcon = {
                                    Icon(Icons.Filled.Search, contentDescription = "Search")
                                },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { onSearchQueryChange("") }) {
                                            Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                                        }
                                    }
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(
                                    onSearch = {
                                        allowPointerFocus = false
                                        focusManager.clearFocus()
                                    }
                                ),
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(searchFocusRequester)
                                    .focusProperties { canFocus = allowPointerFocus }
                                    .onFocusChanged { focusState ->
                                        isSearchFocused = focusState.hasFocus
                                        if (!focusState.hasFocus) {
                                            allowPointerFocus = false
                                        }
                                    }
                                    .pointerInput(Unit) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(
                                                requireUnconsumed = false,
                                                pass = PointerEventPass.Initial
                                            )
                                            if (down.type == PointerType.Touch ||
                                                down.type == PointerType.Mouse ||
                                                down.type == PointerType.Stylus
                                            ) {
                                                allowPointerFocus = true
                                            }
                                        }
                                    }
                                    .onPreviewKeyEvent { keyEvent ->
                                        if (keyEvent.type == KeyEventType.KeyDown) {
                                            when (keyEvent.key) {
                                                Key.DirectionDown -> {
                                                    allowPointerFocus = false
                                                    focusManager.moveFocus(FocusDirection.Down)
                                                    true
                                                }
                                                Key.DirectionUp -> {
                                                    allowPointerFocus = false
                                                    focusManager.moveFocus(FocusDirection.Up)
                                                    true
                                                }
                                                Key.ButtonB, Key.Escape -> {
                                                    allowPointerFocus = false
                                                    focusManager.clearFocus()
                                                    true
                                                }
                                                else -> false
                                            }
                                        } else {
                                            false
                                        }
                                    }
                                    .testTag("vault_search_input")
                            )
                        }

                        item {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                item {
                                    FilterChip(
                                        selected = selectedCategory == null,
                                        onClick = { onCategorySelected(null) },
                                        label = { Text("All (${allGames.size})") },
                                        modifier = Modifier.testTag("filter_all")
                                    )
                                }
                                items(GameCategory.VAULT_FILTERS) { category ->
                                    FilterChip(
                                        selected = selectedCategory == category,
                                        onClick = {
                                            onCategorySelected(
                                                if (selectedCategory == category) null else category
                                            )
                                        },
                                        label = { Text(category.displayLabel) },
                                        modifier = Modifier.testTag("filter_${category.name.lowercase()}")
                                    )
                                }
                            }
                        }
                    }

                    if (allGames.isEmpty()) {
                        item {
                            EmptyVaultCard(onOpenScanner = onOpenScanner)
                        }
                    } else if (filteredGames.isEmpty()) {
                        item {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                shape = MaterialTheme.shapes.large,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "No matching games in your vault",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "Try clearing your search or category filter.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        items(filteredGames, key = { it.id }) { game ->
                            CloudGameCard(
                                game = game,
                                onClick = { onGameClick(game) }
                            )
                        }
                    }
                }
            }
        }
    }

    val summary = restoreAllSummary
    if (summary != null) {
        RestoreAllSummaryDialog(
            summary = summary,
            defaultExplorerPackage = defaultExplorerPackage,
            defaultExplorerLabel = defaultExplorerLabel,
            onGrantTargetFolder = summary.primaryDestinationHint?.let { hint ->
                {
                    restoreAllSummary = null
                    targetFolderGrantLauncher.launch(onBuildInitialTreeUri(hint))
                }
            },
            onDismiss = { restoreAllSummary = null }
        )
    }
}

@Composable
internal fun RestoreAllSummaryDialog(
    summary: RestoreAllSummary,
    defaultExplorerPackage: String,
    defaultExplorerLabel: String,
    onGrantTargetFolder: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val stagedRoot = summary.extractedRootPath
    val explorerPkg = defaultExplorerPackage
        .takeIf { it.isNotBlank() && it != LinkedFoldersStore.EXPLORER_SYSTEM_PICKER }
        ?: "ru.zdevs.zarchiver"
    val launchIntent = context.packageManager.getLaunchIntentForPackage(explorerPkg)
    val explorerDisplay = if (defaultExplorerPackage.isNotBlank() &&
        defaultExplorerPackage != LinkedFoldersStore.EXPLORER_SYSTEM_PICKER
    ) {
        defaultExplorerLabel
    } else {
        "File Explorer"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore All Data") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (summary.directPlacedFiles > 0) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Auto-Extracted Directly (${summary.directPlacedFiles} file(s))",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Placed files for: ${summary.directMatchedApps.joinToString(", ")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }

                if (stagedRoot != null && summary.extractedApps.isNotEmpty()) {
                    val isGinxHub = stagedRoot.startsWith(SaveFileScanner.GINX_HUB_REL_PATH, ignoreCase = true)
                    val hasAndroidDataDest = summary.extractedApps.any { (_, dest) ->
                        dest.startsWith("Android/data", ignoreCase = true) ||
                            dest.startsWith("Android/obb", ignoreCase = true)
                    }
                    val isAndroid14Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    val hasUnlinkedRestore = summary.extractedApps.any { (_, dest) ->
                        dest.equals("${SaveFileScanner.GINX_HUB_REL_PATH}/Restored", ignoreCase = true)
                    }
                    Text(
                        text = when {
                            hasUnlinkedRestore ->
                                "${summary.extractedToFoldersFiles} file(s) were staged for manual placement because the game's save path is not linked in Find Saves. Open $explorerDisplay and move them from $stagedRoot into Documents/Ginx/Restored."
                            isGinxHub && hasAndroidDataDest && isAndroid14Plus ->
                                "${summary.extractedToFoldersFiles} file(s) were restored to $stagedRoot inside their original Android/data layout. On Android 14+ non-rooted devices, the OS blocks third-party apps from writing directly into Android/data (even after copying saves to Documents/Ginx), so open $explorerDisplay to move them into Internal Storage (or tap Grant Direct Folder Access for non-Android/data emulator folders)."
                            isGinxHub ->
                                "${summary.extractedToFoldersFiles} file(s) were restored to $stagedRoot inside their original folder layout. Open $explorerDisplay to copy them into Internal Storage, or tap Grant Direct Folder Access to write directly next time:"
                            else ->
                                "${summary.extractedToFoldersFiles} file(s) are already extracted into their exact folder paths (no .zip to unpack). Open $explorerDisplay to move/overwrite into Internal Storage, or grant direct folder access:"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stagedRoot,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                    summary.extractedApps.forEach { (appName, destFolder) ->
                        Text(
                            text = "• $appName → $destFolder",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (onGrantTargetFolder != null) {
                        androidx.compose.material3.OutlinedButton(
                            onClick = onGrantTargetFolder,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("grant_target_folder_button")
                        ) {
                            Icon(
                                Icons.Filled.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Grant Direct Folder Access")
                        }
                    }
                }

                if (summary.failedCount > 0) {
                    Text(
                        text = "${summary.failedCount} item(s) could not be restored.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            if (stagedRoot != null && launchIntent != null) {
                Button(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Extracted restore folder", stagedRoot))
                        onDismiss()
                        ExternalAppHelper.launchRawIntent(context, launchIntent)
                    },
                    modifier = Modifier.testTag("vault_open_explorer_bundle_button")
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open $explorerDisplay")
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text("Done")
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (stagedRoot != null) {
                    TextButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Extracted restore folder", stagedRoot))
                        }
                    ) {
                        Text("Copy Path")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
            }
        }
    )
}

@Composable
private fun VaultSummaryBanner(
    gameCount: Int,
    saveCount: Long,
    totalBytes: Long,
    deviceName: String
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_vault_hero),
            contentDescription = "Cloud Vault overview",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxWidth()
                .height(168.dp)
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                            MaterialTheme.colorScheme.background.copy(alpha = 0.72f)
                        )
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudDone,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "CLOUD VAULT ACTIVE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Smartphone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = deviceName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatMetric(label = "Games", value = gameCount.toString())
                StatMetric(label = "Snapshots", value = saveCount.toString())
                StatMetric(label = "Backed Up", value = SaveFileScanner.formatByteSize(totalBytes))
            }
        }
    }
}

@Composable
private fun StatMetric(label: String, value: String) {
    Column {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EmptyVaultCard(onOpenScanner: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.large,
        tonalElevation = 2.dp,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("empty_vault_card")
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_empty_vault),
                contentDescription = "No synced save files yet",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(MaterialTheme.shapes.medium)
            )
            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = "Your Cloud Vault is Ready",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Link an emulator or game save folder on your device, or pick save files directly to upload verified snapshots across all your devices.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(20.dp))
            Button(
                onClick = onOpenScanner,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("empty_open_scanner_button")
            ) {
                Icon(Icons.Filled.FolderOpen, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Find Game Save Files")
            }
        }
    }
}

@Composable
private fun CloudGameCard(
    game: CloudGame,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cloud_game_card_${game.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.size(50.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.SportsEsports,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(26.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = game.gameTitle,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = game.resolvedCategory().displayLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }

                val origin = game.packageHint?.takeIf { it.isNotBlank() }
                    ?: game.folderLabel.takeIf {
                        it.isNotBlank() &&
                            !it.equals(game.gameTitle, ignoreCase = true) &&
                            !it.equals("Imported Save", ignoreCase = true)
                    }
                if (!origin.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = origin,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                val syncedWhen = formatFirestoreTimestamp(game.lastSyncedAt ?: game.updatedAt)
                Text(
                    text = "${game.saveCount} save(s) • ${SaveFileScanner.formatByteSize(game.totalBytes)} • $syncedWhen",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "Open ${game.gameTitle}",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

fun formatFirestoreTimestamp(timestamp: Timestamp?): String {
    if (timestamp == null) return "Just now"
    val formatter = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
    return formatter.format(timestamp.toDate())
}

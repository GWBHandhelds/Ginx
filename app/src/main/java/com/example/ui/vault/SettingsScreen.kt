package com.example.ui.vault

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.example.data.local.ExternalAppHelper
import com.example.data.local.ExternalExplorerApp
import com.example.data.local.LinkedFoldersStore
import com.example.data.model.HiddenAppEntry
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsScreen(
    selectedExplorerPackage: String,
    selectedExplorerLabel: String,
    ginxHubTreeUri: String? = null,
    ginxHubRestoreMode: String = LinkedFoldersStore.RESTORE_MODE_SMART_FALLBACK,
    isDriveConnected: Boolean = false,
    hiddenApps: List<HiddenAppEntry> = emptyList(),
    onSelectExplorer: (packageName: String, label: String) -> Unit,
    onGinxHubFolderLinked: (Uri) -> Unit = {},
    onBuildGinxHubUri: () -> Uri? = { null },
    onSetGinxHubRestoreMode: (String) -> Unit = {},
    onConnectGoogleDrive: () -> Unit = {},
    onUnhideApp: (packageName: String) -> Unit = {},
    onUnhideAllApps: () -> Unit = {},
    onOpenUsageGuide: () -> Unit = {},
    autoSyncEnabled: Boolean = false,
    autoSyncStatus: String = "Off",
    autoSyncLastSuccessMs: Long = 0L,
    onAutoSyncChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var hiddenAppsExpanded by rememberSaveable { mutableStateOf(false) }
    val installedExplorers = remember(refreshTrigger) {
        ExternalAppHelper.discoverInstalledFileManagers(context)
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
                }
            }
            onGinxHubFolderLinked(uri)
        }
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isDriveConnected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                    ),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (isDriveConnected) {
                                    Icons.Filled.CloudDone
                                } else {
                                    Icons.Filled.CloudQueue
                                },
                                contentDescription = null,
                                tint = if (isDriveConnected) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isDriveConnected) {
                                        "Google Drive Storage Connected"
                                    } else {
                                        "Google Drive Storage Not Connected"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (isDriveConnected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                Text(
                                    text = "Compressed save files are stored in your personal Google Drive App Data folder, keeping Firestore strictly as a lightweight metadata index.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isDriveConnected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                        if (!isDriveConnected) {
                            Spacer(modifier = Modifier.height(12.dp))
                            FilledTonalButton(
                                onClick = onConnectGoogleDrive,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_connect_drive_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CloudDone,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Connect Google Drive")
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Auto Sync", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Automatically upload saves when they change on this device. Auto Sync may take up to a minute to sync successfully; check the status in Ginx's notification. Devices with restricted folder access (such as Android/data) must enable Shizuku Storage Access for full Auto Sync compatibility. Keep Ginx open in the background to use this feature. Auto Sync never downloads or restores saves.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = autoSyncEnabled,
                                onCheckedChange = onAutoSyncChanged,
                                modifier = Modifier.testTag("settings_auto_sync_switch")
                            )
                        }
                        if (autoSyncEnabled) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = autoSyncStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = if (autoSyncLastSuccessMs > 0L) {
                                    "Last successful check: " + DateFormat.getDateTimeInstance().format(Date(autoSyncLastSuccessMs))
                                } else {
                                    "Last successful check: Not yet"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                "Checks when linked save changes are detected.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "How to Use Ginx",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Setup guide for Android 13 & below and Android 14+ devices.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onOpenUsageGuide,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_open_usage_guide_button")
                        ) {
                            Text("View")
                        }
                    }
                }
            }

            item {
                ShizukuAccessCard()
            }

            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Default File Explorer",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Choose which app Ginx forces when importing save files or restoring saves back to your device.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "ACTIVE EXPLORER MODE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = selectedExplorerLabel,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = when (selectedExplorerPackage) {
                                LinkedFoldersStore.EXPLORER_ASK ->
                                    "Tapping Restore, Link Folder, or Pick Files opens an in-app app selector so you can pick any explorer."
                                LinkedFoldersStore.EXPLORER_SYSTEM_PICKER ->
                                    "Uses Android's built-in file and folder picker directly (ideal when Android/data is accessible)."
                                else ->
                                    "Tapping Restore, Link Folder, or Pick Files will bypass Android's built-in explorer and launch $selectedExplorerLabel ($selectedExplorerPackage) directly."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.9f)
                        )
                    }
                }
            }

            item {
                Text(
                    text = "Documents/Ginx Save Hub",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = if (ginxHubTreeUri != null) {
                                "Documents/Ginx Linked (Full Scan & Overwrite)"
                            } else {
                                "Documents/Ginx Created (Tap to Grant Full Scan Access)"
                            },
                            style = MaterialTheme.typography.titleSmall
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Grant access once to Documents/Ginx so Ginx can automatically scan any game folder you copy inside.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        FilledTonalButton(
                            onClick = { ginxHubPickerLauncher.launch(onBuildGinxHubUri()) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_link_ginx_hub_button")
                        ) {
                            Icon(Icons.Filled.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                if (ginxHubTreeUri != null) "Re-link Documents/Ginx Folder"
                                else "Grant Documents/Ginx Access"
                            )
                        }
                    }
                }
            }

            item {
                ExplorerModeOptionCard(
                    title = "Smart Auto-Restore (Original + Documents/Ginx)",
                    subtitle = "Restores to original app folders when allowed, or places ready-to-move saves in Documents/Ginx/Restored.",
                    icon = Icons.Filled.FolderOpen,
                    selected = ginxHubRestoreMode == LinkedFoldersStore.RESTORE_MODE_SMART_FALLBACK,
                    onClick = {
                        onSetGinxHubRestoreMode(LinkedFoldersStore.RESTORE_MODE_SMART_FALLBACK)
                    },
                    testTag = "restore_mode_fallback"
                )
            }

            item {
                ExplorerModeOptionCard(
                    title = "Always Restore to Documents/Ginx",
                    subtitle = "Uses Documents/Ginx/<App> as your sole save & restore folder across devices.",
                    icon = Icons.Filled.Folder,
                    selected = ginxHubRestoreMode == LinkedFoldersStore.RESTORE_MODE_HUB_ONLY,
                    onClick = {
                        onSetGinxHubRestoreMode(LinkedFoldersStore.RESTORE_MODE_HUB_ONLY)
                    },
                    testTag = "restore_mode_always"
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Select Explorer App",
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(
                        onClick = { refreshTrigger++ },
                        modifier = Modifier.testTag("refresh_explorers_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Refresh")
                    }
                }
            }

            item {
                ExplorerModeOptionCard(
                    title = "Ask Every Time (\"Open with\")",
                    subtitle = "Show an in-app list of installed file managers each time you pick or restore saves",
                    icon = Icons.Filled.TouchApp,
                    selected = selectedExplorerPackage == LinkedFoldersStore.EXPLORER_ASK,
                    onClick = {
                        onSelectExplorer(LinkedFoldersStore.EXPLORER_ASK, "Ask Every Time")
                    },
                    testTag = "explorer_option_ask"
                )
            }

            item {
                ExplorerModeOptionCard(
                    title = "System File Picker (DocumentsUI)",
                    subtitle = "Use Android's built-in picker directly for folder auto-scanning on unblocked devices",
                    icon = Icons.Filled.FolderOpen,
                    selected = selectedExplorerPackage == LinkedFoldersStore.EXPLORER_SYSTEM_PICKER,
                    onClick = {
                        onSelectExplorer(LinkedFoldersStore.EXPLORER_SYSTEM_PICKER, "System File Picker")
                    },
                    testTag = "explorer_option_system"
                )
            }

            if (installedExplorers.isEmpty()) {
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No third-party file manager apps detected yet. Install an app such as ZArchiver, Solid Explorer, or Material Files and tap Refresh.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                item {
                    Text(
                        text = "Installed File Managers (${installedExplorers.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                items(installedExplorers, key = { it.packageName }) { app ->
                    InstalledExplorerOptionCard(
                        app = app,
                        selected = selectedExplorerPackage == app.packageName,
                        onClick = {
                            onSelectExplorer(app.packageName, app.label)
                        }
                    )
                }
            }

            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "When Android restricts direct writes to Android/data, Ginx downloads and verifies your saves and places them cleanly in Documents/Ginx/Restored (or inside Documents/Ginx/<App> in Hub-Only mode) so any explorer can copy or use them immediately.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item {
                HiddenAppsDropdownSection(
                    hiddenApps = hiddenApps,
                    expanded = hiddenAppsExpanded,
                    onToggleExpanded = { hiddenAppsExpanded = !hiddenAppsExpanded },
                    onUnhideApp = onUnhideApp,
                    onUnhideAllApps = onUnhideAllApps
                )
            }
        }
    }
}

@Composable
private fun ExplorerModeOptionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.primary
                },
                modifier = Modifier.size(28.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            RadioButton(
                selected = selected,
                onClick = onClick
            )
        }
    }
}

@Composable
private fun InstalledExplorerOptionCard(
    app: ExternalExplorerApp,
    selected: Boolean,
    onClick: () -> Unit
) {
    val iconBitmap = remember(app.packageName) {
        runCatching { app.icon?.toBitmap(width = 96, height = 96)?.asImageBitmap() }.getOrNull()
    }

    Surface(
        onClick = onClick,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("explorer_option_${app.packageName}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (iconBitmap != null) {
                Image(
                    bitmap = iconBitmap,
                    contentDescription = "${app.label} icon",
                    modifier = Modifier.size(34.dp)
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(30.dp)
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
                    text = if (app.isDedicatedFileManager) {
                        "File Manager • ${app.packageName}"
                    } else {
                        app.packageName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            RadioButton(
                selected = selected,
                onClick = onClick
            )
        }
    }
}

@Composable
private fun HiddenAppsDropdownSection(
    hiddenApps: List<HiddenAppEntry>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onUnhideApp: (packageName: String) -> Unit,
    onUnhideAllApps: () -> Unit
) {
    val context = LocalContext.current

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Hidden Apps",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 8.dp)
        )
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 56.dp)
                        .clickable(onClick = onToggleExpanded)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("settings_hidden_apps_dropdown"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.VisibilityOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Hidden Apps",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = if (hiddenApps.isEmpty()) {
                                "No apps hidden from Detected Games & Known Save Paths"
                            } else {
                                "${hiddenApps.size} app(s) hidden • Tap to ${if (expanded) "collapse" else "manage"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (hiddenApps.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small
                        ) {
                            Text(
                                text = hiddenApps.size.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = if (expanded) "Collapse Hidden Apps" else "Expand Hidden Apps",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                AnimatedVisibility(visible = expanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HorizontalDivider()
                        if (hiddenApps.isEmpty()) {
                            Text(
                                text = "Apps without Android's game flag that you hide from Save Finder will appear here so you can restore them anytime.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        } else {
                            if (hiddenApps.size > 1) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Hidden from Save Finder (${hiddenApps.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    TextButton(
                                        onClick = onUnhideAllApps,
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 48.dp)
                                            .testTag("unhide_all_apps_button")
                                    ) {
                                        Text("Unhide All")
                                    }
                                }
                            }
                            hiddenApps.forEach { hiddenApp ->
                                val iconBitmap = remember(hiddenApp.packageName) {
                                    runCatching {
                                        context.packageManager
                                            .getApplicationIcon(hiddenApp.packageName)
                                            .toBitmap(width = 84, height = 84)
                                            .asImageBitmap()
                                    }.getOrNull()
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        if (iconBitmap != null) {
                                            Image(
                                                bitmap = iconBitmap,
                                                contentDescription = "${hiddenApp.title} icon",
                                                modifier = Modifier
                                                    .size(30.dp)
                                                    .clip(RoundedCornerShape(6.dp))
                                            )
                                        } else {
                                            Icon(
                                                imageVector = Icons.Filled.Apps,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = hiddenApp.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = hiddenApp.packageName,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(8.dp))
                                        FilledTonalButton(
                                            onClick = { onUnhideApp(hiddenApp.packageName) },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            modifier = Modifier
                                                .defaultMinSize(minHeight = 48.dp)
                                                .testTag("unhide_app_${hiddenApp.packageName}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Visibility,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text("Unhide")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

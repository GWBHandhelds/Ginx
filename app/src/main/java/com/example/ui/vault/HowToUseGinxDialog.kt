package com.example.ui.vault

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun HowToUseGinxDialog(
    onDismiss: () -> Unit
) {
    val isAndroid14Or15 = Build.VERSION.SDK_INT in 34..35
    val isAndroid16OrHigher = Build.VERSION.SDK_INT >= 36
    val scrollState = rememberScrollState()
    val contentFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        contentFocusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = "How to Use Ginx",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(scrollState)
                    .focusRequester(contentFocusRequester)
                    .focusable()
                    .onPreviewKeyEvent { keyEvent ->
                        if (keyEvent.type == KeyEventType.KeyDown) {
                            when (keyEvent.key) {
                                Key.DirectionDown -> {
                                    if (scrollState.value < scrollState.maxValue) {
                                        coroutineScope.launch {
                                            scrollState.scrollTo(
                                                (scrollState.value + 180).coerceAtMost(scrollState.maxValue)
                                            )
                                        }
                                    } else {
                                        focusManager.moveFocus(FocusDirection.Down)
                                    }
                                    true
                                }
                                Key.DirectionUp -> {
                                    if (scrollState.value > 0) {
                                        coroutineScope.launch {
                                            scrollState.scrollTo((scrollState.value - 180).coerceAtLeast(0))
                                        }
                                    } else {
                                        focusManager.moveFocus(FocusDirection.Up)
                                    }
                                    true
                                }
                                else -> false
                            }
                        } else {
                            false
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Back up emulator and Android game saves to your private Google Drive vault and restore them across all of your devices.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                InstructionSectionCard(
                    icon = Icons.Filled.CloudSync,
                    title = "Quick Start",
                    badgeText = null,
                    highlighted = false,
                    body = "1. Open Find Saves to link save folders or import save files/zips, then tap Sync.\n2. Open Vault on any device and tap Restore (or Restore All Data) to bring your latest saves down."
                )

                InstructionSectionCard(
                    icon = Icons.Filled.Shield,
                    title = "Auto Sync & Restricted Folders",
                    badgeText = null,
                    highlighted = false,
                    body = "For full Auto Sync compatibility on devices with restricted folder access, such as Android/data, install and enable Shizuku, then grant Ginx Shizuku Storage Access in Settings. Without Shizuku, Ginx may not detect save changes inside protected folders. Auto Sync can still monitor folders that Ginx can access normally."
                )

                InstructionSectionCard(
                    icon = Icons.Filled.FolderOpen,
                    title = "Android 13 & Below",
                    badgeText = if (!isAndroid14Or15 && !isAndroid16OrHigher) "Your Device" else null,
                    highlighted = !isAndroid14Or15 && !isAndroid16OrHigher,
                    body = "The built-in System File Picker can usually open and link Android/data folders directly (via Detected Games & Known Save Paths → Link). Once linked, Ginx scans automatically and restores each save directly to its original file path, replacing the older file. If direct access is blocked or the folder cannot be opened, use Documents/Ginx as a fallback for linking and scanning: link Documents/Ginx in Ginx, then use ZArchiver (or another file manager) to copy game saves into Documents/Ginx. Return to Ginx and scan Documents/Ginx. Restores should still target the original save-file path, not a separate Restored folder."
                )

                InstructionSectionCard(
                    icon = Icons.Filled.Shield,
                    title = "Android 14 & 15 Devices",
                    badgeText = if (isAndroid14Or15) "Your Device" else null,
                    highlighted = isAndroid14Or15,
                    body = "On non-rooted Android 14 and 15 devices, Android restricts the built-in file picker from opening Android/data folders. Link Documents/Ginx in Settings (or Find Saves), then use a file manager such as ZArchiver to copy game folders between Android/data and Documents/Ginx. Ginx automatically scans Documents/Ginx and places restores there when direct access to the original folder is blocked. Rooted devices may still be able to use the System File Picker."
                )

                InstructionSectionCard(
                    icon = Icons.Filled.Shield,
                    title = "Android 16 Devices",
                    badgeText = if (isAndroid16OrHigher) "Your Device" else null,
                    highlighted = isAndroid16OrHigher,
                    body = "Android 16 devices need Shizuku running and authorized so Ginx can access protected Android/data and Android/obb folders. 1. Install Shizuku and start its service using Wireless debugging (enable Developer options and Wireless debugging, pair Shizuku with the pairing code, then tap Start). 2. Open Ginx Settings → Shizuku Storage Access and tap Grant Shizuku Access. You can tap Test Shizuku Access to verify the connection. 3. Open Find Saves and link or scan the game's folder under Android/data (or Android/obb), then tap Sync. On another device, open Vault and restore; Ginx can write the save back to its original protected folder. After a device restart, start Shizuku again."
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.testTag("usage_instructions_got_it_button")
            ) {
                Text("Got It")
            }
        }
    )
}

@Composable
private fun InstructionSectionCard(
    icon: ImageVector,
    title: String,
    badgeText: String?,
    highlighted: Boolean,
    body: String
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (highlighted) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (highlighted) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (highlighted) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f)
                )
                if (badgeText != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PhoneAndroid,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

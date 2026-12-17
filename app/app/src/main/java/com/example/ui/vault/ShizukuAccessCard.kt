package com.example.ui.vault

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.data.local.GinxShizukuUserService
import com.example.data.local.IGinxShizukuService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private const val SHIZUKU_PERMISSION_REQUEST_CODE = 4107

@Composable
fun ShizukuAccessCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var binderReady by remember { mutableStateOf(false) }
    var permissionGranted by remember { mutableStateOf(false) }
    var unsupportedVersion by remember { mutableStateOf(false) }
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var accessResult by remember { mutableStateOf<String?>(null) }
    var testingFolderAccess by remember { mutableStateOf(false) }
    val serviceBound = remember { mutableStateOf(false) }
    var userService by remember { mutableStateOf<IGinxShizukuService?>(null) }

    val userServiceArgs = remember(context) {
        Shizuku.UserServiceArgs(
            ComponentName(context, GinxShizukuUserService::class.java)
        )
            .daemon(false)
            .processNameSuffix("ginx")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    val serviceConnection = remember(userServiceArgs, scope) {
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val remoteService = IGinxShizukuService.Stub.asInterface(binder)
                userService = remoteService

                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        remoteService.testAndroidData()
                    }.getOrElse {
                        "Android/data test failed: ${it.message ?: it.javaClass.simpleName}"
                    }

                    withContext(Dispatchers.Main) {
                        accessResult = result
                        testingFolderAccess = false
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                userService = null
                testingFolderAccess = false
            }
        }
    }

    val refreshStatus = {
        binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (binderReady) {
            unsupportedVersion = runCatching { Shizuku.isPreV11() }.getOrDefault(true)
            permissionGranted = !unsupportedVersion && runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else {
            permissionGranted = false
            unsupportedVersion = false
        }
    }

    val binderReceivedListener = remember {
        Shizuku.OnBinderReceivedListener { refreshStatus() }
    }
    val binderDeadListener = remember {
        Shizuku.OnBinderDeadListener { refreshStatus() }
    }
    val permissionResultListener = remember {
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                permissionGranted = grantResult == PackageManager.PERMISSION_GRANTED
                permissionMessage = if (permissionGranted) {
                    "Shizuku access granted."
                } else {
                    "Shizuku access was not granted."
                }
                refreshStatus()
            }
        }
    }

    DisposableEffect(Unit) {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        onDispose {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        }
    }

    DisposableEffect(userServiceArgs, serviceConnection) {
        onDispose {
            if (serviceBound.value) {
                runCatching {
                    Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                }
                serviceBound.value = false
            }
            userService = null
        }
    }

    LaunchedEffect(Unit) {
        refreshStatus()
    }

    val runFolderAccessTest = {
        if (permissionGranted && !testingFolderAccess) {
            testingFolderAccess = true
            accessResult = "Connecting to Shizuku..."

            val connectedService = userService
            if (connectedService != null) {
                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        connectedService.testAndroidData()
                    }.getOrElse {
                        "Android/data test failed: ${it.message ?: it.javaClass.simpleName}"
                    }

                    withContext(Dispatchers.Main) {
                        accessResult = result
                        testingFolderAccess = false
                    }
                }
            } else {
                runCatching {
                    Shizuku.bindUserService(userServiceArgs, serviceConnection)
                    serviceBound.value = true
                }.onFailure {
                    accessResult = "Unable to start Shizuku service: ${it.message ?: it.javaClass.simpleName}"
                    testingFolderAccess = false
                }
            }
        }
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (permissionGranted) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Icon(
                imageVector = Icons.Filled.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text("Shizuku Storage Access", style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Required for Android 16 Devices",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Shizuku must be running and authorized for Ginx to scan, read, and restore files directly in Android/data and Android/obb.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = when {
                    unsupportedVersion ->
                        "Your Shizuku version is too old. Update Shizuku to version 11 or newer."
                    permissionGranted ->
                        "Shizuku is running and Ginx has permission."
                    binderReady ->
                        "Shizuku is running, but Ginx has not been authorized yet."
                    else ->
                        "Shizuku is not connected. Install Shizuku and start its service, then return here."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            permissionMessage?.let {
                Spacer(modifier = Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            if (!permissionGranted && !unsupportedVersion) {
                Spacer(modifier = Modifier.height(12.dp))
                FilledTonalButton(
                    onClick = {
                        if (binderReady) {
                            runCatching {
                                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                            }.onFailure {
                                permissionMessage = it.localizedMessage
                                    ?: "Unable to request Shizuku permission."
                            }
                        }
                    },
                    enabled = binderReady,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_grant_shizuku_access_button")
                ) {
                    Text(if (binderReady) "Grant Shizuku Access" else "Waiting for Shizuku")
                }
            }
            if (permissionGranted) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Test whether Shizuku can access the Android/data folder.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                FilledTonalButton(
                    onClick = { runFolderAccessTest() },
                    enabled = !testingFolderAccess,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_test_shizuku_folder_access_button")
                ) {
                    Text(if (testingFolderAccess) "Testing Folder Access..." else "Test Shizuku Access")
                }
                accessResult?.let {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

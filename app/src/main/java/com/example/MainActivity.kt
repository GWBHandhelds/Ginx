package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.data.local.AutoSyncWorker
import com.example.data.local.AutoSyncMonitorService
import com.example.data.local.LinkedFoldersStore
import com.example.data.local.SaveFileScanner
import com.example.data.remote.GoogleDriveSaveStorage
import com.example.data.remote.VaultRepository
import com.example.ui.auth.AuthScreen
import com.example.ui.auth.attemptAutoSignIn
import com.example.ui.auth.signOut
import com.example.ui.theme.ElectricBluePrimary
import com.example.ui.theme.SaveVaultTheme
import com.example.ui.theme.SplashBackdrop
import com.example.ui.theme.TextPrimaryDark
import com.example.ui.vault.DevicesScreen
import com.example.ui.vault.ExplorerRecommendationDialog
import com.example.ui.vault.GameDetailScreen
import com.example.ui.vault.HowToUseGinxDialog
import com.example.ui.vault.PendingDriveConsent
import com.example.ui.vault.ScannerScreen
import com.example.ui.vault.SettingsScreen
import com.example.ui.vault.UiState
import com.example.ui.vault.VaultScreen
import com.example.ui.vault.VaultViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.OAuthCredential
import com.google.firebase.auth.OAuthProvider
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

private object Routes {
    const val VAULT = "vault"
    const val SCANNER = "scanner"
    const val DEVICES = "devices"
    const val SETTINGS = "settings"
    const val GAME_DETAIL = "game_detail/{gameId}"
    fun gameDetail(gameId: String) = "game_detail/$gameId"
}

private data class TopLevelNavItem(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

private val TOP_LEVEL_ITEMS = listOf(
    TopLevelNavItem(
        route = Routes.VAULT,
        label = "Vault",
        selectedIcon = Icons.Filled.CloudDone,
        unselectedIcon = Icons.Outlined.CloudDone,
        testTag = "nav_vault"
    ),
    TopLevelNavItem(
        route = Routes.SCANNER,
        label = "Find Saves",
        selectedIcon = Icons.Filled.FolderOpen,
        unselectedIcon = Icons.Outlined.FolderOpen,
        testTag = "nav_scanner"
    ),
    TopLevelNavItem(
        route = Routes.DEVICES,
        label = "Devices",
        selectedIcon = Icons.Filled.Devices,
        unselectedIcon = Icons.Outlined.Devices,
        testTag = "nav_devices"
    ),
    TopLevelNavItem(
        route = Routes.SETTINGS,
        label = "Settings",
        selectedIcon = Icons.Filled.Settings,
        unselectedIcon = Icons.Outlined.Settings,
        testTag = "nav_settings"
    )
)

class MainActivity : ComponentActivity() {
    private val pendingSharedUris = mutableStateOf<List<Uri>>(emptyList())
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialUris = extractSharedUris(intent)
        if (initialUris.isNotEmpty()) {
            pendingSharedUris.value = initialUris
        }
        setContent {
            SaveVaultTheme {
                AppContent(
                    incomingSharedUris = pendingSharedUris.value,
                    onConsumeSharedUris = { pendingSharedUris.value = emptyList() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uris = extractSharedUris(intent)
        if (uris.isNotEmpty()) {
            pendingSharedUris.value = uris
        }
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                listOfNotNull(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                uris.orEmpty()
            }
            else -> emptyList()
        }
    }
}

private fun startAutoSyncMonitoring(context: Context) {
    AutoSyncWorker.schedule(context)
    val monitorIntent = Intent(context, AutoSyncMonitorService::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(monitorIntent)
    } else {
        context.startService(monitorIntent)
    }
}

private fun stopAutoSyncMonitoring(context: Context) {
    AutoSyncWorker.disable(context)
    context.stopService(Intent(context, AutoSyncMonitorService::class.java))
}

@Composable
fun AppContent(
    incomingSharedUris: List<Uri> = emptyList(),
    onConsumeSharedUris: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    var currentUser by remember { mutableStateOf(Firebase.auth.currentUser) }
    var isAuthCheckDone by remember { mutableStateOf(currentUser != null) }
    var splashMinElapsed by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(Unit) {
        val listener = FirebaseAuth.AuthStateListener { auth ->
            currentUser = auth.currentUser
        }
        Firebase.auth.addAuthStateListener(listener)
        onDispose { Firebase.auth.removeAuthStateListener(listener) }
    }

    LaunchedEffect(Unit) {
        delay(950)
        splashMinElapsed = true
    }

    LaunchedEffect(Unit) {
        if (currentUser == null) {
            try {
                attemptAutoSignIn(
                    context = context,
                    credentialManager = credentialManager,
                    onAuthSuccess = { currentUser = Firebase.auth.currentUser },
                    onUnauthenticated = {},
                    scope = scope
                )
            } finally {
                isAuthCheckDone = true
            }
        } else {
            isAuthCheckDone = true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        val user = currentUser
        if (user == null) {
            AuthScreen(
                onAuthSuccess = { currentUser = Firebase.auth.currentUser }
            )
        } else {
            val uid = user.uid
            key(uid) {
                SaveVaultApp(
                    currentUserId = uid,
                    userDisplayName = user.displayName,
                    userEmail = user.email,
                    incomingSharedUris = incomingSharedUris,
                    onConsumeSharedUris = onConsumeSharedUris,
                    onSignOut = {
                        signOut(
                            credentialManager = credentialManager,
                            scope = scope,
                            onSignOutComplete = { currentUser = null },
                            context = context
                        )
                    }
                )
            }
        }

        AnimatedVisibility(
            visible = !isAuthCheckDone || !splashMinElapsed,
            exit = fadeOut(animationSpec = tween(durationMillis = 280))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(SplashBackdrop),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ginx_custom_icon),
                        contentDescription = "Ginx logo",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(280.dp)
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Ginx",
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimaryDark
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp,
                        color = ElectricBluePrimary
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaveVaultApp(
    currentUserId: String,
    userDisplayName: String?,
    userEmail: String?,
    incomingSharedUris: List<Uri>,
    onConsumeSharedUris: () -> Unit,
    onSignOut: () -> Unit
) {
    val viewModel: VaultViewModel = viewModel(
        key = currentUserId,
        factory = viewModelFactory {
            initializer {
                val app = checkNotNull(this[APPLICATION_KEY]) {
                    "APPLICATION_KEY missing from CreationExtras"
                }
                val databaseId = app.getString(R.string.firestore_database_id)
                val db = FirebaseFirestore.getInstance(databaseId)
                VaultViewModel(
                    repository = VaultRepository(db, GoogleDriveSaveStorage(app)),
                    scanner = SaveFileScanner(app),
                    foldersStore = LinkedFoldersStore(app),
                    currentUserId = currentUserId
                )
            }
        }
    )

    val context = LocalContext.current
    val autoSyncScope = rememberCoroutineScope()
    val linkedFoldersStore = remember(context) { LinkedFoldersStore(context.applicationContext) }
    val autoSyncState by linkedFoldersStore.autoSyncStateFlow.collectAsStateWithLifecycle(
        initialValue = LinkedFoldersStore.AutoSyncState()
    )
    val autoSyncNotificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        autoSyncScope.launch {
            linkedFoldersStore.setAutoSyncEnabled(true, currentUserId)
            if (!granted) {
                linkedFoldersStore.setAutoSyncStatus(
                    "Auto Sync is on; allow notifications to show its persistent notification"
                )
            }
            startAutoSyncMonitoring(context.applicationContext)
        }
    }
    val activity = remember(context) { context.findActivity() }
    DisposableEffect(viewModel, activity) {
        viewModel.setDriveActivity(activity)
        onDispose { viewModel.setDriveActivity(null) }
    }

    val gamesState by viewModel.gamesState.collectAsStateWithLifecycle()
    val devicesState by viewModel.devicesState.collectAsStateWithLifecycle()
    val scannerState by viewModel.scannerState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val selectedCategory by viewModel.selectedCategory.collectAsStateWithLifecycle()

    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    val isDetailRoute = currentDestination?.route == Routes.GAME_DETAIL

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(scannerState.statusBanner) {
        val msg = scannerState.statusBanner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatusBanner()
        }
    }

    val driveConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.onDriveConsentResult(
            granted = result.resultCode == Activity.RESULT_OK,
            data = result.data
        )
    }

    val driveActivityConsentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onDriveConsentResult(
            granted = result.resultCode == Activity.RESULT_OK,
            data = result.data
        )
    }

    LaunchedEffect(scannerState.pendingDriveConsent) {
        when (val consent = scannerState.pendingDriveConsent) {
            is PendingDriveConsent.IntentSenderPrompt -> {
                runCatching {
                    driveConsentLauncher.launch(IntentSenderRequest.Builder(consent.intentSender).build())
                }.onFailure {
                    viewModel.onDriveConsentFallbackToWebOAuth()
                }
            }
            is PendingDriveConsent.ActivityIntentPrompt -> {
                runCatching {
                    driveActivityConsentLauncher.launch(consent.intent)
                }.onFailure {
                    viewModel.onDriveConsentFallbackToWebOAuth()
                }
            }
            is PendingDriveConsent.FirebaseWebOAuthPrompt -> {
                val activeActivity = activity ?: context.findActivity()
                if (activeActivity == null) {
                    viewModel.onDriveWebOAuthResult(null, "Unable to open Google Drive authorization screen.")
                } else {
                    try {
                        val user = Firebase.auth.currentUser
                        val provider = OAuthProvider.newBuilder("google.com")
                            .setScopes(listOf(GoogleDriveSaveStorage.DRIVE_APPDATA_SCOPE))
                            .apply {
                                val email = user?.email?.trim()?.takeIf { it.isNotBlank() }
                                if (email != null) {
                                    addCustomParameter("login_hint", email)
                                }
                            }
                            .build()
                        val authResult = (Firebase.auth.pendingAuthResult ?: if (user != null) {
                            user.startActivityForReauthenticateWithProvider(activeActivity, provider)
                        } else {
                            Firebase.auth.startActivityForSignInWithProvider(activeActivity, provider)
                        }).await()
                        val token = (authResult.credential as? OAuthCredential)?.accessToken
                        if (!token.isNullOrBlank()) {
                            viewModel.onDriveWebOAuthResult(token, null)
                        } else {
                            viewModel.onDriveWebOAuthResult(
                                null,
                                "Google Drive did not return an access token. Please try again."
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val msg = e.localizedMessage.orEmpty()
                        val cleanMsg = if (msg.contains("cancel", ignoreCase = true)) {
                            "Google Drive access is required to sync or restore saves."
                        } else {
                            e.localizedMessage ?: "Google Drive authorization failed."
                        }
                        viewModel.onDriveWebOAuthResult(null, cleanMsg)
                    }
                }
            }
            null -> Unit
        }
    }

    LaunchedEffect(incomingSharedUris) {
        if (incomingSharedUris.isNotEmpty()) {
            viewModel.importPickedFiles(incomingSharedUris)
            onConsumeSharedUris()
            navController.navigate(Routes.SCANNER) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail && !isDetailRoute) {
                NavigationRail(
                    modifier = Modifier
                        .statusBarsPadding()
                        .navigationBarsPadding()
                ) {
                    TOP_LEVEL_ITEMS.forEach { item ->
                        val selected = currentDestination?.hierarchy?.any { it.route == item.route } == true
                        NavigationRailItem(
                            selected = selected,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = item.label
                                )
                            },
                            label = { Text(item.label) },
                            modifier = Modifier.testTag(item.testTag)
                        )
                    }
                }
            }

            Scaffold(
                modifier = Modifier.weight(1f),
                contentWindowInsets = if (isDetailRoute) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    if (!isDetailRoute) {
                        TopAppBar(
                            title = {
                                Text(
                                    text = when (currentDestination?.route) {
                                        Routes.SCANNER -> "Save Finder"
                                        Routes.DEVICES -> "Devices & Account"
                                        Routes.SETTINGS -> "Settings"
                                        else -> "Ginx"
                                    }
                                )
                            }
                        )
                    }
                },
                bottomBar = {
                    if (!useRail && !isDetailRoute) {
                        NavigationBar {
                            TOP_LEVEL_ITEMS.forEach { item ->
                                val selected = currentDestination?.hierarchy?.any { it.route == item.route } == true
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {
                                        navController.navigate(item.route) {
                                            popUpTo(navController.graph.findStartDestination().id) {
                                                saveState = true
                                            }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                            contentDescription = item.label
                                        )
                                    },
                                    label = { Text(item.label) },
                                    modifier = Modifier.testTag(item.testTag)
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                NavHost(
                    navController = navController,
                    startDestination = Routes.VAULT,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    composable(Routes.VAULT) {
                        VaultScreen(
                            gamesState = gamesState,
                            searchQuery = searchQuery,
                            selectedCategory = selectedCategory,
                            isRestoringAll = scannerState.isRestoringAll,
                            defaultExplorerPackage = scannerState.defaultExplorerPackage,
                            defaultExplorerLabel = scannerState.defaultExplorerLabel,
                            onSearchQueryChange = viewModel::updateSearchQuery,
                            onCategorySelected = viewModel::selectCategory,
                            onRestoreAllData = { games, onDone ->
                                viewModel.restoreAllVaultData(context, games, onDone)
                            },
                            onBuildInitialTreeUri = viewModel::buildInitialTreeUriForPath,
                            onLinkFolderAndRetry = { treeUri, games, onDone ->
                                viewModel.linkFolderAndRestoreAllVaultData(context, treeUri, games, onDone)
                            },
                            onGameClick = { game ->
                                navController.navigate(Routes.gameDetail(game.id))
                            },
                            onOpenScanner = {
                                navController.navigate(Routes.SCANNER) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            }
                        )
                    }

                    composable(Routes.SCANNER) {
                        ScannerScreen(
                            scannerState = scannerState,
                            onFolderLinked = viewModel::onFolderLinked,
                            onFolderLinkedForApp = viewModel::onFolderLinkedForApp,
                            onGinxHubFolderLinked = viewModel::onGinxHubLinked,
                            onScanGinxHub = viewModel::scanGinxHubNow,
                            onBuildGinxHubUri = viewModel::buildGinxHubInitialUri,
                            onLinkExplorerFolder = viewModel::linkExplorerFolder,
                            onLinkAndScanExplorerFolder = { title, path, pkg ->
                                viewModel.linkAndScanExplorerFolder(title, path, pkg, explicitManualScan = true)
                            },
                            onScanLinkedFolderNow = viewModel::scanLinkedFolderNow,
                            onDismissManualScanPrompt = viewModel::dismissManualScanPrompt,
                            onSelectImportTarget = viewModel::setActiveImportTarget,
                            onFilesPicked = { uris -> viewModel.importPickedFiles(uris) },
                            onReassignSavesApp = { uris, title, pkg, category ->
                                viewModel.reassignDiscoveredSavesApp(uris, title, pkg, category)
                            },
                            onUnlinkFolder = viewModel::unlinkFolder,
                            onUnlinkGinxHub = viewModel::unlinkGinxHub,
                            onLinkDetectedGameAutoCopy = { profile ->
                                viewModel.linkDetectedGameAutoCopyToGinxHub(context, profile)
                            },
                            onRescan = viewModel::rescanAllFolders,
                            onUploadSave = { file, title, note, category ->
                                viewModel.uploadDiscoveredSave(file, title, note, category)
                            },
                            onSyncGroup = viewModel::syncDiscoveredGroup,
                            onRemoveSyncGroup = viewModel::removeDiscoveredGroup,
                            onSyncAll = viewModel::syncAllDiscoveredSaves,
                            onStatusMessage = viewModel::showStatusMessage,
                            onParseClipboardFolder = viewModel::parseClipboardFolderCandidate,
                            onBuildInitialTreeUri = viewModel::buildInitialTreeUriForPath,
                            onOpenSettings = {
                                navController.navigate(Routes.SETTINGS) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            onHideApp = viewModel::hideDetectedApp,
                            onSilentRefresh = viewModel::silentRefreshScanner
                        )
                    }

                    composable(Routes.DEVICES) {
                        DevicesScreen(
                            devicesState = devicesState,
                            currentDeviceId = scannerState.deviceId,
                            userDisplayName = userDisplayName,
                            userEmail = userEmail,
                            onSignOut = onSignOut,
                            onRemoveDevice = viewModel::deleteSyncedDevice
                        )
                    }

                    composable(Routes.SETTINGS) {
                        SettingsScreen(
                            selectedExplorerPackage = scannerState.defaultExplorerPackage,
                            selectedExplorerLabel = scannerState.defaultExplorerLabel,
                            ginxHubTreeUri = scannerState.ginxHubTreeUri,
                            ginxHubRestoreMode = scannerState.ginxHubRestoreMode,
                            isDriveConnected = scannerState.isDriveConnected,
                            hiddenApps = scannerState.hiddenApps,
                            onSelectExplorer = viewModel::setDefaultExplorer,
                            onGinxHubFolderLinked = viewModel::onGinxHubLinked,
                            onBuildGinxHubUri = viewModel::buildGinxHubInitialUri,
                            onSetGinxHubRestoreMode = viewModel::setGinxHubRestoreMode,
                            onConnectGoogleDrive = viewModel::connectGoogleDrive,
                            onUnhideApp = viewModel::unhideApp,
                            onUnhideAllApps = viewModel::unhideAllApps,
                            onOpenUsageGuide = viewModel::openUsageInstructionsPrompt,
                            autoSyncEnabled = autoSyncState.enabled,
                            autoSyncStatus = autoSyncState.status,
                            autoSyncLastSuccessMs = autoSyncState.lastSuccessMs,
                            onAutoSyncChanged = { enabled ->
                                if (
                                    enabled &&
                                    Build.VERSION.SDK_INT >= 33 &&
                                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    autoSyncNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    autoSyncScope.launch {
                                        linkedFoldersStore.setAutoSyncEnabled(enabled, currentUserId)
                                        if (enabled) {
                                            startAutoSyncMonitoring(context.applicationContext)
                                        } else {
                                            stopAutoSyncMonitoring(context.applicationContext)
                                        }
                                    }
                                }
                            }
                        )
                    }

                    composable(
                        route = Routes.GAME_DETAIL,
                        arguments = listOf(navArgument("gameId") { type = NavType.StringType })
                    ) { backStackEntry ->
                        val gameId = backStackEntry.arguments?.getString("gameId").orEmpty()
                        val gameList = (gamesState as? UiState.Success)?.data.orEmpty()
                        val selectedGame = gameList.firstOrNull { it.id == gameId }
                        GameDetailScreen(
                            game = selectedGame,
                            gameId = gameId,
                            allGames = gameList,
                            viewModel = viewModel,
                            linkedFolders = scannerState.linkedFolders,
                            restoringSaveId = scannerState.restoringSaveId,
                            defaultExplorerPackage = scannerState.defaultExplorerPackage,
                            defaultExplorerLabel = scannerState.defaultExplorerLabel,
                            onNavigateToGame = { targetId ->
                                navController.navigate(Routes.gameDetail(targetId)) {
                                    popUpTo(Routes.GAME_DETAIL) { inclusive = true }
                                }
                            },
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }

        if (scannerState.showExplorerRecommendationPrompt) {
            ExplorerRecommendationDialog(
                onSelectExplorer = { pkg, label ->
                    viewModel.setDefaultExplorer(pkg, label)
                    viewModel.dismissExplorerRecommendationPrompt(useSystemPickerAsRooted = false)
                },
                onKeepRootedDefault = {
                    viewModel.dismissExplorerRecommendationPrompt(useSystemPickerAsRooted = true)
                },
                onOpenSettings = {
                    viewModel.dismissExplorerRecommendationPrompt(useSystemPickerAsRooted = false)
                    navController.navigate(Routes.SETTINGS) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                onDismiss = {
                    viewModel.dismissExplorerRecommendationPrompt(useSystemPickerAsRooted = false)
                },
                onStatusMessage = viewModel::showStatusMessage
            )
        } else if (scannerState.showUsageInstructionsPrompt) {
            HowToUseGinxDialog(
                onDismiss = viewModel::dismissUsageInstructionsPrompt
            )
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

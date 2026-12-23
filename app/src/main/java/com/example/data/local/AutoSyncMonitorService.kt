package com.example.data.local

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.database.ContentObserver
import android.content.Context
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.model.LinkedFolder
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class AutoSyncMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fileObservers = mutableListOf<FileObserver>()
    private val contentObservers = mutableListOf<Pair<Uri, ContentObserver>>()
    @Volatile private var activeFolders: List<LinkedFolder> = emptyList()
    private var folderMonitorJob: kotlinx.coroutines.Job? = null
    private var pollingJob: kotlinx.coroutines.Job? = null
    private var authListener: FirebaseAuth.AuthStateListener? = null

    private val debouncedCheck = Runnable {
        updateNotification(applicationContext, "Save change detected; starting background check…")
        serviceScope.launch {
            AutoSyncWorker.checkNow(applicationContext)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startMonitoringNotification()
        val auth = FirebaseAuth.getInstance()
        authListener = FirebaseAuth.AuthStateListener { state ->
            serviceScope.launch {
                val store = LinkedFoldersStore(applicationContext)
                val expectedUid = store.getAutoSyncUserId()
                if (!store.isAutoSyncEnabled() || expectedUid.isBlank() ||
                    state.currentUser?.uid != expectedUid
                ) {
                    stopSelf()
                }
            }
        }.also(auth::addAuthStateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceScope.launch {
            val store = LinkedFoldersStore(applicationContext)
            val uid = FirebaseAuth.getInstance().currentUser?.uid
            if (!store.isAutoSyncEnabled() || uid.isNullOrBlank() ||
                store.getAutoSyncUserId() != uid
            ) {
                stopSelf()
                return@launch
            }

            if (folderMonitorJob?.isActive != true) {
                folderMonitorJob = launch {
                    kotlinx.coroutines.flow.combine(
                        store.linkedFoldersFlow,
                        store.ginxHubTreeUriFlow
                    ) { folders, hubTreeUri ->
                        val monitoringFolders = if (!hubTreeUri.isNullOrBlank() &&
                            folders.none { it.uriString == hubTreeUri }
                        ) {
                            folders + LinkedFolder(
                                uriString = hubTreeUri,
                                displayName = "Documents/Ginx",
                                linkedAtMs = System.currentTimeMillis()
                            )
                        } else {
                            folders
                        }
                        monitoringFolders
                    }.collectLatest { monitoringFolders ->
                        activeFolders = monitoringFolders
                        refreshFileObservers(monitoringFolders)
                    }
                }
            }
            if (pollingJob?.isActive != true) {
                pollingJob = launch {
                    while (true) {
                        val pollInterval = if (activeFolders.any { it.isSafTree }) {
                            SAF_BACKGROUND_POLL_INTERVAL_MS
                        } else {
                            BACKGROUND_POLL_INTERVAL_MS
                        }
                        kotlinx.coroutines.delay(pollInterval)
                        if (activeFolders.isNotEmpty()) {
                            updateNotification(
                                applicationContext,
                                if (activeFolders.any { it.isSafTree }) {
                                    "Timed SAF fallback check started"
                                } else {
                                    "Timed background check started"
                                }
                            )
                            AutoSyncWorker.checkNow(applicationContext)
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    private suspend fun refreshFileObservers(folders: List<LinkedFolder>) {
        stopObservers()
        for (folder in folders) {
            if (folder.isSafTree) {
                val uri = runCatching { Uri.parse(folder.uriString) }.getOrNull() ?: continue
                val observer = object : ContentObserver(mainHandler) {
                    override fun onChange(selfChange: Boolean, uri: Uri?) {
                        queueCheck()
                    }
                }
                runCatching {
                    contentResolver.registerContentObserver(uri, true, observer)
                    contentObservers.add(uri to observer)
                }
            } else {
                val relativePath = folder.explorerPathHint.trim().trimStart('/')
                if (relativePath.isBlank()) continue
                @Suppress("DEPRECATION")
                val storageRoot = Environment.getExternalStorageDirectory().canonicalFile
                val watchedRoot = runCatching { File(storageRoot, relativePath).canonicalFile }.getOrNull()
                    ?: continue
                if (watchedRoot.path != storageRoot.path &&
                    !watchedRoot.path.startsWith(storageRoot.path + File.separator)
                ) continue
                val isShizukuPath = relativePath.startsWith("Android/data/", ignoreCase = true) ||
                    relativePath.startsWith("Android/obb/", ignoreCase = true)
                if (isShizukuPath) {
                    runCatching {
                        GinxShizukuClient.startWatchingFolder(applicationContext, watchedRoot.absolutePath) {
                            queueCheck()
                        }
                    }
                } else {
                    addDirectoryObservers(watchedRoot, 0)
                }
            }
        }
    }

    private fun addDirectoryObservers(directory: File, depth: Int) {
        if (depth > MAX_WATCH_DEPTH || fileObservers.size >= MAX_WATCHED_DIRECTORIES ||
            !directory.isDirectory || !directory.canRead()
        ) return

        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or
            FileObserver.CREATE or FileObserver.ATTRIB
        runCatching {
            val observer = object : FileObserver(directory.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and (FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or
                            FileObserver.CREATE or FileObserver.ATTRIB) != 0
                    ) {
                        queueCheck()
                    }
                }
            }
            observer.startWatching()
            fileObservers.add(observer)
        }

        val children = runCatching { directory.listFiles() }.getOrNull().orEmpty()
        for (child in children) {
            if (child.isDirectory && !child.name.startsWith(".")) {
                addDirectoryObservers(child, depth + 1)
            }
            if (fileObservers.size >= MAX_WATCHED_DIRECTORIES) break
        }
    }

    private fun queueCheck() {
        updateNotification(applicationContext, "Save change detected; waiting briefly before checking…")
        mainHandler.removeCallbacks(debouncedCheck)
        mainHandler.postDelayed(debouncedCheck, CHANGE_SETTLE_MS)
    }

    private fun stopObservers() {
        fileObservers.forEach { runCatching { it.stopWatching() } }
        fileObservers.clear()
        contentObservers.forEach { (uri, observer) ->
            runCatching { contentResolver.unregisterContentObserver(observer) }
        }
        contentObservers.clear()
        GinxShizukuClient.stopWatchingFolders()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Auto Sync",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when Ginx is monitoring linked save folders."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun startMonitoringNotification() {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Ginx Auto Sync is active")
            .setContentText("Monitoring linked save folders for changes")
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        serviceScope.launch {
            LinkedFoldersStore(applicationContext).setAutoSyncEnabled(false)
            AutoSyncWorker.disable(applicationContext)
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(debouncedCheck)
        folderMonitorJob?.cancel()
        pollingJob?.cancel()
        stopObservers()
        authListener?.let { FirebaseAuth.getInstance().removeAuthStateListener(it) }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        fun updateNotification(context: Context, status: String) {
            val openApp = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Ginx Auto Sync is active")
                .setContentText(status)
                .setContentIntent(openApp)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
            context.getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, notification)
        }

        private const val CHANNEL_ID = "ginx_auto_sync_monitor"
        private const val NOTIFICATION_ID = 7301
        private const val CHANGE_SETTLE_MS = 1_500L
        private const val BACKGROUND_POLL_INTERVAL_MS = 2 * 60 * 1000L
        private const val SAF_BACKGROUND_POLL_INTERVAL_MS = 60 * 1000L
        private const val MAX_WATCH_DEPTH = 8
        private const val MAX_WATCHED_DIRECTORIES = 300
    }
}

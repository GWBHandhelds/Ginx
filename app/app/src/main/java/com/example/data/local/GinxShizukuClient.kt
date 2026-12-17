package com.example.data.local

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object GinxShizukuClient {

    private data class ConnectedService(
        val service: IGinxShizukuService,
        val args: Shizuku.UserServiceArgs,
        val connection: ServiceConnection
    )

    private suspend fun connect(context: Context): ConnectedService =
        suspendCancellableCoroutine { continuation ->
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                continuation.resumeWithException(IllegalStateException("Shizuku is not running."))
                return@suspendCancellableCoroutine
            }
            val granted = runCatching {
                Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (!granted) {
                continuation.resumeWithException(SecurityException("Grant Ginx Shizuku access in Settings first."))
                return@suspendCancellableCoroutine
            }

            val args = Shizuku.UserServiceArgs(
                ComponentName(context, GinxShizukuUserService::class.java)
            )
                .daemon(false)
                .processNameSuffix("ginx")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)

            lateinit var connection: ServiceConnection
            connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    if (continuation.isActive) {
                        continuation.resume(
                            ConnectedService(
                                IGinxShizukuService.Stub.asInterface(binder),
                                args,
                                connection
                            )
                        )
                    } else {
                        runCatching { Shizuku.unbindUserService(args, connection, true) }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException("Shizuku service disconnected.")
                        )
                    }
                }
            }

            continuation.invokeOnCancellation {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
            try {
                Shizuku.bindUserService(args, connection)
            } catch (error: Throwable) {
                continuation.resumeWithException(error)
            }
        }

    private suspend fun <T> useService(
        context: Context,
        action: (IGinxShizukuService) -> T
    ): T = withContext(Dispatchers.IO) {
        val connected = connect(context.applicationContext)
        try {
            action(connected.service)
        } finally {
            runCatching {
                Shizuku.unbindUserService(
                    connected.args,
                    connected.connection,
                    true
                )
            }
        }
    }

    suspend fun scanFolder(context: Context, absolutePath: String): String =
        useService(context) { it.scanFolder(absolutePath) }

    suspend fun readFile(context: Context, absolutePath: String): ByteArray =
        useService(context) { it.readFile(absolutePath) }

    suspend fun writeFile(context: Context, absolutePath: String, bytes: ByteArray): String =
        useService(context) { it.writeFile(absolutePath, bytes) }
}

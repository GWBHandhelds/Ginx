package com.example.data.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class GameCategory(val displayLabel: String) {
    EMULATOR("Emulator"),
    ANDROID("Android"),
    PC("PC"),
    INDIE("Indie"),
    RPG("RPG"),
    SANDBOX("Sandbox"),
    ACTION("Action"),
    OTHER("Other");

    companion object {
        val VAULT_FILTERS: List<GameCategory> = listOf(EMULATOR, ANDROID, PC)

        fun fromRaw(raw: String?): GameCategory =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OTHER
    }
}

@Keep
@IgnoreExtraProperties
data class SyncDevice(
    @DocumentId val id: String = "",
    val userId: String = "",
    val deviceName: String = "",
    val manufacturer: String = "",
    val androidVersion: String = "",
    val linkedFoldersCount: Long = 0L,
    @ServerTimestamp val lastSeenAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CloudGame(
    @DocumentId val id: String = "",
    val userId: String = "",
    val gameTitle: String = "",
    val packageHint: String? = null,
    val folderLabel: String = "",
    val category: String = GameCategory.OTHER.name,
    val saveCount: Long = 0L,
    val totalBytes: Long = 0L,
    val lastSyncedDevice: String = "",
    @ServerTimestamp val lastSyncedAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun resolvedCategory(): GameCategory {
        val raw = GameCategory.fromRaw(category)
        if (raw == GameCategory.EMULATOR || raw == GameCategory.ANDROID || raw == GameCategory.PC) {
            return raw
        }
        val pkgLower = packageHint?.lowercase().orEmpty()
        val labelLower = folderLabel.lowercase()
        val titleLower = gameTitle.lowercase()
        val combined = "$pkgLower $labelLower $titleLower"
        val isEmulator = "retroarch" in combined || "ppsspp" in combined || "dolphin" in combined ||
            "duckstation" in combined || "drastic" in combined || "melonds" in combined ||
            "fastemulator" in combined || "myboy" in combined || "my boy" in combined ||
            "citra" in combined || "azahar" in combined || "pizzaboy" in combined ||
            "lemuroid" in combined || "aethersx2" in combined || "nethersx2" in combined ||
            "snes9x" in combined || "mupen" in combined || "flycast" in combined ||
            "redream" in combined || "yuzu" in combined || "sudachi" in combined ||
            "psp/savedata" in combined
        if (isEmulator) return GameCategory.EMULATOR

        val hasAndroidDataHint = folderLabel.contains("android/data", ignoreCase = true) ||
            folderLabel.contains("android\\data", ignoreCase = true) ||
            folderLabel.contains("android%2fdata", ignoreCase = true) ||
            !packageHint.isNullOrBlank()
        if (hasAndroidDataHint) {
            return GameCategory.ANDROID
        }
        return raw
    }
}

@Keep
@IgnoreExtraProperties
data class CloudSaveFile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val gameId: String = "",
    val fileName: String = "",
    val relativePath: String = "",
    val fileExtension: String = "",
    val originalBytes: Long = 0L,
    val compressedBytes: Long = 0L,
    val sha256: String = "",
    val chunkCount: Long = 1L,
    val driveFileId: String? = null,
    val deviceId: String = "",
    val deviceName: String = "",
    val syncNote: String? = null,
    val localModifiedAtMs: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class SaveChunk(
    @DocumentId val id: String = "",
    val userId: String = "",
    val saveId: String = "",
    val chunkIndex: Long = 0L,
    val payloadBase64: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
)

data class LinkedFolder(
    val uriString: String,
    val displayName: String,
    val linkedAtMs: Long
) {
    val isSafTree: Boolean
        get() = !uriString.startsWith(EXPLORER_URI_PREFIX)

    val explorerPathHint: String
        get() = if (isSafTree) {
            ""
        } else {
            runCatching { android.net.Uri.parse(uriString).getQueryParameter("path").orEmpty() }
                .getOrDefault("")
        }

    val explorerPackageHint: String?
        get() = if (isSafTree) {
            null
        } else {
            runCatching {
                android.net.Uri.parse(uriString).getQueryParameter("pkg")?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }

    companion object {
        const val EXPLORER_URI_PREFIX = "explorer://"

        fun createExplorerUri(
            appTitle: String,
            pathHint: String,
            packageHint: String? = null
        ): String {
            val builder = android.net.Uri.Builder()
                .scheme("explorer")
                .authority("folder")
                .appendQueryParameter("app", appTitle.trim())
                .appendQueryParameter("path", pathHint.trim())
            if (!packageHint.isNullOrBlank()) {
                builder.appendQueryParameter("pkg", packageHint.trim())
            }
            return builder.build().toString()
        }
    }
}

data class DiscoveredSaveFile(
    val uriString: String,
    val fileName: String,
    val relativePath: String,
    val extension: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val sourceLabel: String,
    val inferredGameTitle: String,
    val inferredCategory: GameCategory,
    val packageHint: String? = null,
    val sha256: String? = null
)

data class KnownGameProfile(
    val title: String,
    val packageName: String,
    val category: GameCategory,
    val expectedSavePathHint: String,
    val isInstalled: Boolean = false,
    val hasGameFlag: Boolean = false,
    val isKnownProfile: Boolean = true
)

data class HiddenAppEntry(
    val packageName: String,
    val title: String,
    val hiddenAtMs: Long = 0L
)

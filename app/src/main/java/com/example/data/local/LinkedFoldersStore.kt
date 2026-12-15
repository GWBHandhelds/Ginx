package com.example.data.local

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.data.model.HiddenAppEntry
import com.example.data.model.LinkedFolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

private val Context.saveVaultDataStore by preferencesDataStore(name = "savevault_prefs")

class LinkedFoldersStore(private val context: Context) {

    private val deviceIdKey = stringPreferencesKey("device_id")
    private val linkedFoldersKey = stringSetPreferencesKey("linked_folders_v1")
    private val defaultExplorerPackageKey = stringPreferencesKey("default_explorer_package")
    private val defaultExplorerLabelKey = stringPreferencesKey("default_explorer_label")
    private val ginxHubTreeUriKey = stringPreferencesKey("ginx_hub_tree_uri")
    private val ginxHubRestoreModeKey = stringPreferencesKey("ginx_hub_restore_mode")
    private val explorerPromptDismissedKey = booleanPreferencesKey("explorer_prompt_dismissed")
    private val usageInstructionsDismissedKey = booleanPreferencesKey("usage_instructions_dismissed")
    private val hiddenAppsKey = stringSetPreferencesKey("hidden_apps_v1")
    private val saveGroupOverridesKey = stringSetPreferencesKey("save_group_overrides_v1")

    val linkedFoldersFlow: Flow<List<LinkedFolder>> = context.saveVaultDataStore.data.map { prefs ->
        val rawSet = prefs[linkedFoldersKey] ?: emptySet()
        rawSet.mapNotNull { entry ->
            val parts = entry.split(DELIMITER)
            if (parts.size >= 3) {
                LinkedFolder(
                    uriString = parts[0],
                    displayName = parts[1],
                    linkedAtMs = parts[2].toLongOrNull() ?: 0L
                )
            } else null
        }.sortedByDescending { it.linkedAtMs }
    }

    val defaultExplorerFlow: Flow<Pair<String, String>> = context.saveVaultDataStore.data.map { prefs ->
        val pkg = prefs[defaultExplorerPackageKey].orEmpty()
        val label = prefs[defaultExplorerLabelKey].orEmpty().ifBlank {
            when (pkg) {
                EXPLORER_SYSTEM_PICKER -> "System File Picker"
                "" -> "Ask Every Time"
                else -> pkg
            }
        }
        pkg to label
    }

    val ginxHubTreeUriFlow: Flow<String?> = context.saveVaultDataStore.data.map { prefs ->
        prefs[ginxHubTreeUriKey]?.takeIf { it.isNotBlank() }
    }

    val ginxHubRestoreModeFlow: Flow<String> = context.saveVaultDataStore.data.map { prefs ->
        prefs[ginxHubRestoreModeKey]?.takeIf {
            it == RESTORE_MODE_SMART_FALLBACK || it == RESTORE_MODE_HUB_ONLY
        } ?: RESTORE_MODE_SMART_FALLBACK
    }

    val explorerPromptDismissedFlow: Flow<Boolean> = context.saveVaultDataStore.data.map { prefs ->
        prefs[explorerPromptDismissedKey] ?: false
    }

    val usageInstructionsDismissedFlow: Flow<Boolean> = context.saveVaultDataStore.data.map { prefs ->
        prefs[usageInstructionsDismissedKey] ?: false
    }

    data class SaveGroupOverride(
        val customTitle: String,
        val customCategoryName: String? = null
    )

    val saveGroupOverridesFlow: Flow<Map<String, SaveGroupOverride>> = context.saveVaultDataStore.data.map { prefs ->
        val rawSet = prefs[saveGroupOverridesKey] ?: emptySet()
        val result = LinkedHashMap<String, SaveGroupOverride>()
        for (entry in rawSet) {
            val parts = entry.split(DELIMITER)
            val key = parts.getOrNull(0)?.trim().orEmpty()
            val title = parts.getOrNull(1)?.trim().orEmpty()
            val category = parts.getOrNull(2)?.trim()?.takeIf { it.isNotBlank() }
            if (key.isNotBlank() && title.isNotBlank()) {
                result[key] = SaveGroupOverride(customTitle = title, customCategoryName = category)
            }
        }
        result
    }

    val hiddenAppsFlow: Flow<List<HiddenAppEntry>> = context.saveVaultDataStore.data.map { prefs ->
        val rawSet = prefs[hiddenAppsKey] ?: emptySet()
        rawSet.mapNotNull { entry ->
            val parts = entry.split(DELIMITER)
            val pkg = parts.getOrNull(0)?.trim().orEmpty()
            if (pkg.isNotBlank()) {
                HiddenAppEntry(
                    packageName = pkg,
                    title = parts.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() } ?: pkg,
                    hiddenAtMs = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                )
            } else null
        }.sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    suspend fun setDefaultExplorer(packageName: String, label: String) {
        context.saveVaultDataStore.edit { prefs ->
            prefs[defaultExplorerPackageKey] = packageName
            prefs[defaultExplorerLabelKey] = label
            if (packageName.isNotBlank()) {
                prefs[explorerPromptDismissedKey] = true
            }
        }
    }

    suspend fun setExplorerPromptDismissed(dismissed: Boolean) {
        context.saveVaultDataStore.edit { prefs ->
            prefs[explorerPromptDismissedKey] = dismissed
        }
    }

    suspend fun setUsageInstructionsDismissed(dismissed: Boolean) {
        context.saveVaultDataStore.edit { prefs ->
            prefs[usageInstructionsDismissedKey] = dismissed
        }
    }

    suspend fun setGinxHubTreeUri(uriString: String?) {
        context.saveVaultDataStore.edit { prefs ->
            if (uriString.isNullOrBlank()) {
                prefs.remove(ginxHubTreeUriKey)
            } else {
                prefs[ginxHubTreeUriKey] = uriString
            }
        }
    }

    suspend fun setGinxHubRestoreMode(mode: String) {
        val safeMode = if (mode == RESTORE_MODE_HUB_ONLY) {
            RESTORE_MODE_HUB_ONLY
        } else {
            RESTORE_MODE_SMART_FALLBACK
        }
        context.saveVaultDataStore.edit { prefs ->
            prefs[ginxHubRestoreModeKey] = safeMode
        }
    }

    data class DeviceIdResolution(
        val deviceId: String,
        val migratedFromLegacyId: String? = null
    )

    suspend fun getOrCreateDeviceId(): String {
        return resolveDeviceId().deviceId
    }

    @SuppressLint("HardwareIds")
    suspend fun resolveDeviceId(): DeviceIdResolution {
        val prefs = context.saveVaultDataStore.data.first()
        val existing = prefs[deviceIdKey]
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim().orEmpty()

        val hardwareId = if (androidId.isNotBlank() && androidId != "9774d56d682e549c") {
            "hw_" + sha256Hex(androidId).take(16)
        } else {
            null
        }

        if (hardwareId != null) {
            if (existing == hardwareId) {
                return DeviceIdResolution(deviceId = hardwareId)
            }
            context.saveVaultDataStore.edit { mutablePrefs ->
                mutablePrefs[deviceIdKey] = hardwareId
            }
            val legacyId = existing?.takeIf { it.isNotBlank() && it != hardwareId }
            return DeviceIdResolution(deviceId = hardwareId, migratedFromLegacyId = legacyId)
        }

        if (!existing.isNullOrBlank()) {
            return DeviceIdResolution(deviceId = existing)
        }
        val generated = "dev_" + UUID.randomUUID().toString().replace("-", "").take(16)
        context.saveVaultDataStore.edit { mutablePrefs ->
            mutablePrefs[deviceIdKey] = generated
        }
        return DeviceIdResolution(deviceId = generated)
    }

    private fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    suspend fun addLinkedFolder(uriString: String, displayName: String) {
        val sanitizedName = displayName.replace(DELIMITER, " ").ifBlank { "Game Folder" }
        val now = System.currentTimeMillis()
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[linkedFoldersKey] ?: emptySet()).toMutableSet()
            current.removeAll { it.startsWith("$uriString$DELIMITER") }
            current.add("$uriString$DELIMITER$sanitizedName$DELIMITER$now")
            prefs[linkedFoldersKey] = current
        }
    }

    suspend fun removeLinkedFolder(uriString: String) {
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[linkedFoldersKey] ?: emptySet()).toMutableSet()
            current.removeAll { it.startsWith("$uriString$DELIMITER") }
            prefs[linkedFoldersKey] = current
        }
    }

    suspend fun renameLinkedFolder(uriString: String, newDisplayName: String) {
        val sanitizedName = newDisplayName.replace(DELIMITER, " ").trim().take(100)
        if (sanitizedName.isBlank()) return
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[linkedFoldersKey] ?: emptySet()).toMutableSet()
            val existing = current.firstOrNull { it.startsWith("$uriString$DELIMITER") } ?: return@edit
            val existingTs = existing.split(DELIMITER).getOrNull(2)?.toLongOrNull()
                ?: System.currentTimeMillis()
            current.removeAll { it.startsWith("$uriString$DELIMITER") }
            current.add("$uriString$DELIMITER$sanitizedName$DELIMITER$existingTs")
            prefs[linkedFoldersKey] = current
        }
    }

    suspend fun setSaveGroupOverrides(entries: Map<String, SaveGroupOverride>) {
        if (entries.isEmpty()) return
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[saveGroupOverridesKey] ?: emptySet()).toMutableSet()
            for ((rawKey, value) in entries) {
                val safeKey = rawKey.trim().replace(DELIMITER, " ")
                val safeTitle = value.customTitle.trim().replace(DELIMITER, " ").take(100)
                if (safeKey.isBlank() || safeTitle.isBlank()) continue
                val safeCat = value.customCategoryName?.trim()?.replace(DELIMITER, "").orEmpty()
                current.removeAll { it.startsWith("$safeKey$DELIMITER") }
                current.add("$safeKey$DELIMITER$safeTitle$DELIMITER$safeCat")
            }
            prefs[saveGroupOverridesKey] = current
        }
    }

    suspend fun removeSaveGroupOverrides(keysToRemove: Collection<String>) {
        if (keysToRemove.isEmpty()) return
        val cleanKeys = keysToRemove.map { it.trim().replace(DELIMITER, " ") }.filter { it.isNotBlank() }.toSet()
        if (cleanKeys.isEmpty()) return
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[saveGroupOverridesKey] ?: emptySet()).toMutableSet()
            current.removeAll { entry ->
                val key = entry.substringBefore(DELIMITER)
                key in cleanKeys
            }
            prefs[saveGroupOverridesKey] = current
        }
    }

    suspend fun hideApp(packageName: String, title: String) {
        val cleanPkg = packageName.trim().replace(DELIMITER, "")
        if (cleanPkg.isBlank()) return
        val sanitizedTitle = title.trim().replace(DELIMITER, " ").ifBlank { cleanPkg }
        val now = System.currentTimeMillis()
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[hiddenAppsKey] ?: emptySet()).toMutableSet()
            current.removeAll { it.startsWith("$cleanPkg$DELIMITER") }
            current.add("$cleanPkg$DELIMITER$sanitizedTitle$DELIMITER$now")
            prefs[hiddenAppsKey] = current
        }
    }

    suspend fun unhideApp(packageName: String) {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isBlank()) return
        context.saveVaultDataStore.edit { prefs ->
            val current = (prefs[hiddenAppsKey] ?: emptySet()).toMutableSet()
            current.removeAll { it.startsWith("$cleanPkg$DELIMITER") }
            prefs[hiddenAppsKey] = current
        }
    }

    suspend fun unhideAllApps() {
        context.saveVaultDataStore.edit { prefs ->
            prefs.remove(hiddenAppsKey)
        }
    }

    companion object {
        private const val DELIMITER = "|||"
        const val EXPLORER_ASK = ""
        const val EXPLORER_SYSTEM_PICKER = "system_picker"
        const val RESTORE_MODE_SMART_FALLBACK = "fallback"
        const val RESTORE_MODE_HUB_ONLY = "always"
    }
}

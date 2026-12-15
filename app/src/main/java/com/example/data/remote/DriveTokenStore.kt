package com.example.data.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class PersistedDriveSession(
    val uid: String,
    val accessToken: String,
    val expiresAtMs: Long,
    val refreshToken: String = ""
)

internal class DriveTokenStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadSession(uid: String): PersistedDriveSession? {
        if (uid.isBlank()) return null
        val rawEncrypted = prefs.getString(KEY_ENCRYPTED_SESSION, null) ?: return null
        return try {
            val envelope = JSONObject(rawEncrypted)
            val iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP)
            val cipherBytes = Base64.decode(envelope.getString("data"), Base64.NO_WRAP)
            val secretKey = getOrCreateKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plainJson = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
            val payload = JSONObject(plainJson)
            val storedUid = payload.optString("uid")
            val token = payload.optString("token")
            val expiresAtMs = payload.optLong("expiresAtMs", 0L)
            val refreshToken = payload.optString("refreshToken", "")
            val hasValidAccess = token.isNotBlank() && expiresAtMs > System.currentTimeMillis()
            val hasRefresh = refreshToken.isNotBlank()
            if (storedUid != uid || (!hasValidAccess && !hasRefresh)) {
                null
            } else {
                PersistedDriveSession(
                    uid = storedUid,
                    accessToken = if (hasValidAccess) token else "",
                    expiresAtMs = if (hasValidAccess) expiresAtMs else 0L,
                    refreshToken = refreshToken
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read persisted Drive session; clearing", e)
            clearSession()
            null
        }
    }

    fun saveSession(
        uid: String,
        accessToken: String,
        expiresAtMs: Long,
        refreshToken: String? = null
    ) {
        if (uid.isBlank()) return
        val existingRefresh = if (refreshToken == null) {
            loadSession(uid)?.refreshToken.orEmpty()
        } else {
            refreshToken.trim()
        }
        if (accessToken.isBlank() && existingRefresh.isBlank()) return
        try {
            val secretKey = getOrCreateKey() ?: return
            val payload = JSONObject().apply {
                put("uid", uid)
                put("token", accessToken)
                put("expiresAtMs", expiresAtMs)
                put("refreshToken", existingRefresh)
            }.toString()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
            val envelope = JSONObject().apply {
                put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                put("data", Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
            }.toString()
            prefs.edit().putString(KEY_ENCRYPTED_SESSION, envelope).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Unable to persist encrypted Drive session", e)
        }
    }

    fun clearAccessTokenOnly(uid: String) {
        val existing = loadSession(uid)
        val refresh = existing?.refreshToken.orEmpty()
        if (refresh.isNotBlank()) {
            saveSession(uid = uid, accessToken = "", expiresAtMs = 0L, refreshToken = refresh)
        } else {
            clearSession()
        }
    }

    fun clearSession() {
        prefs.edit().remove(KEY_ENCRYPTED_SESSION).apply()
    }

    fun isIdentityApiUnavailable(): Boolean {
        val recordedGms = prefs.getLong(KEY_IDENTITY_UNAVAILABLE_GMS_VERSION, -1L)
        if (recordedGms <= 0L) return false
        val currentGms = currentGmsVersionCode()
        if (currentGms > 0L && currentGms != recordedGms) {
            prefs.edit().remove(KEY_IDENTITY_UNAVAILABLE_GMS_VERSION).apply()
            return false
        }
        return true
    }

    fun markIdentityApiUnavailable(unavailable: Boolean) {
        if (!unavailable) {
            prefs.edit().remove(KEY_IDENTITY_UNAVAILABLE_GMS_VERSION).apply()
            return
        }
        val gmsVer = currentGmsVersionCode().coerceAtLeast(1L)
        prefs.edit().putLong(KEY_IDENTITY_UNAVAILABLE_GMS_VERSION, gmsVer).apply()
    }

    private fun currentGmsVersionCode(): Long {
        return runCatching {
            val info = appContext.packageManager.getPackageInfo("com.google.android.gms", 0)
            PackageInfoCompat.getLongVersionCode(info)
        }.getOrDefault(-1L)
    }

    private fun getOrCreateKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES,
                ANDROID_KEYSTORE
            )
            keyGenerator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            keyGenerator.generateKey()
        } catch (e: Exception) {
            Log.w(TAG, "AndroidKeyStore key unavailable", e)
            null
        }
    }

    companion object {
        private const val TAG = "DriveTokenStore"
        private const val PREFS_NAME = "ginx_drive_session_v2"
        private const val KEY_ENCRYPTED_SESSION = "encrypted_session"
        private const val KEY_IDENTITY_UNAVAILABLE_GMS_VERSION = "identity_unavailable_gms_version"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "ginx_drive_token_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
    }
}

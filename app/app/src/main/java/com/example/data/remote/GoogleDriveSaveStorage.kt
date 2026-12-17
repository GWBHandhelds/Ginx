package com.example.data.remote

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.util.Log
import com.example.data.local.SaveFileScanner
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.TimeUnit

class DriveConsentRequiredException(
    val intentSender: IntentSender? = null,
    val activityIntent: Intent? = null,
    val useFirebaseWebOAuth: Boolean = false
) : Exception("Google Drive permission required to sync or restore your save files.")

sealed interface DriveConsentOutcome {
    data object Granted : DriveConsentOutcome
    data object Cancelled : DriveConsentOutcome
    data class FallbackToWebOAuth(val reason: String) : DriveConsentOutcome
}

@Suppress("DEPRECATION")
class GoogleDriveSaveStorage(
    private val context: Context
) {
    private val appContext = context.applicationContext
    private val tokenStore = DriveTokenStore(appContext)
    private var currentActivityRef: WeakReference<Activity?> = WeakReference(null)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()

    private val tokenMutex = Mutex()

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenUid: String? = null

    @Volatile
    private var cachedTokenExpiresAtMs: Long = 0L

    @Volatile
    private var forceLegacyAuthFlow: Boolean = tokenStore.isIdentityApiUnavailable()

    @Volatile
    private var forceBrowserOAuthFlow: Boolean = false

    @Volatile
    private var directRecoveryLaunched: Boolean = false

    @Volatile
    private var directAccountTokenFailed: Boolean = false

    fun setCurrentActivity(activity: Activity?) {
        currentActivityRef = WeakReference(activity)
    }

    private fun authContext(): Context {
        val act = currentActivityRef.get()
        return if (act != null && !act.isFinishing && !act.isDestroyed) act else appContext
    }

    private fun currentUid(): String? = Firebase.auth.currentUser?.uid

    private fun loadValidCachedOrPersistedAccessToken(): String? {
        val uid = currentUid() ?: return null
        val now = System.currentTimeMillis()
        val memToken = cachedToken
        if (!memToken.isNullOrBlank() && cachedTokenUid == uid && now < cachedTokenExpiresAtMs) {
            return memToken
        }
        val persisted = tokenStore.loadSession(uid) ?: return null
        if (persisted.accessToken.isBlank() || persisted.expiresAtMs <= now) {
            return null
        }
        cachedToken = persisted.accessToken
        cachedTokenUid = persisted.uid
        cachedTokenExpiresAtMs = persisted.expiresAtMs
        return persisted.accessToken
    }

    private fun cacheAndPersistToken(
        token: String,
        expiresInSec: Long = DEFAULT_EXPIRES_IN_SEC,
        refreshToken: String? = null
    ) {
        val clean = token.trim()
        if (clean.isBlank()) return
        directRecoveryLaunched = false
        directAccountTokenFailed = false
        val uid = currentUid()
        val ttlMs = ((expiresInSec - 300L).coerceAtLeast(60L)) * 1000L
        val expiresAt = System.currentTimeMillis() + ttlMs
        cachedToken = clean
        cachedTokenUid = uid
        cachedTokenExpiresAtMs = expiresAt
        if (!uid.isNullOrBlank()) {
            tokenStore.saveSession(
                uid = uid,
                accessToken = clean,
                expiresAtMs = expiresAt,
                refreshToken = refreshToken
            )
        }
    }

    private fun markIdentityUnavailable() {
        val act = currentActivityRef.get()
        if (act != null && !act.isFinishing && !act.isDestroyed) {
            forceLegacyAuthFlow = true
            tokenStore.markIdentityApiUnavailable(true)
        }
    }

    fun clearPersistedSession() {
        cachedToken = null
        cachedTokenUid = null
        cachedTokenExpiresAtMs = 0L
        forceBrowserOAuthFlow = false
        directRecoveryLaunched = false
        directAccountTokenFailed = false
        tokenStore.clearSession()
    }

    suspend fun ensureAuthorized(): String {
        return getAccessToken(forceRefresh = false)
    }

    suspend fun isAuthorizedSilently(): Boolean {
        if (loadValidCachedOrPersistedAccessToken() != null) {
            return true
        }
        if (forceBrowserOAuthFlow) return false

        if (!forceLegacyAuthFlow) {
            try {
                val result = requestIdentityAuthorization(allowAccountHint = true)
                if (!result.hasResolution() && !result.accessToken.isNullOrBlank()) {
                    cacheAndPersistToken(result.accessToken!!)
                    return true
                }
                if (result.hasResolution()) {
                    return false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "Silent Identity Drive auth unavailable (${e.statusCode}): ${e.message}")
                if (shouldSwitchToLegacyFlow(e.statusCode)) {
                    markIdentityUnavailable()
                } else {
                    return false
                }
            } catch (e: Exception) {
                Log.w(TAG, "Silent Identity Drive auth failed: ${e.message}")
                markIdentityUnavailable()
            }
        }

        return tryGetLegacyTokenSilently(forceRefresh = false) != null
    }

    fun evaluateActivityConsentResult(granted: Boolean, data: Intent?): DriveConsentOutcome {
        if (!forceLegacyAuthFlow && data != null) {
            try {
                val result = Identity.getAuthorizationClient(authContext())
                    .getAuthorizationResultFromIntent(data)
                val token = result.accessToken?.takeIf { it.isNotBlank() }
                if (token != null) {
                    cacheAndPersistToken(token)
                    return DriveConsentOutcome.Granted
                }
                if (result.grantedScopes.any { it == DRIVE_APPDATA_SCOPE }) {
                    return DriveConsentOutcome.Granted
                }
            } catch (e: ApiException) {
                if (e.statusCode == CommonStatusCodes.CANCELED) {
                    return DriveConsentOutcome.Cancelled
                }
                Log.w(TAG, "Identity getAuthorizationResultFromIntent failed (${e.statusCode})", e)
                if (shouldSwitchToLegacyFlow(e.statusCode) && !granted) {
                    markIdentityUnavailable()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Identity result parsing skipped: ${e.message}")
            }
        }

        if (data != null && (data.hasExtra("googleSignInAccount") || data.hasExtra("googleSignInStatus"))) {
            return try {
                val account = GoogleSignIn.getSignedInAccountFromIntent(data)
                    .getResult(ApiException::class.java)
                if (GoogleSignIn.hasPermissions(account, Scope(DRIVE_APPDATA_SCOPE))) {
                    DriveConsentOutcome.Granted
                } else if (granted) {
                    DriveConsentOutcome.Granted
                } else {
                    DriveConsentOutcome.Cancelled
                }
            } catch (e: ApiException) {
                if (e.statusCode == GoogleSignInStatusCodes.SIGN_IN_CANCELLED ||
                    e.statusCode == CommonStatusCodes.CANCELED
                ) {
                    DriveConsentOutcome.Cancelled
                } else {
                    Log.w(TAG, "Legacy GoogleSignIn Drive consent failed (${e.statusCode}); using browser OAuth fallback", e)
                    forceBrowserOAuthFlow = true
                    DriveConsentOutcome.FallbackToWebOAuth(
                        "Google Play Services authorization error (${e.statusCode})"
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Legacy GoogleSignIn result error; using browser OAuth fallback", e)
                forceBrowserOAuthFlow = true
                DriveConsentOutcome.FallbackToWebOAuth(e.localizedMessage ?: "Google Sign-In failed")
            }
        }

        return if (granted) {
            DriveConsentOutcome.Granted
        } else {
            directRecoveryLaunched = false
            DriveConsentOutcome.Cancelled
        }
    }

    fun handleAuthorizationResult(data: Intent?): Boolean {
        return evaluateActivityConsentResult(granted = data != null, data = data) == DriveConsentOutcome.Granted
    }

    fun setWebOAuthAccessToken(token: String) {
        cacheAndPersistToken(token)
    }

    fun markUseWebOAuthFallback() {
        forceBrowserOAuthFlow = true
    }

    fun invalidateToken() {
        cachedToken = null
        cachedTokenUid = null
        cachedTokenExpiresAtMs = 0L
        val uid = currentUid()
        if (!uid.isNullOrBlank()) {
            tokenStore.clearAccessTokenOnly(uid)
        } else {
            tokenStore.clearSession()
        }
    }

    suspend fun uploadCompressedSave(
        gameId: String,
        fileName: String,
        sha256: String,
        compressedBytes: ByteArray
    ): Result<String> {
        return try {
            val driveFileId = executeWithTokenRetry { token ->
                val safeName = fileName
                    .replace(Regex("[^a-zA-Z0-9._\\-]"), "_")
                    .take(40)
                    .ifBlank { "save" }
                val metadataJson = JSONObject().apply {
                    put("name", "${gameId.take(40)}_${sha256.take(12)}_${safeName}.ginx")
                    put("parents", JSONArray().put("appDataFolder"))
                    put("mimeType", "application/gzip")
                    put(
                        "appProperties",
                        JSONObject().apply {
                            put("gameId", gameId.take(100))
                            put("sha256", sha256)
                        }
                    )
                }.toString()

                val boundary = "ginx_drive_${UUID.randomUUID().toString().replace("-", "")}"
                val multipartBytes = ByteArrayOutputStream(
                    metadataJson.length + compressedBytes.size + 256
                ).apply {
                    write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                    write("Content-Type: application/json; charset=UTF-8\r\n\r\n".toByteArray(Charsets.UTF_8))
                    write(metadataJson.toByteArray(Charsets.UTF_8))
                    write("\r\n--$boundary\r\n".toByteArray(Charsets.UTF_8))
                    write("Content-Type: application/gzip\r\n\r\n".toByteArray(Charsets.UTF_8))
                    write(compressedBytes)
                    write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                }.toByteArray()

                val request = Request.Builder()
                    .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
                    .header("Authorization", "Bearer $token")
                    .post(
                        multipartBytes.toRequestBody(
                            "multipart/related; boundary=$boundary".toMediaType()
                        )
                    )
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (response.code == 401) {
                        throw UnauthorizedDriveException()
                    }
                    if (!response.isSuccessful) {
                        val apiMessage = parseDriveErrorMessage(bodyStr)
                        error("Google Drive upload failed (${response.code}): $apiMessage")
                    }
                    val id = JSONObject(bodyStr).optString("id").trim()
                    if (id.isBlank()) {
                        error("Google Drive upload succeeded without returning a file ID.")
                    }
                    id
                }
            }
            Result.success(driveFileId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveConsentRequiredException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.w(TAG, "Google Drive upload failed for $fileName", e)
            Result.failure(e)
        }
    }

    suspend fun downloadCompressedSave(driveFileId: String): Result<ByteArray> {
        return try {
            val cleanId = driveFileId.trim()
            require(cleanId.isNotBlank()) { "Missing Google Drive file ID." }
            val bytes = executeWithTokenRetry { token ->
                val url = "https://www.googleapis.com/drive/v3/files/${Uri.encode(cleanId)}?alt=media"
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (response.code == 401) {
                        throw UnauthorizedDriveException()
                    }
                    if (!response.isSuccessful) {
                        val bodyStr = response.body?.string().orEmpty()
                        val apiMessage = parseDriveErrorMessage(bodyStr)
                        error("Google Drive download failed (${response.code}): $apiMessage")
                    }
                    val raw = response.body?.bytes()
                        ?: error("Empty Google Drive response body.")
                    if (raw.size > SaveFileScanner.MAX_COMPRESSED_BYTES + 4096) {
                        error("Google Drive save payload exceeds maximum allowed size.")
                    }
                    raw
                }
            }
            Result.success(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DriveConsentRequiredException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.w(TAG, "Google Drive download failed for $driveFileId", e)
            Result.failure(e)
        }
    }

    suspend fun deleteFileBestEffort(driveFileId: String) {
        val cleanId = driveFileId.trim()
        if (cleanId.isBlank()) return
        try {
            val token = tryGetAccessTokenSilently() ?: return
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("https://www.googleapis.com/drive/v3/files/${Uri.encode(cleanId)}")
                    .header("Authorization", "Bearer $token")
                    .delete()
                    .build()
                httpClient.newCall(request).execute().close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Best-effort Drive delete skipped for $cleanId: ${e.message}")
        }
    }

    private suspend fun tryGetAccessTokenSilently(): String? {
        loadValidCachedOrPersistedAccessToken()?.let { return it }
        if (forceBrowserOAuthFlow) return null

        if (!forceLegacyAuthFlow) {
            try {
                val result = requestIdentityAuthorization(allowAccountHint = true)
                if (!result.hasResolution()) {
                    val token = result.accessToken?.takeIf { it.isNotBlank() }
                    if (token != null) {
                        cacheAndPersistToken(token)
                        return token
                    }
                } else {
                    return null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Silent Identity token unavailable: ${e.message}")
            }
        }

        return tryGetLegacyTokenSilently(forceRefresh = false)
    }

    private suspend fun <T> executeWithTokenRetry(block: (token: String) -> T): T {
        val token = getAccessToken(forceRefresh = false)
        return try {
            withContext(Dispatchers.IO) { block(token) }
        } catch (_: UnauthorizedDriveException) {
            val previous = cachedToken
            invalidateToken()
            if (forceLegacyAuthFlow && !previous.isNullOrBlank()) {
                withContext(Dispatchers.IO) {
                    runCatching { GoogleAuthUtil.clearToken(appContext, previous) }
                }
            }
            val refreshed = getAccessToken(forceRefresh = true)
            withContext(Dispatchers.IO) { block(refreshed) }
        }
    }

    private suspend fun getAccessToken(forceRefresh: Boolean): String = tokenMutex.withLock {
        if (!forceRefresh) {
            loadValidCachedOrPersistedAccessToken()?.let { return@withLock it }
        }

        val existing = cachedToken

        if (forceBrowserOAuthFlow) {
            throw createBrowserConsentException()
        }

        if (!forceLegacyAuthFlow) {
            try {
                val result = try {
                    requestIdentityAuthorization(allowAccountHint = true)
                } catch (e: ApiException) {
                    if (shouldSwitchToLegacyFlow(e.statusCode)) {
                        throw e
                    }
                    Log.w(TAG, "Drive auth with account hint failed (${e.statusCode}); retrying without hint", e)
                    requestIdentityAuthorization(allowAccountHint = false)
                }

                if (result.hasResolution()) {
                    val pendingIntent = result.pendingIntent
                        ?: error("Google Drive consent is required, but no authorization prompt was returned.")
                    throw DriveConsentRequiredException(intentSender = pendingIntent.intentSender)
                }

                val token = result.accessToken?.takeIf { it.isNotBlank() }
                if (token != null) {
                    cacheAndPersistToken(token)
                    return@withLock token
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: DriveConsentRequiredException) {
                throw e
            } catch (e: ApiException) {
                Log.w(TAG, "Identity AuthorizationClient unavailable (${e.statusCode}: ${e.message}); falling back to Play Services account auth", e)
                markIdentityUnavailable()
            } catch (e: Exception) {
                Log.w(TAG, "Identity AuthorizationClient failed (${e.message}); falling back to Play Services account auth", e)
                markIdentityUnavailable()
            }
        }

        return@withLock getLegacyAccessToken(forceRefresh = forceRefresh, staleToken = existing)
    }

    private suspend fun getLegacyAccessToken(
        forceRefresh: Boolean,
        staleToken: String?
    ): String {
        val ctx = authContext()
        val userEmail = Firebase.auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }

        // Direct Play Services Account token request: avoids GoogleSignInApi failure modes while
        // still returning native Play Services tokens that auto-refresh silently without Chrome.
        if (userEmail != null && !directAccountTokenFailed) {
            try {
                val account = Account(userEmail, "com.google")
                val token = withContext(Dispatchers.IO) {
                    if (forceRefresh && !staleToken.isNullOrBlank()) {
                        runCatching { GoogleAuthUtil.clearToken(appContext, staleToken) }
                    }
                    GoogleAuthUtil.getToken(ctx, account, "oauth2:$DRIVE_APPDATA_SCOPE")
                }
                if (token.isNotBlank()) {
                    cacheAndPersistToken(token)
                    return token
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UserRecoverableAuthException) {
                val recoveryIntent = e.intent
                if (!directRecoveryLaunched && recoveryIntent != null) {
                    directRecoveryLaunched = true
                    throw DriveConsentRequiredException(activityIntent = recoveryIntent)
                }
                Log.w(TAG, "Direct GoogleAuthUtil recovery unavailable or already attempted", e)
                directAccountTokenFailed = true
            } catch (e: Exception) {
                Log.w(TAG, "Direct GoogleAuthUtil.getToken failed (${e.message}); trying GoogleSignIn", e)
                directAccountTokenFailed = true
            }
        }

        val gsoWithHint = buildLegacyDriveGso(includeAccountHint = true)
        val signInClient = try {
            GoogleSignIn.getClient(ctx, gsoWithHint)
        } catch (e: Exception) {
            Log.w(TAG, "Legacy GoogleSignIn client unavailable; switching to Firebase web OAuth", e)
            throw createBrowserConsentException()
        }

        val authorizedAccount = resolveLegacyAuthorizedAccount(ctx, signInClient)
            ?: throw DriveConsentRequiredException(activityIntent = signInClient.signInIntent)

        val account = authorizedAccount.account
            ?: userEmail?.let { Account(it, "com.google") }
            ?: throw DriveConsentRequiredException(activityIntent = signInClient.signInIntent)

        return try {
            val token = withContext(Dispatchers.IO) {
                if (forceRefresh && !staleToken.isNullOrBlank()) {
                    runCatching { GoogleAuthUtil.clearToken(appContext, staleToken) }
                }
                GoogleAuthUtil.getToken(ctx, account, "oauth2:$DRIVE_APPDATA_SCOPE")
            }
            if (token.isBlank()) {
                error("Empty OAuth token returned by Google Play Services.")
            }
            cacheAndPersistToken(token)
            token
        } catch (e: CancellationException) {
            throw e
        } catch (e: UserRecoverableAuthException) {
            val recoveryIntent = e.intent
            if (recoveryIntent != null) {
                throw DriveConsentRequiredException(activityIntent = recoveryIntent)
            }
            throw createBrowserConsentException()
        } catch (e: Exception) {
            Log.w(TAG, "GoogleAuthUtil.getToken failed (${e.message}); falling back to Firebase web OAuth", e)
            throw createBrowserConsentException()
        }
    }

    private suspend fun tryGetLegacyTokenSilently(forceRefresh: Boolean): String? {
        val ctx = authContext()
        val userEmail = Firebase.auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }

        if (userEmail != null && !directAccountTokenFailed) {
            val directToken = try {
                withContext(Dispatchers.IO) {
                    if (forceRefresh && !cachedToken.isNullOrBlank()) {
                        runCatching { GoogleAuthUtil.clearToken(appContext, cachedToken!!) }
                    }
                    GoogleAuthUtil.getToken(
                        ctx,
                        Account(userEmail, "com.google"),
                        "oauth2:$DRIVE_APPDATA_SCOPE"
                    )
                }.takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (directToken != null) {
                cacheAndPersistToken(directToken)
                return directToken
            }
        }

        return try {
            val gso = buildLegacyDriveGso(includeAccountHint = true)
            val signInClient = GoogleSignIn.getClient(ctx, gso)
            val authorizedAccount = resolveLegacyAuthorizedAccount(ctx, signInClient) ?: return null
            val account = authorizedAccount.account
                ?: userEmail?.let { Account(it, "com.google") }
                ?: return null
            val token = withContext(Dispatchers.IO) {
                if (forceRefresh && !cachedToken.isNullOrBlank()) {
                    runCatching { GoogleAuthUtil.clearToken(appContext, cachedToken!!) }
                }
                GoogleAuthUtil.getToken(ctx, account, "oauth2:$DRIVE_APPDATA_SCOPE")
            }
            if (token.isNotBlank()) {
                cacheAndPersistToken(token)
                token
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveLegacyAuthorizedAccount(
        ctx: Context,
        signInClient: com.google.android.gms.auth.api.signin.GoogleSignInClient
    ): GoogleSignInAccount? {
        val driveScope = Scope(DRIVE_APPDATA_SCOPE)
        val expectedEmail = Firebase.auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }

        val lastAccount = runCatching { GoogleSignIn.getLastSignedInAccount(ctx) }.getOrNull()
        if (lastAccount != null &&
            GoogleSignIn.hasPermissions(lastAccount, driveScope) &&
            (expectedEmail == null || lastAccount.email.isNullOrBlank() ||
                lastAccount.email.equals(expectedEmail, ignoreCase = true))
        ) {
            return lastAccount
        }

        val silentWithHint = try {
            signInClient.silentSignIn().await()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (silentWithHint != null && GoogleSignIn.hasPermissions(silentWithHint, driveScope)) {
            return silentWithHint
        }

        if (expectedEmail != null) {
            val silentNoHint = try {
                GoogleSignIn.getClient(ctx, buildLegacyDriveGso(includeAccountHint = false))
                    .silentSignIn()
                    .await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (silentNoHint != null && GoogleSignIn.hasPermissions(silentNoHint, driveScope)) {
                return silentNoHint
            }
        }
        return null
    }

    private fun buildLegacyDriveGso(includeAccountHint: Boolean): GoogleSignInOptions {
        val builder = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_APPDATA_SCOPE))
        if (includeAccountHint) {
            val email = Firebase.auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }
            if (email != null) {
                builder.setAccountName(email)
            }
        }
        return builder.build()
    }

    private fun createBrowserConsentException(): DriveConsentRequiredException {
        forceBrowserOAuthFlow = true
        return DriveConsentRequiredException(useFirebaseWebOAuth = true)
    }

    private fun shouldSwitchToLegacyFlow(statusCode: Int): Boolean = when (statusCode) {
        CommonStatusCodes.API_NOT_CONNECTED,
        CommonStatusCodes.DEVELOPER_ERROR,
        CommonStatusCodes.INTERNAL_ERROR,
        ConnectionResult.API_UNAVAILABLE,
        ConnectionResult.SERVICE_MISSING,
        ConnectionResult.SERVICE_DISABLED,
        ConnectionResult.SERVICE_INVALID,
        ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED -> true
        else -> false
    }

    private suspend fun requestIdentityAuthorization(
        allowAccountHint: Boolean
    ): com.google.android.gms.auth.api.identity.AuthorizationResult {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_APPDATA_SCOPE)))
        if (allowAccountHint) {
            val email = Firebase.auth.currentUser?.email?.trim()?.takeIf { it.isNotBlank() }
            if (email != null) {
                builder.setAccount(Account(email, "com.google"))
            }
        }
        return Identity.getAuthorizationClient(authContext())
            .authorize(builder.build())
            .await()
    }

    private fun parseDriveErrorMessage(body: String): String {
        if (body.isBlank()) return "Unknown error"
        return runCatching {
            JSONObject(body)
                .optJSONObject("error")
                ?.optString("message")
                ?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: body.take(180)
    }

    private class UnauthorizedDriveException : Exception()

    companion object {
        private const val TAG = "GoogleDriveSaveStorage"
        private const val DEFAULT_EXPIRES_IN_SEC = 3600L
        const val DRIVE_APPDATA_SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    }
}

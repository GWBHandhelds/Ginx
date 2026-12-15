package com.example.ui.auth

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential.Companion.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
import com.google.firebase.Firebase
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.OAuthProvider
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

fun attemptAutoSignIn(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onUnauthenticated: () -> Unit,
    scope: CoroutineScope
) {
    if (Firebase.auth.currentUser != null) {
        onAuthSuccess()
        return
    }
    val clientId = resolveDefaultWebClientId(context) ?: run {
        onUnauthenticated()
        return
    }
    val googleIdOption = GetGoogleIdOption.Builder()
        .setFilterByAuthorizedAccounts(true)
        .setServerClientId(clientId)
        .setAutoSelectEnabled(true)
        .build()
    val request = GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()

    scope.launch {
        try {
            val cred = credentialManager.getCredential(context, request).credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                onAuthSuccess()
            } else {
                onUnauthenticated()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            onUnauthenticated()
        }
    }
}

@Composable
fun GoogleSignInButton(
    onAuthSuccess: () -> Unit,
    onAuthError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    val credentialManager = remember(activity, context) {
        CredentialManager.create(activity ?: context)
    }
    var isLoading by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val pendingTask = Firebase.auth.pendingAuthResult
        if (pendingTask != null) {
            isLoading = true
            try {
                pendingTask.await()
                isLoading = false
                onAuthSuccess()
            } catch (e: CancellationException) {
                isLoading = false
                throw e
            } catch (e: Exception) {
                Log.w("Auth", "Pending OAuth sign-in result failed: ${e.message}", e)
                isLoading = false
            }
        }
    }

    val legacySignInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        scope.launch {
            try {
                val idToken = extractLegacyGoogleIdToken(result.data)
                if (!idToken.isNullOrBlank()) {
                    Firebase.auth
                        .signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
                        .await()
                    isLoading = false
                    onAuthSuccess()
                } else if (activity != null) {
                    launchFirebaseWebGoogleOAuth(
                        activity = activity,
                        onSuccess = {
                            isLoading = false
                            onAuthSuccess()
                        },
                        onError = { msg ->
                            isLoading = false
                            onAuthError(msg)
                        }
                    )
                } else {
                    isLoading = false
                    onAuthError("Google Sign-In did not return an ID token. Please try again.")
                }
            } catch (e: CancellationException) {
                isLoading = false
                throw e
            } catch (e: ApiException) {
                if (activity != null && shouldFallbackToWebOAuth(e.statusCode)) {
                    Log.w("Auth", "Legacy GoogleSignIn failed with code ${e.statusCode}; trying Firebase Google OAuth", e)
                    launchFirebaseWebGoogleOAuth(
                        activity = activity,
                        onSuccess = {
                            isLoading = false
                            onAuthSuccess()
                        },
                        onError = { msg ->
                            isLoading = false
                            onAuthError(msg)
                        }
                    )
                } else {
                    isLoading = false
                    onAuthError(mapLegacySignInError(e.statusCode))
                }
            } catch (e: Exception) {
                Log.e("Auth", "Legacy Google Sign-In failed", e)
                isLoading = false
                onAuthError(e.localizedMessage ?: "Sign in failed. Please try again.")
            }
        }
    }

    Button(
        onClick = {
            isLoading = true
            onGoogleSignInClicked(
                context = context,
                credentialManager = credentialManager,
                onAuthSuccess = {
                    isLoading = false
                    onAuthSuccess()
                },
                onAuthError = { msg ->
                    isLoading = false
                    onAuthError(msg)
                },
                scope = scope,
                onAuthCancelled = {
                    isLoading = false
                    onAuthError("Sign-in was cancelled. Please select a Google account to continue.")
                },
                onFallbackToLegacySignIn = { targetActivity, clientId ->
                    launchLegacyGoogleSignIn(
                        activity = targetActivity,
                        clientId = clientId,
                        launcher = legacySignInLauncher,
                        onLaunchUnavailable = {
                            scope.launch {
                                launchFirebaseWebGoogleOAuth(
                                    activity = targetActivity,
                                    onSuccess = {
                                        isLoading = false
                                        onAuthSuccess()
                                    },
                                    onError = { msg ->
                                        isLoading = false
                                        onAuthError(msg)
                                    }
                                )
                            }
                        }
                    )
                }
            )
        },
        enabled = !isLoading,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .testTag("google_sign_in_button"),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        )
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                color = MaterialTheme.colorScheme.onPrimary,
                strokeWidth = 2.5.dp
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.CloudSync,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "Sign in with Google",
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }
}

fun onGoogleSignInClicked(
    context: Context,
    credentialManager: CredentialManager,
    onAuthSuccess: () -> Unit,
    onAuthError: (String) -> Unit,
    scope: CoroutineScope,
    onAuthCancelled: () -> Unit = {},
    onFallbackToLegacySignIn: ((Activity, String) -> Unit)? = null
) {
    val clientId = resolveDefaultWebClientId(context) ?: run {
        onAuthError("Google Sign-In configuration missing: default_web_client_id not found")
        return
    }
    val activity = context.findActivity()
    if (activity == null) {
        onAuthError("Unable to resolve Activity context for Sign-In")
        return
    }

    val signInOption = GetSignInWithGoogleOption.Builder(serverClientId = clientId).build()
    val request = GetCredentialRequest.Builder()
        .addCredentialOption(signInOption)
        .build()

    scope.launch {
        try {
            val cred = credentialManager.getCredential(activity, request).credential
            if (cred is CustomCredential && cred.type == TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val token = GoogleIdTokenCredential.createFrom(cred.data).idToken
                Firebase.auth.signInWithCredential(GoogleAuthProvider.getCredential(token, null)).await()
                onAuthSuccess()
            } else {
                onAuthError("Unexpected credential type returned.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GetCredentialCancellationException) {
            val msg = e.message.orEmpty()
            if (onFallbackToLegacySignIn != null &&
                (msg.contains("certificate", ignoreCase = true) ||
                    msg.contains("developer", ignoreCase = true) ||
                    msg.contains("sha", ignoreCase = true))
            ) {
                Log.w("Auth", "Credential Manager cancelled due to Play Services config (${e.message}), falling back", e)
                onFallbackToLegacySignIn(activity, clientId)
            } else {
                Log.w("Auth", "Google Sign-In flow cancelled or dismissed: ${e.message}", e)
                onAuthCancelled()
            }
        } catch (e: GetCredentialException) {
            if (onFallbackToLegacySignIn != null && shouldFallbackToLegacySignIn(e)) {
                Log.w("Auth", "Credential Manager unavailable (${e.javaClass.simpleName}), falling back to Google Sign-In Intent", e)
                onFallbackToLegacySignIn(activity, clientId)
            } else if (e is NoCredentialException) {
                Log.w("Auth", "No Google credentials available on device: ${e.message}", e)
                onAuthError("No Google account available on this device. Add a Google account in device Settings and try again.")
            } else {
                Log.e("Auth", "Google Sign-In failed", e)
                onAuthError(e.localizedMessage ?: "Sign in failed. Please try again.")
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (onFallbackToLegacySignIn != null &&
                (msg.contains("getCredentialAsync", ignoreCase = true) ||
                    msg.contains("no provider", ignoreCase = true) ||
                    msg.contains("certificate hash", ignoreCase = true) ||
                    msg.contains("developer", ignoreCase = true) ||
                    Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU)
            ) {
                Log.w("Auth", "Credential Manager error (${e.javaClass.simpleName}), falling back to Google Sign-In Intent", e)
                onFallbackToLegacySignIn(activity, clientId)
            } else {
                Log.e("Auth", "Google Sign-In failed", e)
                onAuthError(e.localizedMessage ?: "Sign in failed. Please try again.")
            }
        }
    }
}

private fun shouldFallbackToLegacySignIn(e: GetCredentialException): Boolean {
    if (e is GetCredentialProviderConfigurationException || e is GetCredentialUnsupportedException) {
        return true
    }
    val message = e.message.orEmpty()
    if (message.contains("getCredentialAsync", ignoreCase = true) ||
        message.contains("no provider", ignoreCase = true) ||
        message.contains("certificate hash", ignoreCase = true) ||
        message.contains("developer", ignoreCase = true)
    ) {
        return true
    }
    return Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU
}

@Suppress("DEPRECATION")
private fun launchLegacyGoogleSignIn(
    activity: Activity,
    clientId: String,
    launcher: ManagedActivityResultLauncher<Intent, ActivityResult>,
    onLaunchUnavailable: () -> Unit
) {
    try {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(clientId)
            .requestEmail()
            .build()
        val client = GoogleSignIn.getClient(activity, gso)
        launcher.launch(client.signInIntent)
    } catch (e: ActivityNotFoundException) {
        Log.w("Auth", "Google Play Services Sign-In activity unavailable; switching to web OAuth", e)
        onLaunchUnavailable()
    } catch (e: Exception) {
        Log.w("Auth", "Failed to launch Google Sign-In Intent; switching to web OAuth", e)
        onLaunchUnavailable()
    }
}

private suspend fun launchFirebaseWebGoogleOAuth(
    activity: Activity,
    onSuccess: () -> Unit,
    onError: (String) -> Unit
) {
    try {
        val provider = OAuthProvider.newBuilder("google.com")
            .addCustomParameter("prompt", "select_account")
            .build()
        val task = Firebase.auth.pendingAuthResult
            ?: Firebase.auth.startActivityForSignInWithProvider(activity, provider)
        task.await()
        onSuccess()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("Auth", "Firebase Google web OAuth failed", e)
        val msg = e.localizedMessage.orEmpty()
        onError(
            if (msg.contains("canceled", ignoreCase = true) || msg.contains("cancelled", ignoreCase = true)) {
                "Sign-in was cancelled. Please select a Google account to continue."
            } else {
                e.localizedMessage ?: "Sign in failed. Please try again."
            }
        )
    }
}

@Suppress("DEPRECATION")
private fun extractLegacyGoogleIdToken(data: Intent?): String? {
    val task = GoogleSignIn.getSignedInAccountFromIntent(data)
    val account = task.getResult(ApiException::class.java)
    return account.idToken
}

@Suppress("DEPRECATION")
private fun shouldFallbackToWebOAuth(statusCode: Int): Boolean = when (statusCode) {
    CommonStatusCodes.DEVELOPER_ERROR,
    CommonStatusCodes.INTERNAL_ERROR,
    CommonStatusCodes.API_NOT_CONNECTED,
    ConnectionResult.SERVICE_MISSING,
    ConnectionResult.SERVICE_DISABLED,
    ConnectionResult.SERVICE_INVALID,
    ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED,
    GoogleSignInStatusCodes.SIGN_IN_FAILED -> true
    else -> false
}

@Suppress("DEPRECATION")
private fun mapLegacySignInError(statusCode: Int): String = when (statusCode) {
    GoogleSignInStatusCodes.SIGN_IN_CANCELLED ->
        "Sign-in was cancelled. Please select a Google account to continue."
    CommonStatusCodes.NETWORK_ERROR ->
        "Network error during Google Sign-In. Check your internet connection and try again."
    CommonStatusCodes.DEVELOPER_ERROR ->
        "Google Sign-In configuration error (SHA-1/OAuth mismatch). Please verify app signing."
    ConnectionResult.SERVICE_MISSING,
    ConnectionResult.SERVICE_DISABLED,
    ConnectionResult.SERVICE_INVALID,
    ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED,
    GoogleSignInStatusCodes.SIGN_IN_FAILED ->
        "Google Play Services could not complete sign-in (code $statusCode). Ensure Google Play Services is enabled and updated."
    else ->
        "Google Sign-In failed (code $statusCode). Please try again."
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Suppress("DEPRECATION")
fun signOut(
    credentialManager: CredentialManager,
    scope: CoroutineScope,
    onSignOutComplete: () -> Unit = {},
    context: Context? = null
) {
    scope.launch {
        withContext(NonCancellable) {
            try {
                credentialManager.clearCredentialState(ClearCredentialStateRequest())
            } catch (e: Exception) {
                Log.w("Auth", "Failed to clear credential state: ${e.message}")
            }
            if (context != null) {
                try {
                    val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).build()
                    GoogleSignIn.getClient(context, gso).signOut().await()
                } catch (e: Exception) {
                    Log.w("Auth", "Failed to clear legacy Google Sign-In state: ${e.message}")
                }
                runCatching { com.example.data.remote.DriveTokenStore(context).clearSession() }
            }
            Firebase.auth.signOut()
            onSignOutComplete()
        }
    }
}

@SuppressLint("DiscouragedApi")
private fun resolveDefaultWebClientId(context: Context): String? {
    return try {
        val resId = context.resources.getIdentifier(
            "default_web_client_id",
            "string",
            context.packageName
        )
        if (resId != 0) context.getString(resId).takeIf { it.isNotBlank() } else null
    } catch (_: Exception) {
        null
    }
}

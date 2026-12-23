package com.example.data.drive

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

sealed class DriveAuthOutcome {
    data class Authorized(val accessToken: String) : DriveAuthOutcome()
    data class NeedsConsent(val intentSender: IntentSender) : DriveAuthOutcome()
    data class Error(val message: String) : DriveAuthOutcome()
}

/**
 * Least-privilege Google Drive OAuth manager backed by Google Play Services `AuthorizationClient`.
 * Requests ONLY `https://www.googleapis.com/auth/drive.file` so Spotify Ranker can manage its
 * own `Spotify Ranker Backups` folder without broad Drive access, and never persists refresh tokens.
 */
class GoogleDriveAuthManager {

    @Volatile
    private var lastInMemoryToken: String? = null

    suspend fun authorize(
        context: Context,
        mockDevModeEnabled: Boolean,
    ): DriveAuthOutcome {
        if (mockDevModeEnabled) {
            return DriveAuthOutcome.Authorized(MOCK_ACCESS_TOKEN)
        }

        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE_DRIVE_FILE)))
            .build()

        return suspendCancellableCoroutine { cont ->
            Identity.getAuthorizationClient(context)
                .authorize(request)
                .addOnSuccessListener { result ->
                    if (!cont.isActive) return@addOnSuccessListener
                    val pendingIntent = result.pendingIntent
                    val token = result.accessToken
                    when {
                        result.hasResolution() && pendingIntent != null -> {
                            cont.resume(DriveAuthOutcome.NeedsConsent(pendingIntent.intentSender))
                        }
                        !token.isNullOrBlank() -> {
                            lastInMemoryToken = token
                            cont.resume(DriveAuthOutcome.Authorized(token))
                        }
                        else -> {
                            cont.resume(
                                DriveAuthOutcome.Error("Google Drive did not return an access token. Please try connecting again."),
                            )
                        }
                    }
                }
                .addOnFailureListener { err ->
                    if (!cont.isActive) return@addOnFailureListener
                    cont.resume(DriveAuthOutcome.Error(formatAuthError(err)))
                }
        }
    }

    fun parseConsentResult(
        context: Context,
        data: Intent?,
    ): DriveAuthOutcome {
        if (data == null) {
            return DriveAuthOutcome.Error("Google Drive sign-in was canceled.")
        }
        return try {
            val result = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            val token = result.accessToken
            if (!token.isNullOrBlank()) {
                lastInMemoryToken = token
                DriveAuthOutcome.Authorized(token)
            } else {
                DriveAuthOutcome.Error("Google Drive consent finished without an access token.")
            }
        } catch (err: Exception) {
            DriveAuthOutcome.Error(formatAuthError(err))
        }
    }

    suspend fun clearCachedToken(context: Context) {
        val tokenToClear = lastInMemoryToken
        lastInMemoryToken = null
        if (tokenToClear.isNullOrBlank() || tokenToClear == MOCK_ACCESS_TOKEN) return

        withContext(Dispatchers.IO) {
            runCatching {
                GoogleAuthUtil.clearToken(context.applicationContext, tokenToClear)
            }
        }
    }

    private fun formatAuthError(err: Exception): String {
        val apiEx = err as? ApiException
        return when (apiEx?.statusCode) {
            CommonStatusCodes.CANCELED -> "Google Drive sign-in was canceled."
            CommonStatusCodes.NETWORK_ERROR -> "Network error while contacting Google Play Services."
            CommonStatusCodes.DEVELOPER_ERROR ->
                "Google Drive OAuth client needs an Android OAuth client matching this app's package & SHA-1 in Google Cloud Console (or turn on Offline Mock Dev Mode to test locally)."
            else -> err.message ?: "Unable to authorize Google Drive."
        }
    }

    companion object {
        const val SCOPE_DRIVE_FILE = "https://www.googleapis.com/auth/drive.file"
        const val MOCK_ACCESS_TOKEN = "__mock_drive_access_token__"
    }
}

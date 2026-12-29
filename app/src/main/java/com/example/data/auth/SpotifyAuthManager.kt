package com.example.data.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.example.data.api.SpotifyTokenResponseDto
import com.example.data.store.sanitizeClientId
import com.squareup.moshi.Moshi
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

data class SpotifyAuthState(
    val isConnected: Boolean = false,
    val isExchangingToken: Boolean = false,
    val userDisplayName: String? = null,
    val grantedScopes: Set<String> = emptySet(),
    val lastAuthError: String? = null,
    val permissionUpgradeRequired: Boolean = false,
) {
    val hasWriteScopes: Boolean
        get() = SpotifyAuthManager.WRITE_SCOPES.all { it in grantedScopes }

    val hasRecentlyPlayedScope: Boolean
        get() = SpotifyAuthManager.SCOPE_RECENTLY_PLAYED in grantedScopes

    val needsScopeUpgrade: Boolean
        get() = isConnected && (!hasWriteScopes || !hasRecentlyPlayedScope || permissionUpgradeRequired)

    val missingScopes: List<String>
        get() {
            val missing = SpotifyAuthManager.REQUIRED_SCOPES.filterNot { it in grantedScopes }
            return if (missing.isNotEmpty()) {
                missing
            } else if (permissionUpgradeRequired) {
                SpotifyAuthManager.WRITE_SCOPES.toList()
            } else {
                emptyList()
            }
        }
}

/**
 * Native Android OAuth 2.0 PKCE (S256) authentication manager for Spotify.
 * Stores tokens in private SharedPreferences excluded from Auto Backup & Device Transfer.
 */
class SpotifyAuthManager(
    private val context: Context,
    private val okHttpClient: OkHttpClient,
    moshi: Moshi,
    private val onAuthRestored: (() -> Unit)? = null,
    private val onAuthExpired: ((String) -> Unit)? = null,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val tokenAdapter = moshi.adapter(SpotifyTokenResponseDto::class.java)
    private val refreshMutex = Mutex()
    private val secureRandom = SecureRandom()

    private val _authState = MutableStateFlow(loadStateFromPrefs())
    val authState: StateFlow<SpotifyAuthState> = _authState.asStateFlow()

    private fun loadStateFromPrefs(): SpotifyAuthState {
        val accessToken = prefs.getString(KEY_ACCESS_TOKEN, null)
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
        val scopesRaw = prefs.getString(KEY_SCOPES, "").orEmpty()
        val scopes = scopesRaw.split(' ').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val displayName = prefs.getString(KEY_DISPLAY_NAME, null)
        return SpotifyAuthState(
            isConnected = !accessToken.isNullOrBlank() || !refreshToken.isNullOrBlank(),
            userDisplayName = displayName,
            grantedScopes = scopes,
        )
    }

    fun launchSpotifyLogin(activityContext: Context, clientId: String): Result<Unit> {
        val trimmedClientId = sanitizeClientId(clientId)
        if (trimmedClientId.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter your Spotify Client ID before connecting."))
        }

        val codeVerifier = generateRandomUrlSafe(64)
        val codeChallenge = sha256Base64Url(codeVerifier)
        val csrfState = generateRandomUrlSafe(24)

        prefs.edit()
            .putString(KEY_PENDING_VERIFIER, codeVerifier)
            .putString(KEY_PENDING_STATE, csrfState)
            .putString(KEY_PENDING_CLIENT_ID, trimmedClientId)
            .apply()

        val authUri = Uri.Builder()
            .scheme("https")
            .authority("accounts.spotify.com")
            .appendPath("authorize")
            .appendQueryParameter("client_id", trimmedClientId)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("state", csrfState)
            .appendQueryParameter("scope", REQUIRED_SCOPES.joinToString(" "))
            .appendQueryParameter("show_dialog", "true")
            .build()

        _authState.value = _authState.value.copy(lastAuthError = null)

        return runCatching {
            val customTabsIntent = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            customTabsIntent.launchUrl(activityContext, authUri)
        }.recoverCatching {
            val browserIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activityContext.startActivity(browserIntent)
        }
    }

    suspend fun handleAuthCallback(uri: Uri?): Result<Unit> {
        if (uri == null || uri.scheme != REDIRECT_SCHEME || uri.host != REDIRECT_HOST) {
            return Result.failure(IllegalArgumentException("Ignored non-Spotify callback URI."))
        }

        val expectedState = prefs.getString(KEY_PENDING_STATE, null)
        val codeVerifier = prefs.getString(KEY_PENDING_VERIFIER, null)
        val pendingClientId = prefs.getString(KEY_PENDING_CLIENT_ID, null)
            ?: prefs.getString(KEY_CLIENT_ID, null)

        // Single-use PKCE/CSRF values cleared immediately before exchanging
        prefs.edit()
            .remove(KEY_PENDING_STATE)
            .remove(KEY_PENDING_VERIFIER)
            .remove(KEY_PENDING_CLIENT_ID)
            .apply()

        val errorParam = uri.getQueryParameter("error")
        if (!errorParam.isNullOrBlank()) {
            val msg = "Spotify sign-in was cancelled or denied ($errorParam)."
            _authState.value = _authState.value.copy(isExchangingToken = false, lastAuthError = msg)
            return Result.failure(IllegalStateException(msg))
        }

        val returnedState = uri.getQueryParameter("state")
        if (expectedState.isNullOrBlank() || returnedState != expectedState) {
            val msg = "Spotify sign-in failed security verification (invalid state). Please try again."
            _authState.value = _authState.value.copy(isExchangingToken = false, lastAuthError = msg)
            return Result.failure(SecurityException(msg))
        }

        val authCode = uri.getQueryParameter("code")
        if (authCode.isNullOrBlank() || codeVerifier.isNullOrBlank() || pendingClientId.isNullOrBlank()) {
            val msg = "Missing authorization code or PKCE session. Please reconnect."
            _authState.value = _authState.value.copy(isExchangingToken = false, lastAuthError = msg)
            return Result.failure(IllegalStateException(msg))
        }

        _authState.value = _authState.value.copy(isExchangingToken = true, lastAuthError = null)

        return withContext(Dispatchers.IO) {
            runCatching {
                val formBody = FormBody.Builder()
                    .add("client_id", pendingClientId)
                    .add("grant_type", "authorization_code")
                    .add("code", authCode)
                    .add("redirect_uri", REDIRECT_URI)
                    .add("code_verifier", codeVerifier)
                    .build()

                val request = Request.Builder()
                    .url(TOKEN_ENDPOINT)
                    .post(formBody)
                    .header("Accept", "application/json")
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    val parsed = runCatching { tokenAdapter.fromJson(rawBody) }.getOrNull()
                    if (!response.isSuccessful || parsed?.accessToken.isNullOrBlank()) {
                        val reason = parsed?.errorDescription ?: parsed?.error ?: "HTTP ${response.code}"
                        throw IllegalStateException("Spotify token exchange failed: $reason")
                    }
                    persistTokens(
                        clientId = pendingClientId,
                        accessToken = parsed.accessToken!!,
                        refreshToken = parsed.refreshToken,
                        expiresInSec = parsed.expiresIn ?: 3600L,
                        scope = parsed.scope,
                    )
                }
            }.onFailure { err ->
                _authState.value = _authState.value.copy(
                    isExchangingToken = false,
                    lastAuthError = err.message ?: "Token exchange failed.",
                )
            }
        }
    }

    /**
     * Returns a valid access token, automatically refreshing when within 60 seconds of expiry.
     */
    suspend fun getValidAccessToken(fallbackClientId: String? = null): String {
        val currentToken = prefs.getString(KEY_ACCESS_TOKEN, null)
        val expiresAtMs = prefs.getLong(KEY_EXPIRES_AT_MS, 0L)
        val now = System.currentTimeMillis()
        if (!currentToken.isNullOrBlank() && now < expiresAtMs - REFRESH_BUFFER_MS) {
            return currentToken
        }

        return refreshMutex.withLock {
            val recheckedToken = prefs.getString(KEY_ACCESS_TOKEN, null)
            val recheckedExpiry = prefs.getLong(KEY_EXPIRES_AT_MS, 0L)
            val refreshedNow = System.currentTimeMillis()
            if (!recheckedToken.isNullOrBlank() && refreshedNow < recheckedExpiry - REFRESH_BUFFER_MS) {
                return@withLock recheckedToken
            }

            val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null)
            val clientId = prefs.getString(KEY_CLIENT_ID, null)?.let { sanitizeClientId(it) }?.takeIf { it.isNotBlank() }
                ?: fallbackClientId?.let { sanitizeClientId(it) }?.takeIf { it.isNotBlank() }

            if (refreshToken.isNullOrBlank() || clientId.isNullOrBlank()) {
                val msg = "Spotify session expired. Please reconnect your account in Settings."
                onAuthExpired?.invoke(msg)
                throw IllegalStateException(msg)
            }

            withContext(Dispatchers.IO) {
                val formBody = FormBody.Builder()
                    .add("client_id", clientId)
                    .add("grant_type", "refresh_token")
                    .add("refresh_token", refreshToken)
                    .build()

                val request = Request.Builder()
                    .url(TOKEN_ENDPOINT)
                    .post(formBody)
                    .header("Accept", "application/json")
                    .build()

                okHttpClient.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    val parsed = runCatching { tokenAdapter.fromJson(rawBody) }.getOrNull()
                    if (!response.isSuccessful || parsed?.accessToken.isNullOrBlank()) {
                        val reason = parsed?.errorDescription ?: parsed?.error ?: "HTTP ${response.code}"
                        val msg = "Spotify session refresh failed ($reason). Reconnect in Settings."
                        if (response.code == 400 || response.code == 401) {
                            disconnect("Spotify refresh failed ($reason). Please reconnect in Settings.")
                            onAuthExpired?.invoke(msg)
                        }
                        throw IllegalStateException(msg)
                    }
                    persistTokens(
                        clientId = clientId,
                        accessToken = parsed.accessToken!!,
                        refreshToken = parsed.refreshToken ?: refreshToken,
                        expiresInSec = parsed.expiresIn ?: 3600L,
                        scope = parsed.scope ?: prefs.getString(KEY_SCOPES, null),
                    )
                    parsed.accessToken
                }
            }
        }
    }

    fun updateUserDisplayName(displayName: String?) {
        val clean = displayName?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit().putString(KEY_DISPLAY_NAME, clean).apply()
        _authState.value = _authState.value.copy(userDisplayName = clean)
    }

    fun clearAuthError() {
        _authState.value = _authState.value.copy(lastAuthError = null)
    }

    /**
     * Triggered when Spotify returns HTTP 403 on a write/delete request so every screen surfaces
     * an immediate "Reconnect Spotify to update permissions" prompt.
     */
    fun flagPermissionUpgradeRequired() {
        val current = _authState.value
        if (current.isConnected && !current.permissionUpgradeRequired) {
            _authState.value = current.copy(permissionUpgradeRequired = true)
        }
    }

    fun disconnect(errorMessage: String? = null) {
        prefs.edit().clear().apply()
        _authState.value = SpotifyAuthState(
            isConnected = false,
            lastAuthError = errorMessage,
            permissionUpgradeRequired = false,
        )
        if (errorMessage == null) {
            onAuthRestored?.invoke()
        }
    }

    private fun persistTokens(
        clientId: String,
        accessToken: String,
        refreshToken: String?,
        expiresInSec: Long,
        scope: String?,
    ) {
        val expiresAtMs = System.currentTimeMillis() + (expiresInSec.coerceAtLeast(60L) * 1000L)
        val cleanScope = scope.orEmpty().trim()
        prefs.edit()
            .putString(KEY_CLIENT_ID, clientId)
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .apply {
                if (!refreshToken.isNullOrBlank()) {
                    putString(KEY_REFRESH_TOKEN, refreshToken)
                }
            }
            .putLong(KEY_EXPIRES_AT_MS, expiresAtMs)
            .putString(KEY_SCOPES, cleanScope)
            .apply()

        val scopeSet = cleanScope.split(' ').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        _authState.value = _authState.value.copy(
            isConnected = true,
            isExchangingToken = false,
            grantedScopes = scopeSet,
            lastAuthError = null,
            permissionUpgradeRequired = false,
        )
        onAuthRestored?.invoke()
    }

    private fun generateRandomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        const val REDIRECT_SCHEME = "spotifyranker"
        const val REDIRECT_HOST = "callback"
        const val REDIRECT_URI = "$REDIRECT_SCHEME://$REDIRECT_HOST"

        private const val TOKEN_ENDPOINT = "https://accounts.spotify.com/api/token"
        private const val PREFS_NAME = "spotify_auth_prefs"
        private const val REFRESH_BUFFER_MS = 60_000L

        const val SCOPE_RECENTLY_PLAYED = "user-read-recently-played"

        val WRITE_SCOPES = setOf(
            "playlist-modify-public",
            "playlist-modify-private",
            "user-library-modify",
        )

        val REQUIRED_SCOPES = listOf(
            "playlist-read-private",
            "playlist-read-collaborative",
            "playlist-modify-public",
            "playlist-modify-private",
            "user-library-read",
            "user-library-modify",
            SCOPE_RECENTLY_PLAYED,
        )

        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT_MS = "expires_at_ms"
        private const val KEY_SCOPES = "granted_scopes"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_PENDING_VERIFIER = "pending_code_verifier"
        private const val KEY_PENDING_STATE = "pending_csrf_state"
        private const val KEY_PENDING_CLIENT_ID = "pending_client_id"
    }
}

package com.example.data.api

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale
import kotlin.math.ceil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Logical Spotify Web API endpoint families.
 *
 * Rate limits, 403s, and transient errors are tracked independently per group so a block or error
 * on one endpoint (e.g. Playlists or Search) never stops other endpoints (e.g. Recently Played
 * or Liked Songs) from continuing to work.
 */
enum class SpotifyEndpointGroup(
    val displayName: String,
    val showInWorkingSummary: Boolean = true,
) {
    PLAYLISTS("Playlists"),
    RECENTLY_PLAYED("Recently Played"),
    LIKED_SONGS("Liked Songs"),
    SEARCH("Search"),
    CATALOG("Albums & Tracks"),
    ACCOUNT("Account", showInWorkingSummary = false),
    OTHER("Spotify API", showInWorkingSummary = false),
    ;

    companion object {
        val coreGroups: List<SpotifyEndpointGroup> = entries.filter { it.showInWorkingSummary }

        fun fromUrl(rawUrl: String): SpotifyEndpointGroup {
            val path = rawUrl.toHttpUrlOrNull()?.encodedPath?.lowercase(Locale.US)
                ?: rawUrl.lowercase(Locale.US)
            return when {
                path.contains("/me/player/recently-played") -> RECENTLY_PLAYED
                path.contains("/me/tracks") || path.contains("/me/library") -> LIKED_SONGS
                path.contains("/me/playlists") || path.contains("/playlists/") -> PLAYLISTS
                path.contains("/search") -> SEARCH
                path.contains("/albums/") || path.contains("/tracks") -> CATALOG
                path.endsWith("/me") || path.contains("/me?") -> ACCOUNT
                else -> OTHER
            }
        }
    }
}

/**
 * Per-endpoint or account-level Spotify Web API issue model.
 */
sealed interface SpotifyApiIssue {
    val endpointGroup: SpotifyEndpointGroup
    val detailMessage: String
    val occurredAtMs: Long

    val endpointHint: String
        get() = endpointGroup.displayName

    /** True when this issue actively pauses outgoing requests for its scope. */
    val isBlocking: Boolean
        get() = this is RateLimited || (this is AccessDenied && isWriteOnly)

    data class RateLimited(
        override val endpointGroup: SpotifyEndpointGroup,
        val isQuotaExceeded: Boolean,
        val retryUntilEpochMs: Long,
        val originalRetryAfterSeconds: Long?,
        override val detailMessage: String,
        override val occurredAtMs: Long,
    ) : SpotifyApiIssue {
        fun remainingSeconds(nowMs: Long): Long {
            val remainingMs = retryUntilEpochMs - nowMs
            if (remainingMs <= 0L) return 0L
            return ceil(remainingMs / 1000.0).toLong().coerceAtLeast(1L)
        }
    }

    data class AuthExpired(
        override val endpointGroup: SpotifyEndpointGroup,
        override val detailMessage: String,
        override val occurredAtMs: Long,
    ) : SpotifyApiIssue

    data class AccessDenied(
        override val endpointGroup: SpotifyEndpointGroup,
        val isWriteOnly: Boolean,
        override val detailMessage: String,
        override val occurredAtMs: Long,
    ) : SpotifyApiIssue

    data class EndpointError(
        override val endpointGroup: SpotifyEndpointGroup,
        val status: Int?,
        val isNetworkError: Boolean,
        override val detailMessage: String,
        override val occurredAtMs: Long,
    ) : SpotifyApiIssue
}

data class SpotifyApiStatusState(
    val authExpired: SpotifyApiIssue.AuthExpired? = null,
    val endpointIssues: Map<SpotifyEndpointGroup, SpotifyApiIssue> = emptyMap(),
    val isCollapsed: Boolean = false,
) {
    val hasAnyIssue: Boolean
        get() = authExpired != null || endpointIssues.isNotEmpty()

    val hasAnyBlockingIssue: Boolean
        get() = authExpired != null || endpointIssues.values.any { it.isBlocking }

    val activeRateLimits: List<SpotifyApiIssue.RateLimited>
        get() = endpointIssues.values
            .filterIsInstance<SpotifyApiIssue.RateLimited>()
            .sortedBy { it.retryUntilEpochMs }

    /** Core Spotify endpoint groups that currently have NO active issue and remain available. */
    val workingCoreGroups: List<SpotifyEndpointGroup>
        get() = if (authExpired != null) {
            emptyList()
        } else {
            SpotifyEndpointGroup.coreGroups.filter { it !in endpointIssues }
        }

    /** Sorted list of endpoint issues (rate limits first, then 403s, then transient errors). */
    val orderedEndpointIssues: List<SpotifyApiIssue>
        get() = endpointIssues.values.sortedWith(
            compareBy<SpotifyApiIssue>(
                {
                    when (it) {
                        is SpotifyApiIssue.RateLimited -> 0
                        is SpotifyApiIssue.AccessDenied -> 1
                        is SpotifyApiIssue.EndpointError -> 2
                        is SpotifyApiIssue.AuthExpired -> -1
                    }
                },
                { it.endpointGroup.ordinal },
            ),
        )
}

/**
 * Single source of truth for per-endpoint Spotify Web API status.
 *
 * - A 429 rate limit on one endpoint group (e.g. Playlists) pauses ONLY that endpoint group while
 *   all other endpoint groups (e.g. Recently Played, Liked Songs, Search) continue working normally.
 * - Per-endpoint 429 cooldowns are persisted in private SharedPreferences so restarts honor Spotify's
 *   Retry-After window without blocking unrelated endpoints.
 * - Non-blocking errors (5xx / 4xx / network) never block requests and clear automatically when that
 *   endpoint succeeds (or when any endpoint succeeds for network errors).
 */
class SpotifyApiStatusTracker(
    private val prefs: SharedPreferences? = null,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val onGlobalErrorCleared: (() -> Unit)? = null,
) {
    constructor(
        context: Context,
        onGlobalErrorCleared: (() -> Unit)? = null,
    ) : this(
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        nowProvider = { System.currentTimeMillis() },
        onGlobalErrorCleared = onGlobalErrorCleared,
    )

    private val lock = Any()
    private val _state = MutableStateFlow(
        SpotifyApiStatusState(endpointIssues = loadPersistedRateLimits()),
    )
    val state: StateFlow<SpotifyApiStatusState> = _state.asStateFlow()

    /**
     * Checks whether this specific endpoint group is currently paused locally (e.g., an active
     * 429 cooldown or write-only 403 on THAT same endpoint). Other endpoint groups are never blocked.
     */
    fun checkGateBeforeRequest(url: String, isWrite: Boolean) {
        val group = SpotifyEndpointGroup.fromUrl(url)
        val now = nowProvider()
        val groupIssue: SpotifyApiIssue?
        synchronized(lock) {
            pruneExpiredLocked(now)
            groupIssue = _state.value.endpointIssues[group]
        }

        when (groupIssue) {
            is SpotifyApiIssue.RateLimited -> {
                val remainingSec = groupIssue.remainingSeconds(now)
                if (remainingSec > 0L) {
                    expand()
                    throw SpotifyApiClient.buildRateLimitException(
                        isQuotaExceeded = groupIssue.isQuotaExceeded,
                        retryAfterSeconds = remainingSec,
                        apiMessage = null,
                        nowMs = now,
                    )
                }
            }
            is SpotifyApiIssue.AccessDenied -> {
                if (isWrite && groupIssue.isWriteOnly) {
                    expand()
                    throw SpotifyApiException(
                        message = groupIssue.detailMessage.ifBlank {
                            "Missing edit permission (403) for ${group.displayName}. Reconnect Spotify to update permissions."
                        },
                        status = 403,
                    )
                }
            }
            is SpotifyApiIssue.EndpointError, is SpotifyApiIssue.AuthExpired, null -> Unit
        }
    }

    fun recordRateLimit(
        url: String,
        isQuotaExceeded: Boolean,
        retryAfterSeconds: Long?,
        detailMessage: String,
    ) {
        val group = SpotifyEndpointGroup.fromUrl(url)
        val now = nowProvider()
        val effectiveWaitSec = when {
            retryAfterSeconds != null && retryAfterSeconds > 0L -> retryAfterSeconds
            isQuotaExceeded -> FALLBACK_QUOTA_COOLDOWN_SEC
            else -> FALLBACK_RATE_LIMIT_COOLDOWN_SEC
        }
        val retryUntilMs = now + effectiveWaitSec * 1000L
        val issue = SpotifyApiIssue.RateLimited(
            endpointGroup = group,
            isQuotaExceeded = isQuotaExceeded,
            retryUntilEpochMs = retryUntilMs,
            originalRetryAfterSeconds = retryAfterSeconds?.takeIf { it > 0L },
            detailMessage = detailMessage,
            occurredAtMs = now,
        )
        synchronized(lock) {
            persistRateLimitLocked(issue)
            _state.update { current ->
                current.copy(
                    endpointIssues = current.endpointIssues + (group to issue),
                    isCollapsed = false,
                )
            }
        }
    }

    fun recordAuthExpired(url: String?, detailMessage: String) {
        val group = url?.let { SpotifyEndpointGroup.fromUrl(it) } ?: SpotifyEndpointGroup.ACCOUNT
        val now = nowProvider()
        val issue = SpotifyApiIssue.AuthExpired(
            endpointGroup = group,
            detailMessage = detailMessage,
            occurredAtMs = now,
        )
        synchronized(lock) {
            _state.update { current ->
                current.copy(
                    authExpired = issue,
                    isCollapsed = false,
                )
            }
        }
    }

    fun recordAccessDenied(url: String, isWriteOnly: Boolean, detailMessage: String) {
        val group = SpotifyEndpointGroup.fromUrl(url)
        val now = nowProvider()
        val issue = SpotifyApiIssue.AccessDenied(
            endpointGroup = group,
            isWriteOnly = isWriteOnly,
            detailMessage = detailMessage,
            occurredAtMs = now,
        )
        synchronized(lock) {
            val existing = _state.value.endpointIssues[group]
            if (existing is SpotifyApiIssue.RateLimited && existing.retryUntilEpochMs > now) {
                return
            }
            _state.update { current ->
                current.copy(
                    endpointIssues = current.endpointIssues + (group to issue),
                    isCollapsed = false,
                )
            }
        }
    }

    fun recordEndpointError(
        url: String,
        status: Int?,
        isNetworkError: Boolean,
        detailMessage: String,
    ) {
        val group = SpotifyEndpointGroup.fromUrl(url)
        val now = nowProvider()
        val issue = SpotifyApiIssue.EndpointError(
            endpointGroup = group,
            status = status,
            isNetworkError = isNetworkError,
            detailMessage = detailMessage,
            occurredAtMs = now,
        )
        synchronized(lock) {
            val existing = _state.value.endpointIssues[group]
            if (existing is SpotifyApiIssue.RateLimited && existing.retryUntilEpochMs > now) {
                return
            }
            _state.update { current ->
                current.copy(
                    endpointIssues = current.endpointIssues + (group to issue),
                    isCollapsed = false,
                )
            }
        }
    }

    /**
     * Called when a Spotify Web API request returns 2xx.
     * Clears any transient error or expired cooldown for THAT endpoint group (plus any auth-expired
     * banner or offline network errors since the device & token just succeeded), while leaving
     * active issues on OTHER endpoint groups untouched!
     */
    fun recordSuccess(url: String, isWrite: Boolean) {
        val group = SpotifyEndpointGroup.fromUrl(url)
        val now = nowProvider()
        var clearedSomething = false
        synchronized(lock) {
            val current = _state.value
            val nextAuth = if (current.authExpired != null) {
                clearedSomething = true
                null
            } else {
                null
            }

            val nextIssues = LinkedHashMap<SpotifyEndpointGroup, SpotifyApiIssue>(current.endpointIssues.size)
            for ((k, issue) in current.endpointIssues) {
                val shouldClear = when {
                    // Any 2xx proves internet is back, so clear offline network errors across endpoints
                    issue is SpotifyApiIssue.EndpointError && issue.isNetworkError -> true
                    k != group -> false
                    issue is SpotifyApiIssue.EndpointError -> true
                    issue is SpotifyApiIssue.RateLimited -> issue.retryUntilEpochMs <= now
                    issue is SpotifyApiIssue.AccessDenied -> if (issue.isWriteOnly) isWrite else true
                    issue is SpotifyApiIssue.AuthExpired -> true
                    else -> false
                }
                if (shouldClear) {
                    if (issue is SpotifyApiIssue.RateLimited) {
                        clearPersistedRateLimitLocked(k)
                    }
                    clearedSomething = true
                } else {
                    nextIssues[k] = issue
                }
            }

            if (clearedSomething) {
                _state.value = SpotifyApiStatusState(
                    authExpired = nextAuth,
                    endpointIssues = nextIssues,
                    isCollapsed = if (nextAuth == null && nextIssues.isEmpty()) false else current.isCollapsed,
                )
            }
        }
        if (clearedSomething) {
            onGlobalErrorCleared?.invoke()
        }
    }

    /**
     * Called automatically when Spotify login/reconnect succeeds or the user disconnects.
     */
    fun clearAuthIssues() {
        var cleared = false
        synchronized(lock) {
            val current = _state.value
            val hadAuth = current.authExpired != null
            val remaining = current.endpointIssues.filterValues { it !is SpotifyApiIssue.AccessDenied }
            if (hadAuth || remaining.size != current.endpointIssues.size) {
                cleared = true
                _state.value = current.copy(
                    authExpired = null,
                    endpointIssues = remaining,
                    isCollapsed = if (remaining.isEmpty()) false else current.isCollapsed,
                )
            }
        }
        if (cleared) {
            onGlobalErrorCleared?.invoke()
        }
    }

    /**
     * Clears any expired per-endpoint rate-limit countdowns (e.g., driven by the UI countdown ticker).
     */
    fun expireIfElapsed() {
        val now = nowProvider()
        var cleared = false
        synchronized(lock) {
            val beforeCount = _state.value.endpointIssues.size
            pruneExpiredLocked(now)
            cleared = _state.value.endpointIssues.size < beforeCount
        }
        if (cleared) {
            onGlobalErrorCleared?.invoke()
        }
    }

    /**
     * Dismisses a single non-blocking endpoint issue (or clears an AccessDenied card for that endpoint).
     */
    fun dismissEndpointIssue(group: SpotifyEndpointGroup) {
        var cleared = false
        synchronized(lock) {
            val current = _state.value
            val target = current.endpointIssues[group] ?: return
            if (target is SpotifyApiIssue.RateLimited) {
                // Rate limits use clearRateLimitOverride or collapse instead of silent dismissal
                return
            }
            val remaining = current.endpointIssues - group
            _state.value = current.copy(
                endpointIssues = remaining,
                isCollapsed = if (current.authExpired == null && remaining.isEmpty()) false else current.isCollapsed,
            )
            cleared = true
        }
        if (cleared) {
            onGlobalErrorCleared?.invoke()
        }
    }

    /**
     * Dismisses all non-blocking issues completely, or collapses the banner into a slim 1-line
     * summary strip when any blocking issue (rate limit / auth expired) is active.
     */
    fun dismissOrCollapse() {
        var cleared = false
        synchronized(lock) {
            val current = _state.value
            if (!current.hasAnyIssue) return
            if (current.hasAnyBlockingIssue) {
                // Drop non-blocking EndpointErrors while collapsing active rate limits / auth issues
                val blockingOnly = current.endpointIssues.filterValues { it.isBlocking }
                cleared = blockingOnly.size < current.endpointIssues.size
                _state.value = current.copy(
                    endpointIssues = blockingOnly,
                    isCollapsed = true,
                )
            } else {
                _state.value = SpotifyApiStatusState()
                cleared = true
            }
        }
        if (cleared) {
            onGlobalErrorCleared?.invoke()
        }
    }

    fun expand() {
        synchronized(lock) {
            if (_state.value.hasAnyIssue && _state.value.isCollapsed) {
                _state.update { it.copy(isCollapsed = false) }
            }
        }
    }

    /**
     * Manual override allowing the user to clear an active rate-limit pause early for one specific
     * endpoint group (or all rate-limited endpoints when [group] is null).
     */
    fun clearRateLimitOverride(group: SpotifyEndpointGroup? = null) {
        var cleared = false
        synchronized(lock) {
            val current = _state.value
            val remaining = LinkedHashMap<SpotifyEndpointGroup, SpotifyApiIssue>()
            for ((k, issue) in current.endpointIssues) {
                val shouldClear = issue is SpotifyApiIssue.RateLimited && (group == null || k == group)
                if (shouldClear) {
                    clearPersistedRateLimitLocked(k)
                    cleared = true
                } else {
                    remaining[k] = issue
                }
            }
            if (cleared) {
                _state.value = current.copy(
                    endpointIssues = remaining,
                    isCollapsed = if (current.authExpired == null && remaining.isEmpty()) false else current.isCollapsed,
                )
            }
        }
        if (cleared) {
            onGlobalErrorCleared?.invoke()
        }
    }

    fun isAlreadySurfacedGlobally(err: Throwable?): Boolean {
        if (err !is SpotifyApiException) return false
        val current = _state.value
        if (err.status == 401 && current.authExpired != null) return true
        return current.endpointIssues.values.any { issue ->
            when {
                err is SpotifyRateLimitException && issue is SpotifyApiIssue.RateLimited -> true
                err.status == 403 && issue is SpotifyApiIssue.AccessDenied -> true
                issue is SpotifyApiIssue.EndpointError &&
                    (err.message == issue.detailMessage ||
                        (SpotifyApiClient.isTransientNetworkError(err) && issue.isNetworkError)) -> true
                else -> false
            }
        }
    }

    fun matchesActiveIssueMessage(message: String?): Boolean {
        val clean = message?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val current = _state.value
        current.authExpired?.let { auth ->
            if (clean == auth.detailMessage ||
                clean.contains("401", ignoreCase = true) ||
                clean.contains("authorization expired", ignoreCase = true) ||
                clean.contains("session expired", ignoreCase = true)
            ) {
                return true
            }
        }
        return current.endpointIssues.values.any { issue ->
            if (clean == issue.detailMessage) return@any true
            when (issue) {
                is SpotifyApiIssue.RateLimited ->
                    clean.contains("429", ignoreCase = true) ||
                        clean.contains("QUOTA_EXCEEDED", ignoreCase = true) ||
                        clean.contains("rate limit", ignoreCase = true)
                is SpotifyApiIssue.AccessDenied ->
                    clean.contains("403", ignoreCase = true) ||
                        clean.contains("edit permission", ignoreCase = true)
                is SpotifyApiIssue.EndpointError -> false
                is SpotifyApiIssue.AuthExpired -> false
            }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val current = _state.value
        if (current.endpointIssues.isEmpty()) return
        var changed = false
        val kept = LinkedHashMap<SpotifyEndpointGroup, SpotifyApiIssue>()
        for ((group, issue) in current.endpointIssues) {
            if (issue is SpotifyApiIssue.RateLimited && issue.retryUntilEpochMs <= nowMs) {
                clearPersistedRateLimitLocked(group)
                changed = true
            } else {
                kept[group] = issue
            }
        }
        if (changed) {
            _state.value = current.copy(
                endpointIssues = kept,
                isCollapsed = if (current.authExpired == null && kept.isEmpty()) false else current.isCollapsed,
            )
        }
    }

    private fun loadPersistedRateLimits(): Map<SpotifyEndpointGroup, SpotifyApiIssue> {
        val store = prefs ?: return emptyMap()
        val now = nowProvider()
        val loaded = LinkedHashMap<SpotifyEndpointGroup, SpotifyApiIssue>()
        for (group in SpotifyEndpointGroup.entries) {
            val prefix = keyPrefix(group)
            val retryUntil = store.getLong("${prefix}retry_until_ms", 0L)
            if (retryUntil <= 0L) continue
            if (retryUntil <= now) {
                clearPersistedRateLimitLocked(group)
                continue
            }
            val isQuota = store.getBoolean("${prefix}is_quota", false)
            val originalRetry = store.getLong("${prefix}orig_retry_sec", -1L).takeIf { it > 0L }
            val detail = store.getString("${prefix}detail", null).orEmpty().ifBlank {
                if (isQuota) {
                    "${group.displayName} quota exceeded (429)."
                } else {
                    "${group.displayName} rate limit reached (429)."
                }
            }
            val occurredAt = store.getLong("${prefix}occurred_ms", now)
            loaded[group] = SpotifyApiIssue.RateLimited(
                endpointGroup = group,
                isQuotaExceeded = isQuota,
                retryUntilEpochMs = retryUntil,
                originalRetryAfterSeconds = originalRetry,
                detailMessage = detail,
                occurredAtMs = occurredAt,
            )
        }
        return loaded
    }

    private fun persistRateLimitLocked(issue: SpotifyApiIssue.RateLimited) {
        val prefix = keyPrefix(issue.endpointGroup)
        prefs?.edit()
            ?.putLong("${prefix}retry_until_ms", issue.retryUntilEpochMs)
            ?.putBoolean("${prefix}is_quota", issue.isQuotaExceeded)
            ?.putLong("${prefix}orig_retry_sec", issue.originalRetryAfterSeconds ?: -1L)
            ?.putString("${prefix}detail", issue.detailMessage)
            ?.putLong("${prefix}occurred_ms", issue.occurredAtMs)
            ?.apply()
    }

    private fun clearPersistedRateLimitLocked(group: SpotifyEndpointGroup) {
        val prefix = keyPrefix(group)
        prefs?.edit()
            ?.remove("${prefix}retry_until_ms")
            ?.remove("${prefix}is_quota")
            ?.remove("${prefix}orig_retry_sec")
            ?.remove("${prefix}detail")
            ?.remove("${prefix}occurred_ms")
            ?.apply()
    }

    private fun keyPrefix(group: SpotifyEndpointGroup): String = "ep_${group.name.lowercase(Locale.US)}_"

    companion object {
        private const val PREFS_NAME = "spotify_api_guard_prefs_v2"
        const val FALLBACK_RATE_LIMIT_COOLDOWN_SEC = 60L
        const val FALLBACK_QUOTA_COOLDOWN_SEC = 300L

        fun friendlyEndpointLabel(rawUrl: String): String =
            SpotifyEndpointGroup.fromUrl(rawUrl).displayName
    }
}

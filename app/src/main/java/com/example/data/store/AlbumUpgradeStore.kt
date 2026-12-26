package com.example.data.store

import com.example.data.api.NormalizedTrack
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SingleToAlbumMatchBasis {
    ISRC,
    TITLE_DURATION,
}

@JsonClass(generateAdapter = true)
data class SingleToAlbumCandidate(
    val id: String,
    val singleTrack: NormalizedTrack,
    val albumTrack: NormalizedTrack,
    val matchBasis: SingleToAlbumMatchBasis,
    val tierKey: String,
    val tierLabel: String,
    val tierPlaylistId: String? = null,
    val targetAlbumCanonicalKey: String,
    val isAlbumTrackAlreadyInPlaylist: Boolean = false,
    val isDismissed: Boolean = false,
    val isLocalMatch: Boolean = false,
    val discoveredAtMs: Long = System.currentTimeMillis(),
)

@JsonClass(generateAdapter = true)
data class AlbumUpgradeCachePayload(
    val candidates: List<SingleToAlbumCandidate> = emptyList(),
    val checkedSingleIds: List<String> = emptyList(),
    val dismissedSingleIds: List<String> = emptyList(),
    val lastScanAtMs: Long? = null,
    val lastScanDiagnostics: List<String> = emptyList(),
)

/**
 * Persistent cache for Single-to-Album Upgrade scan results, checked single track IDs
 * (for incremental re-scans), and user-dismissed singles.
 */
class AlbumUpgradeStore(
    private val cacheFile: File,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(AlbumUpgradeCachePayload::class.java)
    private val mutex = Mutex()
    private val _state = MutableStateFlow(loadSync())
    val state: StateFlow<AlbumUpgradeCachePayload> = _state.asStateFlow()

    suspend fun saveScanResult(
        candidates: List<SingleToAlbumCandidate>,
        newlyCheckedSingleIds: Set<String>,
        scanTimestampMs: Long = System.currentTimeMillis(),
        diagnostics: List<String>? = null,
    ): AlbumUpgradeCachePayload = mutex.withLock {
        val current = _state.value
        val dismissed = current.dismissedSingleIds.toSet()
        val checked = (current.checkedSingleIds + newlyCheckedSingleIds).distinct()
        val normalized = candidates
            .distinctBy { it.id }
            .map { candidate ->
                if (candidate.singleTrack.id in dismissed) candidate.copy(isDismissed = true) else candidate
            }
        val updated = AlbumUpgradeCachePayload(
            candidates = normalized,
            checkedSingleIds = checked,
            dismissedSingleIds = dismissed.toList(),
            lastScanAtMs = scanTimestampMs,
            lastScanDiagnostics = diagnostics ?: current.lastScanDiagnostics,
        )
        persistLocked(updated)
        updated
    }

    suspend fun upsertCandidates(
        newCandidates: List<SingleToAlbumCandidate>,
        newlyCheckedSingleIds: Set<String> = emptySet(),
        updateScanTimestamp: Boolean = false,
    ): AlbumUpgradeCachePayload = mutex.withLock {
        val current = _state.value
        val dismissed = current.dismissedSingleIds.toSet()
        val byId = LinkedHashMap<String, SingleToAlbumCandidate>()
        for (existing in current.candidates) {
            byId[existing.id] = existing
        }
        for (incoming in newCandidates) {
            byId[incoming.id] = if (incoming.singleTrack.id in dismissed) {
                incoming.copy(isDismissed = true)
            } else {
                incoming
            }
        }
        val checked = (current.checkedSingleIds + newlyCheckedSingleIds).distinct()
        val updated = AlbumUpgradeCachePayload(
            candidates = byId.values.toList(),
            checkedSingleIds = checked,
            dismissedSingleIds = dismissed.toList(),
            lastScanAtMs = if (updateScanTimestamp) System.currentTimeMillis() else current.lastScanAtMs,
            lastScanDiagnostics = current.lastScanDiagnostics,
        )
        persistLocked(updated)
        updated
    }

    suspend fun removeForTrackIds(singleTrackIds: Set<String>): AlbumUpgradeCachePayload = mutex.withLock {
        if (singleTrackIds.isEmpty()) return@withLock _state.value
        val current = _state.value
        val updated = current.copy(
            candidates = current.candidates.filterNot { it.singleTrack.id in singleTrackIds },
            dismissedSingleIds = current.dismissedSingleIds.filterNot { it in singleTrackIds },
        )
        persistLocked(updated)
        updated
    }

    suspend fun setDismissed(singleTrackId: String, dismissed: Boolean): AlbumUpgradeCachePayload = mutex.withLock {
        val current = _state.value
        val nextDismissed = if (dismissed) {
            (current.dismissedSingleIds + singleTrackId).distinct()
        } else {
            current.dismissedSingleIds.filterNot { it == singleTrackId }
        }
        val nextChecked = if (dismissed) {
            (current.checkedSingleIds + singleTrackId).distinct()
        } else {
            current.checkedSingleIds
        }
        val nextCandidates = current.candidates.map { candidate ->
            if (candidate.singleTrack.id == singleTrackId) {
                candidate.copy(isDismissed = dismissed)
            } else {
                candidate
            }
        }
        val updated = current.copy(
            candidates = nextCandidates,
            checkedSingleIds = nextChecked,
            dismissedSingleIds = nextDismissed,
        )
        persistLocked(updated)
        updated
    }

    suspend fun clearChecked(): AlbumUpgradeCachePayload = mutex.withLock {
        val current = _state.value
        val updated = current.copy(checkedSingleIds = emptyList())
        persistLocked(updated)
        updated
    }

    /**
     * Clears only previously-checked singles that did NOT match a studio album (keeping matched
     * and dismissed singles cached so re-scans never burn API calls re-verifying known matches).
     */
    suspend fun clearUnmatchedChecked(): AlbumUpgradeCachePayload = mutex.withLock {
        val current = _state.value
        val keepIds = (current.candidates.map { it.singleTrack.id } + current.dismissedSingleIds).toSet()
        val updated = current.copy(
            checkedSingleIds = current.checkedSingleIds.filter { it in keepIds },
        )
        persistLocked(updated)
        updated
    }

    suspend fun clearAll() = mutex.withLock {
        persistLocked(AlbumUpgradeCachePayload())
    }

    private suspend fun persistLocked(payload: AlbumUpgradeCachePayload) {
        withContext(Dispatchers.IO) {
            cacheFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (
                payload.candidates.isEmpty() &&
                payload.checkedSingleIds.isEmpty() &&
                payload.dismissedSingleIds.isEmpty() &&
                payload.lastScanAtMs == null
            ) {
                if (cacheFile.exists()) cacheFile.delete()
            } else {
                cacheFile.writeText(adapter.toJson(payload))
            }
        }
        _state.value = payload
    }

    private fun loadSync(): AlbumUpgradeCachePayload {
        if (!cacheFile.exists()) return AlbumUpgradeCachePayload()
        return runCatching {
            adapter.fromJson(cacheFile.readText()) ?: AlbumUpgradeCachePayload()
        }.getOrDefault(AlbumUpgradeCachePayload())
    }
}

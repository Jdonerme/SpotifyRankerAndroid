package com.example.data.store

import com.example.data.db.TrackEloEntity
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchup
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

@JsonClass(generateAdapter = true)
data class SavedBurstMatchup(
    val trackAId: String,
    val trackBId: String,
    val bucketName: String,
)

@JsonClass(generateAdapter = true)
data class SavedBurstProgress(
    val matchups: List<SavedBurstMatchup>,
    val queueIndex: Int,
    val comparisonsInRun: Int,
    val runMoversDeltaByTrackId: Map<String, Double> = emptyMap(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val totalCount: Int
        get() = matchups.size

    val remainingCount: Int
        get() = (matchups.size - queueIndex).coerceAtLeast(0)

    val hasRemaining: Boolean
        get() = matchups.isNotEmpty() && queueIndex in 0 until matchups.size

    val hasProgress: Boolean
        get() = hasRemaining && (queueIndex > 0 || comparisonsInRun > 0)
}

@JsonClass(generateAdapter = true)
data class SavedReorderDraft(
    val orderedTrackIds: List<String>,
    val initialTrackIds: List<String>,
    val anchorTrackIds: List<String> = emptyList(),
    val isPostCardFinalize: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val hasChanges: Boolean
        get() = orderedTrackIds.isNotEmpty() && orderedTrackIds != initialTrackIds
}

@JsonClass(generateAdapter = true)
data class SavedSessionProgress(
    val sessionId: String,
    val burst: SavedBurstProgress? = null,
    val reorderDraft: SavedReorderDraft? = null,
) {
    val hasActiveWork: Boolean
        get() = (burst?.hasProgress == true) || (reorderDraft?.hasChanges == true)
}

@JsonClass(generateAdapter = true)
data class SessionProgressSnapshot(
    val entries: List<SavedSessionProgress> = emptyList(),
)

data class ResumedBurstState(
    val queue: List<PairwiseMatchup>,
    val queueIndex: Int,
    val comparisonsInRun: Int,
    val runMovers: Map<String, Pair<String, Double>>,
)

data class ResumedReorderDraftState(
    val initialTracks: List<TrackEloEntity>,
    val reorderTracks: List<TrackEloEntity>,
    val anchorTrackIds: Set<String>,
)

/**
 * Persistent on-device store for in-progress Listening Session bursts and Order List drafts.
 * Survives leaving the ranking arena, switching apps, and full process death so unfinished
 * ranking sessions automatically resume from their exact remaining queue and vote counts.
 */
class SessionProgressStore(
    private val storeFile: File,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(SessionProgressSnapshot::class.java)
    private val mutex = Mutex()
    private val _progressBySession = MutableStateFlow(loadSync())
    val progressBySession: StateFlow<Map<String, SavedSessionProgress>> = _progressBySession.asStateFlow()

    fun get(sessionId: String): SavedSessionProgress? = _progressBySession.value[sessionId]

    fun inProgressSessionIds(): Set<String> =
        _progressBySession.value.values
            .filter { it.hasActiveWork }
            .mapTo(linkedSetOf()) { it.sessionId }

    suspend fun saveBurstProgress(
        sessionId: String,
        queue: List<PairwiseMatchup>,
        queueIndex: Int,
        comparisonsInRun: Int,
        runMoversDeltaByTrackId: Map<String, Double>,
        updatedAtMs: Long = System.currentTimeMillis(),
    ) = mutex.withLock {
        val burst = SavedBurstProgress(
            matchups = queue.map { m ->
                SavedBurstMatchup(
                    trackAId = m.trackA.trackId,
                    trackBId = m.trackB.trackId,
                    bucketName = m.bucket.name,
                )
            },
            queueIndex = queueIndex,
            comparisonsInRun = comparisonsInRun,
            runMoversDeltaByTrackId = runMoversDeltaByTrackId,
            updatedAtMs = updatedAtMs,
        )
        val existing = _progressBySession.value[sessionId]
        val updatedEntry = if (burst.hasProgress) {
            SavedSessionProgress(
                sessionId = sessionId,
                burst = burst,
                reorderDraft = existing?.reorderDraft,
            )
        } else {
            existing?.copy(burst = null)?.takeIf { it.hasActiveWork }
        }
        updateEntryLocked(sessionId, updatedEntry)
    }

    suspend fun clearBurstProgress(sessionId: String) = mutex.withLock {
        val existing = _progressBySession.value[sessionId] ?: return@withLock
        val updatedEntry = existing.copy(burst = null).takeIf { it.hasActiveWork }
        updateEntryLocked(sessionId, updatedEntry)
    }

    suspend fun saveReorderDraft(
        sessionId: String,
        orderedTrackIds: List<String>,
        initialTrackIds: List<String>,
        anchorTrackIds: Set<String>,
        isPostCardFinalize: Boolean,
        updatedAtMs: Long = System.currentTimeMillis(),
    ) = mutex.withLock {
        val draft = SavedReorderDraft(
            orderedTrackIds = orderedTrackIds,
            initialTrackIds = initialTrackIds,
            anchorTrackIds = anchorTrackIds.toList(),
            isPostCardFinalize = isPostCardFinalize,
            updatedAtMs = updatedAtMs,
        )
        val existing = _progressBySession.value[sessionId]
        val updatedEntry = if (draft.hasChanges) {
            SavedSessionProgress(
                sessionId = sessionId,
                burst = existing?.burst,
                reorderDraft = draft,
            )
        } else {
            existing?.copy(reorderDraft = null)?.takeIf { it.hasActiveWork }
        }
        updateEntryLocked(sessionId, updatedEntry)
    }

    suspend fun clearReorderDraft(sessionId: String) = mutex.withLock {
        val existing = _progressBySession.value[sessionId] ?: return@withLock
        val updatedEntry = existing.copy(reorderDraft = null).takeIf { it.hasActiveWork }
        updateEntryLocked(sessionId, updatedEntry)
    }

    suspend fun clearSession(sessionId: String) = mutex.withLock {
        if (sessionId !in _progressBySession.value) return@withLock
        updateEntryLocked(sessionId, null)
    }

    suspend fun retainOnly(validSessionIds: Set<String>) = mutex.withLock {
        val current = _progressBySession.value
        val filtered = current.filterKeys { it in validSessionIds }
        if (filtered.size == current.size) return@withLock
        persistLocked(filtered)
    }

    suspend fun clearAll() = mutex.withLock {
        if (_progressBySession.value.isEmpty() && !storeFile.exists()) return@withLock
        persistLocked(emptyMap())
    }

    private suspend fun updateEntryLocked(
        sessionId: String,
        updatedEntry: SavedSessionProgress?,
    ) {
        val next = LinkedHashMap(_progressBySession.value)
        if (updatedEntry == null || !updatedEntry.hasActiveWork) {
            next.remove(sessionId)
        } else {
            next[sessionId] = updatedEntry
        }
        if (next == _progressBySession.value) return
        persistLocked(next)
    }

    private suspend fun persistLocked(map: Map<String, SavedSessionProgress>) {
        withContext(Dispatchers.IO) {
            storeFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (map.isEmpty()) {
                if (storeFile.exists()) storeFile.delete()
            } else {
                val json = adapter.toJson(SessionProgressSnapshot(entries = map.values.toList()))
                val tmpFile = File(storeFile.parentFile, "${storeFile.name}.tmp")
                tmpFile.writeText(json)
                if (!tmpFile.renameTo(storeFile)) {
                    storeFile.writeText(json)
                    tmpFile.delete()
                }
            }
        }
        _progressBySession.value = map
    }

    private fun loadSync(): Map<String, SavedSessionProgress> {
        if (!storeFile.exists()) return emptyMap()
        return runCatching {
            adapter.fromJson(storeFile.readText())
                ?.entries
                .orEmpty()
                .filter { it.sessionId.isNotBlank() && it.hasActiveWork }
                .associateBy { it.sessionId }
        }.getOrDefault(emptyMap())
    }

    companion object {
        fun rehydrateBurst(
            saved: SavedBurstProgress,
            tracksById: Map<String, TrackEloEntity>,
        ): ResumedBurstState? {
            if (!saved.hasProgress) return null
            val hydratedQueue = ArrayList<PairwiseMatchup>(saved.matchups.size)
            var hydratedQueueIndex = 0
            saved.matchups.forEachIndexed { idx, item ->
                val trackA = tracksById[item.trackAId]
                val trackB = tracksById[item.trackBId]
                if (trackA != null && trackB != null && trackA.trackId != trackB.trackId) {
                    val bucket = runCatching { MatchupBucket.valueOf(item.bucketName) }
                        .getOrDefault(MatchupBucket.IN_SESSION_CLOSE)
                    hydratedQueue.add(
                        PairwiseMatchup(
                            trackA = trackA,
                            trackB = trackB,
                            bucket = bucket,
                        ),
                    )
                    if (idx < saved.queueIndex) {
                        hydratedQueueIndex++
                    }
                }
            }
            if (hydratedQueue.isEmpty() || hydratedQueueIndex !in hydratedQueue.indices) {
                return null
            }
            val hydratedMovers = LinkedHashMap<String, Pair<String, Double>>()
            for ((trackId, delta) in saved.runMoversDeltaByTrackId) {
                val track = tracksById[trackId] ?: continue
                hydratedMovers[trackId] = track.title to delta
            }
            return ResumedBurstState(
                queue = hydratedQueue,
                queueIndex = hydratedQueueIndex,
                comparisonsInRun = saved.comparisonsInRun.coerceAtLeast(0),
                runMovers = hydratedMovers,
            )
        }

        fun rehydrateReorderDraft(
            saved: SavedReorderDraft,
            expectedSessionTrackIds: Set<String>,
            tracksById: Map<String, TrackEloEntity>,
            expectedIsPostCardFinalize: Boolean,
        ): ResumedReorderDraftState? {
            if (!saved.hasChanges || saved.isPostCardFinalize != expectedIsPostCardFinalize) {
                return null
            }
            if (saved.orderedTrackIds.size != saved.initialTrackIds.size) return null
            if (saved.orderedTrackIds.toSet() != saved.initialTrackIds.toSet()) return null
            val anchorSet = saved.anchorTrackIds.toSet()
            val savedNonAnchorIds = saved.orderedTrackIds.filterTo(LinkedHashSet()) { it !in anchorSet }
            if (savedNonAnchorIds != expectedSessionTrackIds) return null

            val hydratedInitial = saved.initialTrackIds.mapNotNull { tracksById[it] }
            val hydratedOrdered = saved.orderedTrackIds.mapNotNull { tracksById[it] }
            if (hydratedInitial.size != saved.initialTrackIds.size ||
                hydratedOrdered.size != saved.orderedTrackIds.size
            ) {
                return null
            }
            return ResumedReorderDraftState(
                initialTracks = hydratedInitial,
                reorderTracks = hydratedOrdered,
                anchorTrackIds = anchorSet,
            )
        }
    }
}

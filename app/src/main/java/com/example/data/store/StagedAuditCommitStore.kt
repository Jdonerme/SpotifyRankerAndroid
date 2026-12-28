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

enum class StagedEditOp {
    ADD_TO_PLAYLIST,
    REMOVE_FROM_PLAYLIST,
    ADD_TO_LIKED_SONGS,
    REMOVE_FROM_LIKED_SONGS,
}

@JsonClass(generateAdapter = true)
data class StagedTrackOp(
    val op: StagedEditOp,
    val targetPlaylistId: String?, // null for Liked Songs
    val targetLabel: String,
    val track: NormalizedTrack,
)

@JsonClass(generateAdapter = true)
data class TrackIdMigrationSpec(
    val oldTrackId: String,
    val newTrack: NormalizedTrack,
    val oldTrack: NormalizedTrack? = null,
    val swapInLikedSongsIfPresent: Boolean = false,
)

@JsonClass(generateAdapter = true)
data class TrackTierChangeSpec(
    val trackId: String,
    val newTier: Int,
    val oldTier: Int,
    val newTier1Position: Int? = null,
)

@JsonClass(generateAdapter = true)
data class StagedAuditAction(
    val id: String,
    val summary: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val operations: List<StagedTrackOp>,
    val trackMigrations: List<TrackIdMigrationSpec> = emptyList(),
    val tierUpdates: List<TrackTierChangeSpec> = emptyList(),
    val appliedToLocalCache: Boolean = true,
)

@JsonClass(generateAdapter = true)
data class StagedAuditQueuePayload(
    val actions: List<StagedAuditAction> = emptyList(),
)

/**
 * Persistent on-device queue for Developer Cache Mode staged Audit edits.
 * Survives process death so users never lose staged playlist changes before committing in bulk.
 */
class StagedAuditCommitStore(
    private val queueFile: File,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(StagedAuditQueuePayload::class.java)
    private val mutex = Mutex()
    private val _actions = MutableStateFlow(loadSync())
    val actions: StateFlow<List<StagedAuditAction>> = _actions.asStateFlow()

    suspend fun enqueue(action: StagedAuditAction): List<StagedAuditAction> = mutex.withLock {
        val updated = _actions.value + action
        persistLocked(updated)
        updated
    }

    suspend fun popLast(): StagedAuditAction? = mutex.withLock {
        val current = _actions.value
        if (current.isEmpty()) return@withLock null
        val popped = current.last()
        persistLocked(current.dropLast(1))
        popped
    }

    suspend fun replaceAll(newActions: List<StagedAuditAction>) = mutex.withLock {
        persistLocked(newActions)
    }

    suspend fun clear(): List<StagedAuditAction> = mutex.withLock {
        val previous = _actions.value
        persistLocked(emptyList())
        previous
    }

    private suspend fun persistLocked(newActions: List<StagedAuditAction>) {
        withContext(Dispatchers.IO) {
            queueFile.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            if (newActions.isEmpty()) {
                if (queueFile.exists()) queueFile.delete()
            } else {
                queueFile.writeText(adapter.toJson(StagedAuditQueuePayload(actions = newActions)))
            }
        }
        _actions.value = newActions
    }

    fun protectedPlaylistIds(): Set<String> = collectProtectedPlaylistIds(_actions.value)

    private fun loadSync(): List<StagedAuditAction> {
        if (!queueFile.exists()) return emptyList()
        return runCatching {
            adapter.fromJson(queueFile.readText())?.actions.orEmpty()
        }.getOrDefault(emptyList())
    }

    companion object {
        fun collectProtectedPlaylistIds(actions: List<StagedAuditAction>): Set<String> {
            if (actions.isEmpty()) return emptySet()
            val ids = linkedSetOf<String>()
            for (action in actions) {
                if (!action.appliedToLocalCache) continue
                for (op in action.operations) {
                    val pid = op.targetPlaylistId?.trim().orEmpty()
                    if (pid.isNotEmpty()) {
                        ids.add(pid)
                    }
                }
            }
            return ids
        }
    }
}

package com.example.data.store

import com.example.domain.AuditResult
import com.example.domain.AuditSnapshot
import com.squareup.moshi.Moshi
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Persists the latest AuditResult (complete or partial) + any error banner to app-private storage
 * so background WorkManager results survive screen locks and app restarts.
 */
class AuditResultStore(
    private val snapshotFile: File,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(AuditSnapshot::class.java)
    private val _snapshot = MutableStateFlow(loadSync())
    val snapshot: StateFlow<AuditSnapshot> = _snapshot.asStateFlow()

    private fun loadSync(): AuditSnapshot {
        if (!snapshotFile.exists()) return AuditSnapshot()
        return runCatching { adapter.fromJson(snapshotFile.readText()) }.getOrNull() ?: AuditSnapshot()
    }

    suspend fun save(result: AuditResult?, error: String?) = withContext(Dispatchers.IO) {
        val next = AuditSnapshot(
            result = result,
            lastError = error,
            updatedAtMs = System.currentTimeMillis(),
        )
        snapshotFile.parentFile?.mkdirs()
        snapshotFile.writeText(adapter.toJson(next))
        _snapshot.value = next
    }

    suspend fun updateResult(transform: (AuditResult) -> AuditResult) = withContext(Dispatchers.IO) {
        val current = _snapshot.value
        val existing = current.result ?: return@withContext
        val updated = transform(existing)
        val next = current.copy(result = updated, updatedAtMs = System.currentTimeMillis())
        snapshotFile.parentFile?.mkdirs()
        snapshotFile.writeText(adapter.toJson(next))
        _snapshot.value = next
    }

    suspend fun clearError() = withContext(Dispatchers.IO) {
        val current = _snapshot.value
        if (current.lastError == null) return@withContext
        val next = current.copy(lastError = null)
        snapshotFile.writeText(adapter.toJson(next))
        _snapshot.value = next
    }
}

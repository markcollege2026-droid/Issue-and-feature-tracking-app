package io.github.markcollege2026droid.issuetracker.agentb.data.remote

import java.time.Instant

sealed class SyncResult<out T> {
    data class Success<T>(val data: T) : SyncResult<T>()
    data class Unauthorized(val message: String = "GitHub session expired or revoked. Please sign in again.") : SyncResult<Nothing>()
    data class RateLimited(val resetEpochSeconds: Long?, val message: String = "GitHub API rate limit exceeded.") : SyncResult<Nothing>()
    data class NetworkError(val message: String = "Network unavailable. Showing cached offline data.") : SyncResult<Nothing>()
    data class Error(val message: String) : SyncResult<Nothing>()
}

object IsoTimeParser {
    fun parseEpochMillis(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
    }
}

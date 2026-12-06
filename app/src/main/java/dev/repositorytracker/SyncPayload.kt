package dev.repositorytracker

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest

/**
 * Transport-neutral device-sync package format.
 *
 * A package is a versioned JSON document carrying one envelope per locally maintained record
 * (category, feature or bug) plus tombstone envelopes for deletions. Envelopes deliberately use
 * only the immutable GitHub user ID and GitHub repository ID as identity; they never contain
 * credentials, tokens, authentication-method identifiers or session state. The same envelopes are
 * the unit a future Firebase transport would upload and download (see docs/device-sync.md).
 */
const val SYNC_FORMAT = "repo-ledger-sync"
const val SYNC_SCHEMA_VERSION = 1
const val SYNC_MAX_PACKAGE_BYTES = 16 * 1024 * 1024
const val SYNC_MAX_RECORDS = 100_000
const val SYNC_MAX_TEXT = 500_000

/** Rejection of a sync package that must not be applied. The message is safe to show to the user. */
class SyncRejectException(message: String) : Exception(message)

@Serializable
data class CategoryPayload(
    val id: String, val userId: Long, val repoId: Long, val name: String, val nameKey: String,
    val type: String, val sortOrder: Long, val createdAt: Long
)

@Serializable
data class FeaturePayload(
    val id: String, val userId: Long, val repoId: Long, val title: String, val type: String,
    val categoryId: String, val description: String, val difficulty: String, val status: String,
    val priority: String, val effort: String, val target: String, val githubUrl: String,
    val notes: String, val criteria: String, val goal: String, val approach: String, val area: String,
    val blockers: String, val linkedSimpleId: String?, val risk: String, val reason: String,
    val replacement: String, val archived: Boolean, val sortOrder: Long, val createdAt: Long,
    val updatedAt: Long, val syncStatus: String
)

@Serializable
data class BugPayload(
    val id: String, val userId: Long, val repoId: Long, val issueId: Long?, val issueNumber: Int?,
    val issueUrl: String?, val title: String, val description: String, val severity: String,
    val status: String, val steps: String, val notes: String, val linkedItemId: String?,
    val archived: Boolean, val createdAt: Long, val updatedAt: Long, val syncStatus: String
)

@Serializable
data class SyncRepoRef(val repoId: Long, val owner: String = "", val name: String = "", val url: String = "")

@Serializable
data class SyncEnvelope(
    val schemaVersion: Int, val recordType: String, val recordId: String,
    val gitHubUserId: Long, val gitHubRepositoryId: Long, val revision: Long, val baseRevision: Long,
    val baseHash: String? = null, val contentHash: String, val modifiedAt: Long,
    val originDeviceId: String, val deleted: Boolean = false, val payload: JsonObject? = null,
    val previousHash: String? = null, val previousRevision: Long = 0
)

@Serializable
data class SyncPackage(
    val format: String, val packageId: String, val schemaVersion: Int, val createdAt: Long,
    val sourceDeviceId: String, val gitHubUserId: Long,
    val repositories: List<SyncRepoRef> = emptyList(),
    val records: List<SyncEnvelope> = emptyList(),
    val tombstones: List<SyncEnvelope> = emptyList()
)

/** Strict, deterministic JSON used for canonical payloads and hashes. */
val syncJson = Json { encodeDefaults = true; ignoreUnknownKeys = true }

fun Category.toPayload() = CategoryPayload(id, userId, repoId, name, nameKey, type, sortOrder, createdAt)
fun CategoryPayload.toCategory() = Category(id, userId, repoId, name, nameKey, type, sortOrder, createdAt)

fun Feature.toPayload() = FeaturePayload(
    id, userId, repoId, title, type, categoryId, description, difficulty, status, priority, effort,
    target, githubUrl, notes, criteria, goal, approach, area, blockers, linkedSimpleId, risk, reason,
    replacement, archived, sortOrder, createdAt, updatedAt, syncStatus
)

fun FeaturePayload.toFeature() = Feature(
    id, userId, repoId, title, type, categoryId, description, difficulty, status, priority, effort,
    target, githubUrl, notes, criteria, goal, approach, area, blockers, linkedSimpleId, risk, reason,
    replacement, archived, sortOrder, createdAt, updatedAt, syncStatus
)

fun Bug.toPayload() = BugPayload(
    id, userId, repoId, issueId, issueNumber, issueUrl, title, description, severity, status, steps,
    notes, linkedItemId, archived, createdAt, updatedAt, syncStatus
)

fun BugPayload.toBug() = Bug(
    id, userId, repoId, issueId, issueNumber, issueUrl, title, description, severity, status, steps,
    notes, linkedItemId, archived, createdAt, updatedAt, syncStatus
)

fun categoryPayloadJson(payload: CategoryPayload): String = syncJson.encodeToString(payload)
fun featurePayloadJson(payload: FeaturePayload): String = syncJson.encodeToString(payload)
fun bugPayloadJson(payload: BugPayload): String = syncJson.encodeToString(payload)

fun payloadJsonOf(recordType: String, payloadJson: String): JsonObject =
    syncJson.parseToJsonElement(payloadJson).jsonObject

/** Canonical payload JSON for any locally maintained record entity. */
fun canonicalPayloadJson(recordType: String, category: Category): String = categoryPayloadJson(category.toPayload())
fun canonicalPayloadJson(recordType: String, feature: Feature): String = featurePayloadJson(feature.toPayload())
fun canonicalPayloadJson(recordType: String, bug: Bug): String = bugPayloadJson(bug.toPayload())

fun decodeCategoryPayload(payload: JsonObject): CategoryPayload = syncJson.decodeFromJsonElement(payload)
fun decodeFeaturePayload(payload: JsonObject): FeaturePayload = syncJson.decodeFromJsonElement(payload)
fun decodeBugPayload(payload: JsonObject): BugPayload = syncJson.decodeFromJsonElement(payload)

fun decodeCategoryPayloadJson(json: String): CategoryPayload = syncJson.decodeFromString(json)
fun decodeFeaturePayloadJson(json: String): FeaturePayload = syncJson.decodeFromString(json)
fun decodeBugPayloadJson(json: String): BugPayload = syncJson.decodeFromString(json)

/** SHA-256 of the canonical payload JSON; identical content always yields the same hash. */
fun syncContentHash(canonicalPayloadJson: String): String =
    MessageDigest.getInstance("SHA-256").digest(canonicalPayloadJson.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** Stable natural identity used to deduplicate conflicts across repeated imports. */
fun syncConflictKey(recordType: String, recordId: String, localHash: String, remoteHash: String,
    localDeleted: Boolean, remoteDeleted: Boolean): String =
    syncContentHash("$recordType|$recordId|$localHash|$remoteHash|$localDeleted|$remoteDeleted")

object SyncPackageCodec {
    fun encode(pkg: SyncPackage): String = syncJson.encodeToString(pkg)

    /**
     * Parses and fully validates a package without touching any database. Throws
     * [SyncRejectException] with a user-safe explanation for corrupt, unsupported, mis-scoped or
     * credential-bearing input.
     */
    fun decode(text: String): SyncPackage {
        if (text.toByteArray(Charsets.UTF_8).size > SYNC_MAX_PACKAGE_BYTES) {
            throw SyncRejectException("This sync package is too large to import safely.")
        }
        rejectCredentialMaterial(text)
        val pkg = try {
            syncJson.decodeFromString<SyncPackage>(text)
        } catch (e: Exception) {
            throw SyncRejectException("This file is not a valid Repo Ledger sync package.")
        }
        validate(pkg)
        return pkg
    }

    fun decodeBytes(bytes: ByteArray): SyncPackage {
        if (bytes.size > SYNC_MAX_PACKAGE_BYTES) {
            throw SyncRejectException("This sync package is too large to import safely.")
        }
        return decode(String(bytes, Charsets.UTF_8))
    }

    private fun rejectCredentialMaterial(text: String) {
        val keyPattern = Regex("""(?i)"(access[_-]?token|refresh[_-]?token|password|client[_-]?secret|authorization|credential|api[_-]?key)"\s*:""")
        val valuePattern = Regex("""(github_pat_[A-Za-z0-9_]{20,}|ghu_[A-Za-z0-9]{20,}|ghr_[A-Za-z0-9]{20,})""")
        if (keyPattern.containsMatchIn(text) || valuePattern.containsMatchIn(text)) {
            throw SyncRejectException("This package appears to contain sign-in credentials and was rejected. Export a fresh package from Repo Ledger instead.")
        }
    }

    fun validate(pkg: SyncPackage) {
        if (pkg.format != SYNC_FORMAT) throw SyncRejectException("This file is not a Repo Ledger sync package.")
        if (pkg.schemaVersion > SYNC_SCHEMA_VERSION) {
            throw SyncRejectException("This package was created by a newer version of Repo Ledger. Update the app before importing it.")
        }
        if (pkg.schemaVersion < 1) throw SyncRejectException("This sync package has an unsupported format version.")
        if (pkg.packageId.isBlank() || pkg.packageId.length > 80) throw SyncRejectException("This sync package has no valid package identifier.")
        if (pkg.sourceDeviceId.isBlank() || pkg.sourceDeviceId.length > 80) throw SyncRejectException("This sync package has no valid source device identifier.")
        if (pkg.gitHubUserId <= 0) throw SyncRejectException("This sync package has no valid GitHub account identity.")
        if (pkg.records.size + pkg.tombstones.size > SYNC_MAX_RECORDS) {
            throw SyncRejectException("This sync package contains too many records to import safely.")
        }
        val repoIds = mutableSetOf<Long>()
        for (repo in pkg.repositories) {
            if (repo.repoId <= 0) throw SyncRejectException("This sync package contains an invalid repository identifier.")
            if (!repoIds.add(repo.repoId)) throw SyncRejectException("This sync package lists the same repository twice.")
            if (repo.owner.length > SYNC_MAX_TEXT || repo.name.length > SYNC_MAX_TEXT || repo.url.length > SYNC_MAX_TEXT) {
                throw SyncRejectException("This sync package contains oversized repository metadata.")
            }
        }
        val seenRecords = mutableSetOf<Pair<String, String>>()
        val seenTombstones = mutableSetOf<Pair<String, String>>()
        val categoryNameKeys = mutableSetOf<String>()
        val bugIssues = mutableSetOf<String>()
        for (envelope in pkg.records) {
            validateEnvelope(envelope, pkg, repoIds, deleted = false)
            if (!seenRecords.add(envelope.recordType to envelope.recordId)) {
                throw SyncRejectException("This sync package contains the same record twice.")
            }
            if (seenTombstones.contains(envelope.recordType to envelope.recordId)) {
                throw SyncRejectException("This sync package contains a record that is both present and deleted.")
            }
            val payload = envelope.payload!!
            when (envelope.recordType) {
                SYNC_CATEGORY -> {
                    val category = decodeCategoryPayload(payload)
                    val key = "${category.userId}:${category.repoId}:${category.nameKey}"
                    if (!categoryNameKeys.add(key)) throw SyncRejectException("This sync package contains duplicate categories.")
                }
                SYNC_BUG -> {
                    val bug = decodeBugPayload(payload)
                    if (bug.issueId != null) {
                        val key = "${bug.userId}:${bug.repoId}:${bug.issueId}"
                        if (!bugIssues.add(key)) throw SyncRejectException("This sync package contains duplicate tracked GitHub issues.")
                    }
                }
            }
        }
        for (envelope in pkg.tombstones) {
            validateEnvelope(envelope, pkg, repoIds, deleted = true)
            if (!seenTombstones.add(envelope.recordType to envelope.recordId)) {
                throw SyncRejectException("This sync package contains the same deletion twice.")
            }
            if (seenRecords.contains(envelope.recordType to envelope.recordId)) {
                throw SyncRejectException("This sync package contains a record that is both present and deleted.")
            }
            when (envelope.recordType) {
                SYNC_CATEGORY -> {
                    val category = decodeCategoryPayload(envelope.payload!!)
                    val key = "${category.userId}:${category.repoId}:${category.nameKey}"
                    if (!categoryNameKeys.add(key)) throw SyncRejectException("This sync package contains conflicting categories.")
                }
                SYNC_BUG -> {
                    val bug = decodeBugPayload(envelope.payload!!)
                    if (bug.issueId != null) {
                        val key = "${bug.userId}:${bug.repoId}:${bug.issueId}"
                        if (!bugIssues.add(key)) throw SyncRejectException("This sync package contains conflicting tracked GitHub issues.")
                    }
                }
            }
        }
    }

    private fun validateEnvelope(envelope: SyncEnvelope, pkg: SyncPackage, repoIds: Set<Long>, deleted: Boolean) {
        if (envelope.schemaVersion > SYNC_SCHEMA_VERSION || envelope.schemaVersion < 1) {
            throw SyncRejectException("This sync package contains an unsupported record format.")
        }
        if (envelope.recordType !in syncRecordTypes) throw SyncRejectException("This sync package contains an unknown record type.")
        if (envelope.recordId.isBlank() || envelope.recordId.length > 80) throw SyncRejectException("This sync package contains a record without a valid identifier.")
        if (envelope.gitHubUserId != pkg.gitHubUserId) throw SyncRejectException("This sync package mixes records from different GitHub accounts.")
        if (envelope.gitHubRepositoryId <= 0 || envelope.gitHubRepositoryId !in repoIds) {
            throw SyncRejectException("This sync package contains a record for a repository it does not declare.")
        }
        if (envelope.revision < 1 || envelope.baseRevision < 0 || envelope.baseRevision > envelope.revision) {
            throw SyncRejectException("This sync package contains a record with an invalid revision.")
        }
        if (envelope.previousRevision < 0 || envelope.previousRevision > envelope.revision) {
            throw SyncRejectException("This sync package contains a record with an invalid previous revision.")
        }
        if ((envelope.previousHash == null) != (envelope.previousRevision == 0L)) {
            throw SyncRejectException("This sync package contains inconsistent record ancestry.")
        }
        if (envelope.previousHash != null && envelope.previousHash.length != 64) {
            throw SyncRejectException("This sync package contains a malformed previous-version hash.")
        }
        if (envelope.baseHash != null && envelope.baseHash.length != 64) {
            throw SyncRejectException("This sync package contains a malformed base-version hash.")
        }
        if (envelope.modifiedAt < 0) throw SyncRejectException("This sync package contains a record with an invalid timestamp.")
        if (envelope.originDeviceId.isBlank() || envelope.originDeviceId.length > 80) {
            throw SyncRejectException("This sync package contains a record without a valid origin device.")
        }
        if (envelope.deleted != deleted) throw SyncRejectException("This sync package contains a malformed deletion record.")
        val payload = envelope.payload ?: throw SyncRejectException("This sync package contains a record without data.")
        val canonical = when (envelope.recordType) {
            SYNC_CATEGORY -> {
                val value = try { decodeCategoryPayload(payload) } catch (e: Exception) {
                    throw SyncRejectException("This sync package contains a malformed category record.")
                }
                if (value.id != envelope.recordId || value.userId != envelope.gitHubUserId || value.repoId != envelope.gitHubRepositoryId) {
                    throw SyncRejectException("This sync package contains a category whose identity does not match its envelope.")
                }
                if (value.name.isBlank() || value.type.isBlank() || !value.nameKey.endsWith(":${categoryKey(value.name)}")) {
                    throw SyncRejectException("This sync package contains a malformed category record.")
                }
                checkTextLengths(value.name, value.nameKey, value.type)
                categoryPayloadJson(value)
            }
            SYNC_FEATURE -> {
                val value = try { decodeFeaturePayload(payload) } catch (e: Exception) {
                    throw SyncRejectException("This sync package contains a malformed feature record.")
                }
                if (value.id != envelope.recordId || value.userId != envelope.gitHubUserId || value.repoId != envelope.gitHubRepositoryId) {
                    throw SyncRejectException("This sync package contains a feature whose identity does not match its envelope.")
                }
                if (value.title.isBlank() || value.categoryId.isBlank() || value.type.isBlank()) {
                    throw SyncRejectException("This sync package contains a malformed feature record.")
                }
                checkTextLengths(value.title, value.type, value.categoryId, value.description, value.difficulty,
                    value.status, value.priority, value.effort, value.target, value.githubUrl, value.notes,
                    value.criteria, value.goal, value.approach, value.area, value.blockers, value.risk,
                    value.reason, value.replacement, value.syncStatus, value.linkedSimpleId.orEmpty())
                featurePayloadJson(value)
            }
            else -> {
                val value = try { decodeBugPayload(payload) } catch (e: Exception) {
                    throw SyncRejectException("This sync package contains a malformed bug record.")
                }
                if (value.id != envelope.recordId || value.userId != envelope.gitHubUserId || value.repoId != envelope.gitHubRepositoryId) {
                    throw SyncRejectException("This sync package contains a bug whose identity does not match its envelope.")
                }
                if (value.title.isBlank()) throw SyncRejectException("This sync package contains a malformed bug record.")
                checkTextLengths(value.title, value.description, value.severity, value.status, value.steps,
                    value.notes, value.syncStatus, value.issueUrl.orEmpty(), value.linkedItemId.orEmpty())
                bugPayloadJson(value)
            }
        }
        if (envelope.contentHash != syncContentHash(canonical)) {
            throw SyncRejectException("This sync package failed its integrity check and was rejected without changes.")
        }
    }

    private fun checkTextLengths(vararg values: String) {
        if (values.any { it.length > SYNC_MAX_TEXT }) throw SyncRejectException("This sync package contains oversized record data.")
    }
}

package dev.repositorytracker

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** Schema-3 is intentionally not wired into the schema-2 device import/export service. */
const val SYNC_EVENT_SCHEMA_VERSION = 3
const val SYNC_V3_MAX_EVENTS = 10_000
const val SYNC_V3_MAX_EDGES = 50_000
const val SYNC_V3_MAX_REFERENCES = 10_000
const val SYNC_V3_MAX_DEPTH = 64
// Bound total backwards graph work across all reconciliation decisions.
const val SYNC_V3_MAX_REVIEW_TRAVERSAL = 2_000_000
private val wireJson = Json { encodeDefaults = true; ignoreUnknownKeys = false }

@Serializable
data class WireSource(val userId: Long, val repoId: Long, val recordType: String, val sourceId: String)

@Serializable
data class WireEvent(
    val eventId: String, val source: WireSource, val logicalId: String, val operation: String,
    val parents: List<String>, val deleted: Boolean, val payload: JsonObject, val payloadHash: String,
    val originDeviceId: String, val createdAt: Long, val ancestryUnknown: Boolean
)

/** An omitted event is an explicit history boundary, not proof that it exists or is an ancestor. */
@Serializable
data class WireExternalEvent(val eventId: String, val source: WireSource, val logicalId: String)

@Serializable
data class WireReviewedHead(val source: WireSource, val eventId: String)

@Serializable
data class WireReconciliation(val decisionEventId: String, val logicalId: String, val reviewed: List<WireReviewedHead>)

@Serializable
data class WireHead(val logicalId: String, val eventId: String)

@Serializable
data class SyncPackageV3(
    val format: String, val schemaVersion: Int, val packageId: String, val sourceDeviceId: String,
    val gitHubUserId: Long, val createdAt: Long, val repositories: List<WireRepoRef>,
    val events: List<WireEvent>, val externalParents: List<WireExternalEvent>,
    val heads: List<WireHead>, val reconciliations: List<WireReconciliation>
) {
    /** Declared repository IDs, derived from [repositories] (defect A keeps both in step). */
    val repositoryIds: List<Long> get() = repositories.map { it.repoId }
}

/**
 * A repository reference on the schema-3 wire (owner policy 2026-12-23, defect A): the file
 * carries every declared repository's ID and descriptive metadata. Canonical form is strictly
 * ascending [repoId]; every field is mandatory on the wire (no defaults), so a document that
 * omits any field is malformed and rejected without writes. Owner, name and URL values may be
 * empty when local metadata is unavailable; import can therefore create a placeholder with blank
 * descriptive fields. Repository ID remains the stable identity.
 */
@Serializable
data class WireRepoRef(
    val repoId: Long,
    val owner: String,
    val name: String,
    val url: String
)

sealed class DecodedSyncPackage {
    /** Schema-3 documents only: schema-1/2 files are rejected as of 2026-12-23 (defect C). */
    data class Events(val value: SyncPackageV3) : DecodedSyncPackage()
}

object SyncPackageV3Codec {
    private val types = setOf("category", "feature", "bug")
    private val operations = setOf("create", "edit", "delete", "restore", "resolve", "reconcile", "checkpoint")
    private val idPattern = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,79}")
    private val hashPattern = Regex("[0-9a-f]{64}")
    private val secretKey = Regex("""(?i)"(access[_-]?token|refresh[_-]?token|password|client[_-]?secret|authorization|credential|api[_-]?key)"\s*:""")
    private val secretValue = Regex("""(github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9]{20,})""")

    private fun reject(message: String): Nothing = throw SyncRejectException(message)
    private fun identifier(value: String) = idPattern.matches(value)
    private fun secrets(text: String) {
        if (secretKey.containsMatchIn(text) || secretValue.containsMatchIn(text))
            reject("This package appears to contain sign-in credentials.")
    }

    /** Sort object keys recursively; arrays retain order and JSON primitive spelling is retained. */
    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.entries.sortedBy { it.key }.associate { it.key to canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }
    fun canonicalPayload(payload: JsonObject): String {
        validatePayloadBounds(payload)
        return wireJson.encodeToString(JsonElement.serializer(), canonical(payload))
    }
    fun payloadHash(payload: JsonObject): String = MessageDigest.getInstance("SHA-256")
        .digest(canonicalPayload(payload).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun encode(pkg: SyncPackageV3): String {
        validate(pkg)
        val encoded = wireJson.encodeToJsonElement(SyncPackageV3.serializer(), pkg)
        val text = wireJson.encodeToString(JsonElement.serializer(), canonical(encoded))
        if (text.toByteArray(Charsets.UTF_8).size > SYNC_MAX_PACKAGE_BYTES) reject("This sync package is too large.")
        secrets(text)
        return text
    }

    fun decodeBytes(bytes: ByteArray): SyncPackageV3 {
        val text = decodeUtf8(bytes)
        return decode(text)
    }

    fun decode(text: String): SyncPackageV3 {
        if (text.length > SYNC_MAX_PACKAGE_BYTES || text.toByteArray(Charsets.UTF_8).size > SYNC_MAX_PACKAGE_BYTES)
            reject("This sync package is too large.")
        secrets(text)
        preflight(text)
        val result = try { wireJson.decodeFromString<SyncPackageV3>(text) }
            catch (_: Exception) { reject("This is not a valid schema-3 sync package.") }
        validate(result)
        // JSON escapes can hide credential-shaped text from the raw-input heuristic.
        secrets(wireJson.encodeToString(JsonElement.serializer(), canonical(wireJson.encodeToJsonElement(SyncPackageV3.serializer(), result))))
        return result
    }

    /** Explicit version dispatch; legacy payloads never acquire synthetic event IDs or parents. */
    fun decodeAny(bytes: ByteArray): DecodedSyncPackage {
        val text = decodeUtf8(bytes)
        preflight(text)
        val header = try { wireJson.parseToJsonElement(text) as? JsonObject }
            catch (_: Exception) { null } ?: reject("This is not a valid sync package.")
        val version = (header["schemaVersion"] as? JsonPrimitive)?.content?.toIntOrNull()
            ?: reject("This sync package has no valid schema version.")
        return when (version) {
            // Owner policy 2026-12-23 (defect C): no legacy decoding branch exists.
            1, 2 -> reject(SYNC_LEGACY_FORMAT_REJECTED)
            3 -> DecodedSyncPackage.Events(decode(text))
            else -> reject("Unsupported sync package version. Update Repo Ledger before importing.")
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String {
        if (bytes.size > SYNC_MAX_PACKAGE_BYTES) reject("This sync package is too large.")
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { reject("This sync package is not valid UTF-8.") }
    }

    fun validate(pkg: SyncPackageV3) {
        if (pkg.format != SYNC_FORMAT || pkg.schemaVersion != SYNC_EVENT_SCHEMA_VERSION)
            reject("Unsupported sync package version or format.")
        if (!identifier(pkg.packageId) || !identifier(pkg.sourceDeviceId) || pkg.gitHubUserId <= 0 || pkg.createdAt < 0)
            reject("This sync package has invalid package metadata.")
        if (pkg.repositoryIds.size > SYNC_V3_MAX_REFERENCES || pkg.events.size > SYNC_V3_MAX_EVENTS ||
            pkg.externalParents.size > SYNC_V3_MAX_REFERENCES || pkg.heads.size > SYNC_V3_MAX_EVENTS ||
            pkg.reconciliations.size > SYNC_V3_MAX_EVENTS)
            reject("This sync package has too many records or references.")
        // Defect A: each declared repository must carry valid, bounded metadata in canonical
        // ascending-ID order so encoding is deterministic. The descriptive values may be blank;
        // import uses the declared values without making them part of repository identity.
        var lastRepoId = 0L
        val seenRepoIds = mutableSetOf<Long>()
        for (repo in pkg.repositories) {
            if (repo.repoId <= 0)
                reject("This sync package contains an invalid repository identifier.")
            if (!seenRepoIds.add(repo.repoId))
                reject("This sync package lists the same repository twice.")
            if (repo.repoId < lastRepoId)
                reject("This sync package lists repositories out of order.")
            lastRepoId = repo.repoId
            if (repo.owner.length > SYNC_MAX_TEXT || repo.name.length > SYNC_MAX_TEXT ||
                repo.url.length > SYNC_MAX_TEXT)
                reject("This sync package contains oversized repository metadata.")
        }
        val repos = pkg.repositoryIds.toSet()
        fun source(s: WireSource) {
            if (s.userId != pkg.gitHubUserId || s.repoId !in repos || s.recordType !in types || !identifier(s.sourceId))
                reject("This sync package contains an invalid record scope or identity.")
        }
        data class Ref(val source: WireSource, val logicalId: String)
        val refs = mutableMapOf<String, Ref>()
        val events = mutableMapOf<String, WireEvent>()
        var edgeCount = 0L
        for (event in pkg.events) {
            source(event.source)
            if (!identifier(event.eventId) || !identifier(event.logicalId) || !identifier(event.originDeviceId) ||
                event.createdAt < 0 || event.operation !in operations || !hashPattern.matches(event.payloadHash))
                reject("This sync package contains malformed event metadata.")
            if (events.put(event.eventId, event) != null) reject("This sync package repeats an event ID.")
            refs[event.eventId] = Ref(event.source, event.logicalId)
            edgeCount += event.parents.size
            if (edgeCount > SYNC_V3_MAX_EDGES || event.parents.size > SYNC_V3_MAX_REFERENCES)
                reject("This sync package has too many parent edges.")
            if (event.parents.any { !identifier(it) || it == event.eventId } || event.parents.toSet().size != event.parents.size)
                reject("This sync package contains duplicate or invalid parent edges.")
            val count = event.parents.size
            if ((event.operation == "create" && (count != 0 || event.deleted || event.ancestryUnknown)) ||
                (event.operation == "checkpoint" && (count != 0 || !event.ancestryUnknown)) ||
                (event.operation in setOf("edit", "delete", "restore") && count != 1) ||
                (event.operation in setOf("resolve", "reconcile") && count < 2) ||
                (event.operation == "delete" && !event.deleted) ||
                (event.operation in setOf("edit", "restore") && event.deleted))
                reject("This sync package contains an invalid event state or parent count.")
            val p = event.payload
            validatePayloadBounds(p)
            val pid = p["id"] as? JsonPrimitive
            val user = p["userId"] as? JsonPrimitive
            val repo = p["repoId"] as? JsonPrimitive
            if (pid == null || !pid.isString || pid.content != event.source.sourceId ||
                user == null || user.isString || user.content.toLongOrNull() != event.source.userId ||
                repo == null || repo.isString || repo.content.toLongOrNull() != event.source.repoId)
                reject("An event payload does not match its scoped source identity.")
            // Require the actual schema-3 record shape, including all non-optional fields.
            // Business rules and relationship ownership still belong to the receiving service.
            try {
                when (event.source.recordType) {
                    "category" -> wireJson.decodeFromJsonElement(CategoryPayload.serializer(), p)
                    "feature" -> wireJson.decodeFromJsonElement(FeaturePayload.serializer(), p)
                    "bug" -> wireJson.decodeFromJsonElement(BugPayload.serializer(), p)
                }
            } catch (_: Exception) { reject("An event payload is missing or has invalid record fields.") }
            if (payloadHash(p) != event.payloadHash) reject("An event payload failed its integrity check.")
        }
        for (ref in pkg.externalParents) {
            source(ref.source)
            if (!identifier(ref.eventId) || !identifier(ref.logicalId) || refs.put(ref.eventId, Ref(ref.source, ref.logicalId)) != null)
                reject("This sync package repeats or misstates an event reference.")
        }
        val decisions = mutableMapOf<String, WireReconciliation>()
        var reviewedCount = 0L
        for (decision in pkg.reconciliations) {
            reviewedCount += decision.reviewed.size
            if (reviewedCount > SYNC_V3_MAX_EDGES) reject("This sync package has too many reviewed heads.")
            if (!identifier(decision.decisionEventId) || !identifier(decision.logicalId) ||
                decisions.put(decision.decisionEventId, decision) != null || decision.reviewed.size < 2 ||
                decision.reviewed.size > SYNC_V3_MAX_REFERENCES)
                reject("This sync package contains an invalid reconciliation decision.")
            val event = events[decision.decisionEventId] ?: reject("A reconciliation decision event is missing.")
            if (event.operation != "reconcile" || event.logicalId != decision.logicalId)
                reject("A reconciliation decision does not match its event.")
            if (decision.reviewed.map { it.eventId }.toSet().size != decision.reviewed.size ||
                decision.reviewed.map { it.source }.toSet().size != decision.reviewed.size ||
                decision.reviewed.map { it.eventId }.toSet() != event.parents.toSet() ||
                event.source !in decision.reviewed.map { it.source })
                reject("A reconciliation decision has contradictory reviewed identities or heads.")
            for (review in decision.reviewed) {
                source(review.source)
                val ref = refs[review.eventId] ?: reject("A reviewed head is missing its event or boundary.")
                if (ref.source != review.source || review.source.repoId != event.source.repoId ||
                    review.source.recordType != event.source.recordType)
                    reject("A reconciliation decision crosses record scope.")
            }
        }
        if (events.values.any { (it.operation == "reconcile") != (it.eventId in decisions) })
            reject("A reconciliation event is missing its decision.")
        val usedExternal = mutableSetOf<String>()
        for (event in pkg.events) for (parentId in event.parents) {
            val parent = refs[parentId] ?: reject("An event parent is missing its event or explicit history boundary.")
            if (parentId !in events) usedExternal += parentId
            if (parent.source.userId != event.source.userId || parent.source.repoId != event.source.repoId ||
                parent.source.recordType != event.source.recordType)
                reject("An event parent crosses account, repository or record type.")
            if (event.operation != "reconcile" && parent.logicalId != event.logicalId)
                reject("An event parent has a different logical identity.")
            // A boundary has no payload/state: never infer its deleted state.
            val includedParent = events[parentId]
            if (includedParent != null && (
                    (event.operation in setOf("edit", "delete") && includedParent.deleted) ||
                    (event.operation == "restore" && !includedParent.deleted)))
                reject("An event operation is inconsistent with its included parent state.")
        }
        if (pkg.externalParents.any { it.eventId !in usedExternal }) reject("This sync package has an unused history boundary.")
        // Iterative Kahn traversal, bounded by event and edge limits; external parents are unknown leaves.
        val indegree = events.mapValues { (_, e) -> e.parents.count { it in events } }.toMutableMap()
        val children = mutableMapOf<String, MutableList<String>>()
        for (event in pkg.events) for (p in event.parents) if (p in events) children.getOrPut(p) { mutableListOf() }.add(event.eventId)
        val queue = java.util.ArrayDeque<String>()
        indegree.filterValues { it == 0 }.keys.forEach(queue::add)
        var visited = 0
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst(); visited++
            for (child in children[id].orEmpty()) {
                val n = indegree.getValue(child) - 1; indegree[child] = n
                if (n == 0) queue.add(child)
            }
        }
        if (visited != events.size) reject("This sync package contains a cyclic event graph.")

        // Reviewed heads are snapshots at decision time, not necessarily current heads. A
        // later concurrent branch is legitimate. But if one reviewed head descends from
        // another, the decision itself necessarily knows the older one was superseded.
        var reviewWork = 0L
        for (decision in pkg.reconciliations) {
            val reviewedIds = decision.reviewed.map { it.eventId }.toSet()
            val pending = java.util.ArrayDeque<String>()
            val seen = mutableSetOf<String>()
            reviewedIds.forEach { pending.add(it) }
            while (pending.isNotEmpty()) {
                val current = pending.removeFirst()
                if (!seen.add(current)) continue
                if (++reviewWork > SYNC_V3_MAX_REVIEW_TRAVERSAL)
                    reject("This sync package has too much reconciliation history to validate safely.")
                for (parent in events[current]?.parents.orEmpty()) {
                    if (++reviewWork > SYNC_V3_MAX_REVIEW_TRAVERSAL)
                        reject("This sync package has too much reconciliation history to validate safely.")
                    if (parent in reviewedIds)
                        reject("A reconciliation reviews a head already superseded by another reviewed head.")
                    if (parent in events) pending.add(parent)
                }
            }
        }
        val seenHeads = mutableSetOf<Pair<String, String>>()
        for (head in pkg.heads) {
            val event = events[head.eventId] ?: reject("A package head does not refer to an included event.")
            if (head.logicalId != event.logicalId || !seenHeads.add(head.logicalId to head.eventId))
                reject("This sync package has an invalid or duplicate head.")
            if (!children[head.eventId].isNullOrEmpty())
                reject("A declared package head has an included descendant.")
        }
    }

    private fun validatePayloadBounds(root: JsonObject) {
        val pending = java.util.ArrayDeque<Pair<JsonElement, Int>>()
        pending.add(root to 0)
        var nodes = 0
        while (pending.isNotEmpty()) {
            val (value, depth) = pending.removeFirst()
            if (++nodes > SYNC_V3_MAX_EDGES || depth > SYNC_V3_MAX_DEPTH)
                reject("An event payload is too complex.")
            when (value) {
                is JsonObject -> {
                    if (value.keys.any { it.length > SYNC_MAX_TEXT || !wellFormedUnicode(it) })
                        reject("An event payload field is too large or contains invalid Unicode.")
                    value.values.forEach { pending.add(it to depth + 1) }
                }
                is JsonArray -> value.forEach { pending.add(it to depth + 1) }
                is JsonPrimitive -> if (value.content.length > SYNC_MAX_TEXT || !wellFormedUnicode(value.content))
                    reject("An event payload field is too large or contains invalid Unicode.")
            }
        }
    }
    private fun preflight(text: String) { JsonPreflight(text).check() }
}

/** Bounded lexical preflight rejects duplicate keys and large root arrays before object decoding. */
private class JsonPreflight(private val text: String) {
    private var i = 0
    private var parentEdges = 0L
    private var reviewedHeads = 0L
    private fun bad(): Nothing = throw SyncRejectException("This sync package contains malformed or ambiguous JSON.")
    private fun ws() { while (i < text.length && text[i] in " \n\r\t") i++ }
    private fun string(): String {
        if (i >= text.length || text[i] != '"') bad()
        val start = i++
        while (i < text.length) {
            val ch = text[i++]
            if (ch == '"') {
                val decoded = try { Json.decodeFromString<String>(text.substring(start, i)) } catch (_: Exception) { bad() }
                if (!wellFormedUnicode(decoded)) bad()
                return decoded
            }
            if (ch == '\\') { if (i >= text.length) bad(); i++ }
            else if (ch.code < 0x20) bad()
        }
        bad()
    }
    fun check() { value(0, null); ws(); if (i != text.length) bad() }
    private fun value(depth: Int, rootKey: String?) {
        if (depth > SYNC_V3_MAX_DEPTH) throw SyncRejectException("This sync package is nested too deeply.")
        ws(); if (i >= text.length) bad()
        when (text[i]) {
            '{' -> {
                i++; ws(); val seen = mutableSetOf<String>()
                if (i < text.length && text[i] == '}') { i++; return }
                while (true) {
                    ws(); val key = string(); if (!seen.add(key)) bad()
                    ws(); if (i >= text.length || text[i++] != ':') bad()
                    value(depth + 1, if (depth == 0 || depth == 2) key else null)
                    ws(); if (i >= text.length) bad()
                    when (text[i++]) { '}' -> return; ',' -> Unit; else -> bad() }
                }
            }
            '[' -> {
                i++; ws(); var count = 0
                if (i < text.length && text[i] == ']') { i++; return }
                val limit = when (rootKey) {
                    "events", "heads", "reconciliations" -> SYNC_V3_MAX_EVENTS
                    "externalParents", "repositories" -> SYNC_V3_MAX_REFERENCES
                    "records", "tombstones" -> SYNC_MAX_RECORDS
                    else -> SYNC_V3_MAX_EDGES
                }
                while (true) {
                    if (++count > limit) throw SyncRejectException("This sync package has too many items.")
                    if (depth == 3 && rootKey == "parents" && ++parentEdges > SYNC_V3_MAX_EDGES)
                        throw SyncRejectException("This sync package has too many parent edges.")
                    if (depth == 3 && rootKey == "reviewed" && ++reviewedHeads > SYNC_V3_MAX_EDGES)
                        throw SyncRejectException("This sync package has too many reviewed heads.")
                    value(depth + 1, null)
                    ws(); if (i >= text.length) bad()
                    when (text[i++]) { ']' -> return; ',' -> Unit; else -> bad() }
                }
            }
            '"' -> { string() }
            else -> {
                val start = i
                while (i < text.length && text[i] !in ",]} \n\r\t") i++
                if (i == start) bad()
                // The JSON parser performs final primitive validation.
            }
        }
    }
}

/** Reject unpaired UTF-16 surrogates before UTF-8 hashing can replace them with '?'. */
private fun wellFormedUnicode(value: String): Boolean {
    var i = 0
    while (i < value.length) {
        val c = value[i++]
        if (Character.isHighSurrogate(c)) {
            if (i >= value.length || !Character.isLowSurrogate(value[i++])) return false
        } else if (Character.isLowSurrogate(c)) return false
    }
    return true
}

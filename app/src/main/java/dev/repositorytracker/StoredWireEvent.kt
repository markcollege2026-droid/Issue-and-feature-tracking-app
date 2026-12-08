package dev.repositorytracker

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * Versioned v7 storage encoding. This is a representation, not an insertion/authorization service.
 * Historical rows without this exact envelope are deliberately not interpreted as wire events.
 */
@Serializable
private data class StoredWireEventV1(val format: String, val version: Int, val event: WireEvent)

internal data class StoredEvent(val row: SyncEventRow, val parents: List<SyncEventParentRow>)

internal object StoredWireEventCodec {
    private const val FORMAT = "repo-ledger-stored-wire-event"
    private const val VERSION = 1
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }

    /** Preserve parent order in the envelope; edge rows are an independently checked index. */
    fun store(event: WireEvent, legacyOrigin: Boolean = false): StoredEvent {
        require(event.parents.size == event.parents.toSet().size && event.eventId !in event.parents) {
            "Duplicate or self-referencing event parents."
        }
        val canonicalPayload = SyncPackageV3Codec.canonicalPayload(event.payload)
        require(SyncPackageV3Codec.payloadHash(event.payload) == event.payloadHash) { "Event payload digest mismatch." }
        val canonicalEvent = event.copy(payload = json.parseToJsonElement(canonicalPayload).jsonObject)
        val encoded = json.encodeToString(StoredWireEventV1(FORMAT, VERSION, canonicalEvent))
        val source = event.source
        return StoredEvent(
            SyncEventRow(event.eventId, source.userId, source.repoId, source.recordType, source.sourceId,
                event.operation, encoded, event.payloadHash, event.originDeviceId, event.createdAt,
                event.ancestryUnknown, legacyOrigin),
            event.parents.map { SyncEventParentRow(event.eventId, it, source.userId, source.repoId, source.recordType) }
        )
    }

    /** Fail closed on unknown, noncanonical, inconsistent, or incomplete storage representations. */
    fun load(row: SyncEventRow, parents: List<SyncEventParentRow>): WireEvent {
        val envelope = try { json.decodeFromString<StoredWireEventV1>(row.payloadJson) }
            catch (e: Exception) { throw IllegalArgumentException("Unsupported or malformed stored event.", e) }
        require(envelope.format == FORMAT && envelope.version == VERSION) { "Unsupported stored event version." }
        val expected = store(envelope.event, row.legacyOrigin)
        // Re-encoding exactly also rejects duplicate JSON keys and alternate ambiguous encodings.
        require(expected.row == row) { "Stored event metadata or canonical encoding is inconsistent." }
        require(parents.size == expected.parents.size && parents.toSet() == expected.parents.toSet()) {
            "Stored event parent index is inconsistent."
        }
        return envelope.event
    }
}

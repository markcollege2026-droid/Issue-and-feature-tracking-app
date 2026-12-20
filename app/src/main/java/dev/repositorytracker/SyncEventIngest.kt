package dev.repositorytracker

/**
 * Idempotent ingestion of incoming wire events (plan P2, I4): storing the same event twice
 * changes nothing, an event ID collision with different storage bytes fails closed, and every
 * parent edge is stored — including edges to declared history boundaries, which stay unknown
 * until their event arrives. Only events and parent edges are written; identity rows, heads
 * and seals belong to the coordinator (plan section 5.2). Requires the caller's Room
 * transaction so ingestion commits with the rest of an import or not at all (I13).
 */
internal object SyncEventIngest {

    /**
     * Store [events] (any order — out-of-order delivery is fine) and return how many events
     * were newly written. [external] holds the package's declared boundary IDs, which are
     * legitimately referenced without being contained in the package.
     */
    suspend fun ingest(db: TrackerDatabase, events: List<WireEvent>, external: Set<String>): Int {
        check(db.inTransaction()) { "Event ingestion requires a Room transaction." }
        val dao = db.syncEventDao()
        var stored = 0
        for (event in events) {
            val storedEvent = StoredWireEventCodec.store(event, legacyOrigin = event.operation == "checkpoint")
            val existing = dao.event(event.eventId)
            if (existing != null) {
                if (existing != storedEvent.row ||
                    dao.parents(event.eventId).toSet() != storedEvent.parents.toSet()
                ) {
                    throw SyncRejectException(
                        "This package repeats an event identifier with different contents. No data was changed.")
                }
                continue
            }
            dao.insertEvent(storedEvent.row)
            storedEvent.parents.forEach { dao.insertEventParent(it) }
            stored++
        }
        // Parents closure: every referenced parent is stored here, declared as an explicit
        // boundary, or already known locally; anything else is a broken or lying package.
        for (event in events) {
            for (parent in event.parents) {
                if (parent in external) continue
                if (dao.event(parent) == null) throw SyncRejectException(
                    "This package references an event it does not contain. No data was changed.")
            }
        }
        return stored
    }
}

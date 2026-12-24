package dev.repositorytracker

/**
 * Pure causal graph reasoning for Stage 4 (plan section 5.3). Nothing here reads a database
 * or writes anything: callers supply a read-only [GraphView] over the union of stored events
 * and an incoming package's events, and every traversal is bounded by a shared [Budget] (I15).
 */

/** Why two record frontiers stand in a given relation. */
internal enum class FrontierRelation {
    /** Every incoming head is already a local head: nothing to ingest into the frontier. */
    SAME,
    /** Every incoming head is proven inside local history: ingest for history, no change (I10). */
    STALE,
    /** Every local head is proven upstream of the shown incoming head: apply it (I9). */
    FAST_FORWARD,
    /** A proven pair with neither direction: conflict, never fast-forward (I11). */
    CONCURRENT,
    /** The relation depends on an external boundary or a missing parent: conflict (I11). */
    UNKNOWN,
}

/** A node visible to the bounded traversal. */
internal sealed interface GraphNode {
    data class Event(val parents: List<String>) : GraphNode

    /** Explicit history boundary: ancestry beyond it is unknown, never evidence of anything. */
    data object Boundary : GraphNode

    /** Referenced but unknown to this view. */
    data object Missing : GraphNode
}

/** Read-only lookup for one event ID. */
internal fun interface GraphView {
    fun node(eventId: String): GraphNode
}

/**
 * Remaining node/edge budget for one comparison (I15). Exhausting it fails closed with
 * [SyncRejectException]: a traversal that cannot finish is never treated as proven either way.
 */
internal class Budget(private var remaining: Long) {
    fun spend(nodes: Int = 1) {
        remaining -= nodes
        if (remaining < 0) throw SyncRejectException(
            "This package's event history is too large to compare safely. No data was changed.")
    }
}

internal object SyncEventGraph {

    /**
     * true = proven ancestor (reflexive), false = proven not an ancestor, null = unknown
     * (the walk hit an external boundary or a missing event, so absence cannot be proven).
     */
    fun provenAncestor(view: GraphView, ancestor: String, descendant: String, budget: Budget): Boolean? {
        budget.spend()
        if (view.node(ancestor) !is GraphNode.Event) return null
        if (ancestor == descendant) return true
        var hitUnknown = false
        val seen = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack.addLast(descendant)
        while (stack.isNotEmpty()) {
            val id = stack.removeLast()
            if (!seen.add(id)) continue
            budget.spend()
            when (val node = view.node(id)) {
                is GraphNode.Event -> for (parent in node.parents) {
                    if (parent == ancestor) return true
                    stack.addLast(parent)
                }
                GraphNode.Boundary, GraphNode.Missing -> hitUnknown = true
            }
        }
        return if (hitUnknown) null else false
    }

    /**
     * Compare one record's local frontier [local] with an incoming frontier [incoming] whose
     * envelope matches head [incomingShown] (plan section 5.3). [equalStateLocalHeads] carries
     * the local heads the caller found canonically equal-state to the shown payload (D4-3);
     * equality itself is payload work, not graph work. All traversal shares one [Budget].
     */
    fun compare(
        view: GraphView,
        local: Set<String>,
        incoming: Set<String>,
        incomingShown: String,
        equalStateLocalHeads: Set<String> = emptySet(),
        budget: Budget = Budget(SYNC_V3_MAX_REVIEW_TRAVERSAL.toLong()),
    ): FrontierRelation {
        require(local.isNotEmpty() && incoming.isNotEmpty() && incomingShown in incoming) {
            "Frontier comparison needs non-empty frontiers and a shown head inside the incoming set."
        }
        if (incoming.all { it in local }) return FrontierRelation.SAME
        // Stale: every incoming head is already inside local history (proven, or itself local).
        if (incoming.all { i -> local.any { l -> provenAncestor(view, i, l, budget) == true } }) {
            return FrontierRelation.STALE
        }
        // Fast-forward: every local head is proven upstream of the shown head, or is itself
        // equal-state to it under D4-3. One unproven or concurrent local head refuses it.
        if (local.all { l ->
                l in equalStateLocalHeads || provenAncestor(view, l, incomingShown, budget) == true
            }
        ) {
            return FrontierRelation.FAST_FORWARD
        }
        // Concurrent when a proven pair has neither direction; anything left is unknown (I11).
        for (l in local) {
            for (i in incoming) {
                val localUpstream = provenAncestor(view, l, i, budget)
                val incomingUpstream = provenAncestor(view, i, l, budget)
                if (localUpstream == false && incomingUpstream == false) {
                    return FrontierRelation.CONCURRENT
                }
            }
        }
        return FrontierRelation.UNKNOWN
    }
}

/**
 * The head of [envelope]'s source whose event carries exactly the envelope's state — the
 * head the shown state came from (plan section 5.2). Ties break by event ID so every caller
 * (planner, frontier move, import proof) picks the same head. Null means the package's
 * records and graph disagree, which [eventPathUsable] prevents before any caller asks.
 */
internal fun envelopeMatchingHead(
    eventsById: Map<String, WireEvent>,
    headsBySource: Map<WireSource, List<WireHead>>,
    envelope: SyncEnvelope,
): WireHead? {
    val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
        envelope.recordType, envelope.recordId)
    val payload = envelope.payload ?: return null
    return headsBySource[source].orEmpty()
        .filter { head ->
            val event = eventsById[head.eventId] ?: return@filter false
            event.deleted == envelope.deleted &&
                event.payload != null &&
                runCatching {
                    SyncPackageV3Codec.canonicalPayload(event.payload) ==
                        SyncPackageV3Codec.canonicalPayload(payload)
                }.getOrDefault(false)
        }
        .minByOrNull { it.eventId }
}

/**
 * The plan section 5.2 gate for taking the event path: the package's records and its graph
 * must describe exactly the same state — the same source sets, and every envelope equal to
 * one of its source's heads (same canonical payload and live/deleted flag). Anything else
 * is rejected by the entry points before any transaction — the schema-2 planner is never
 * routed (Stage 4 targeted corrections).
 */
internal fun eventPathUsable(pkg: SyncPackage): Boolean {
    // requireSchemaThree rejects schema-1/2 packages earlier; only schema-3
    // packages carrying an event graph ever reach this predicate.
    if (pkg.schemaVersion != SYNC_SCHEMA_VERSION) return false
    val graph = pkg.eventGraph ?: return false
    val eventsById = graph.events.associateBy { it.eventId }
    val headsBySource = mutableMapOf<WireSource, MutableList<WireHead>>()
    for (head in graph.heads) {
        val event = eventsById[head.eventId] ?: return false
        if (event.logicalId != head.logicalId) return false
        headsBySource.getOrPut(event.source) { mutableListOf() } += head
    }
    val envelopes = pkg.records + pkg.tombstones
    val envelopeSources = mutableSetOf<WireSource>()
    for (envelope in envelopes) {
        val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
            envelope.recordType, envelope.recordId)
        if (!envelopeSources.add(source)) return false
        val heads = headsBySource[source] ?: return false
        val payload = envelope.payload ?: return false
        val matches = heads.any { head ->
            val event = eventsById[head.eventId] ?: return@any false
            if (event.deleted != envelope.deleted) return@any false
            try {
                SyncPackageV3Codec.canonicalPayload(event.payload) ==
                    SyncPackageV3Codec.canonicalPayload(payload)
            } catch (e: SyncRejectException) {
                false
            }
        }
        if (!matches) return false
    }
    return headsBySource.keys == envelopeSources
}

package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * GR rows of the section 9 matrix: pure bounded reachability and frontier comparison
 * (SyncEventGraph) plus idempotent ingestion with collision check and parents closure
 * (SyncEventIngest). Nothing in production calls these modules yet (plan P2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SyncEventGraphTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "sync-event-graph-test.db"
    private lateinit var db: TrackerDatabase

    @Before fun setup() {
        context.deleteDatabase(name)
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase(name)
    }

    // ---------------------------------------------------------------- graph fixtures

    private fun view(vararg nodes: Pair<String, GraphNode>): GraphView {
        val map = nodes.toMap()
        return GraphView { id -> map[id] ?: GraphNode.Missing }
    }

    /** A first-parent chain: ids[0] is the root, each later event's parent is the previous. */
    private fun chainView(vararg ids: String): GraphView = view(*ids.mapIndexed { i, id ->
        id to GraphNode.Event(if (i == 0) emptyList() else listOf(ids[i - 1]))
    }.toTypedArray())

    private fun budget() = Budget(10_000)

    // ---------------------------------------------------------------- GR1–GR7: reasoning

    @Test fun gr1SameEventIsProvenAndFrontiersMatch() {
        val v = chainView("a", "b")
        assertEquals(true, SyncEventGraph.provenAncestor(v, "b", "b", budget()))
        assertEquals(FrontierRelation.SAME,
            SyncEventGraph.compare(v, setOf("b"), setOf("b"), "b"))
    }

    @Test fun gr2StaleAncestorIsProvenAndNeedsNoWorkspaceChange() {
        val v = chainView("a", "b", "c")
        assertEquals(true, SyncEventGraph.provenAncestor(v, "b", "c", budget()))
        assertEquals(false, SyncEventGraph.provenAncestor(v, "c", "b", budget()))
        assertEquals(FrontierRelation.STALE,
            SyncEventGraph.compare(v, setOf("c"), setOf("b"), "b"))
    }

    @Test fun gr3DescendantFastForwards() {
        val v = chainView("a", "b")
        assertEquals(true, SyncEventGraph.provenAncestor(v, "a", "b", budget()))
        assertEquals(FrontierRelation.FAST_FORWARD,
            SyncEventGraph.compare(v, setOf("a"), setOf("b"), "b"))
    }

    @Test fun gr4ConcurrentHeadsConflict() {
        val v = view(
            "r" to GraphNode.Event(emptyList()),
            "l" to GraphNode.Event(listOf("r")),
            "i" to GraphNode.Event(listOf("r")),
        )
        assertEquals(FrontierRelation.CONCURRENT,
            SyncEventGraph.compare(v, setOf("l"), setOf("i"), "i"))
    }

    @Test fun gr5MultiHeadLocalFrontierFastForwardsOnlyWhenEveryHeadIsCovered() {
        // A child of only one local head leaves the other fork unresolved: concurrent.
        val childOfOne = view(
            "r" to GraphNode.Event(emptyList()),
            "l1" to GraphNode.Event(listOf("r")),
            "l2" to GraphNode.Event(listOf("r")),
            "n" to GraphNode.Event(listOf("l1")),
        )
        assertEquals(FrontierRelation.CONCURRENT,
            SyncEventGraph.compare(childOfOne, setOf("l1", "l2"), setOf("n"), "n"))
        // A resolve naming both heads covers the whole frontier.
        val joined = view(
            "r" to GraphNode.Event(emptyList()),
            "l1" to GraphNode.Event(listOf("r")),
            "l2" to GraphNode.Event(listOf("r")),
            "n" to GraphNode.Event(listOf("l1", "l2")),
        )
        assertEquals(FrontierRelation.FAST_FORWARD,
            SyncEventGraph.compare(joined, setOf("l1", "l2"), setOf("n"), "n"))
        // D4-3: a local head not upstream of the shown head but equal-state to it still
        // allows the fast-forward; equality itself is the caller's payload work.
        val fork = view(
            "r" to GraphNode.Event(emptyList()),
            "l1" to GraphNode.Event(listOf("r")),
            "l2" to GraphNode.Event(listOf("r")),
            "n" to GraphNode.Event(listOf("l2")),
        )
        assertEquals(FrontierRelation.CONCURRENT,
            SyncEventGraph.compare(fork, setOf("l1", "l2"), setOf("n"), "n"))
        assertEquals(FrontierRelation.FAST_FORWARD,
            SyncEventGraph.compare(fork, setOf("l1", "l2"), setOf("n"), "n",
                equalStateLocalHeads = setOf("l1")))
    }

    @Test fun gr6ExternalBoundaryMakesTheRelationUnknown() {
        val v = view(
            "l" to GraphNode.Event(listOf("ext")),
            "i" to GraphNode.Event(emptyList()),
        )
        // Walking into the boundary proves nothing; walking away from it proves absence.
        assertNull(SyncEventGraph.provenAncestor(v, "i", "l", budget()))
        assertEquals(false, SyncEventGraph.provenAncestor(v, "l", "i", budget()))
        assertEquals(FrontierRelation.UNKNOWN,
            SyncEventGraph.compare(v, setOf("l"), setOf("i"), "i"))
    }

    @Test fun gr7EqualPayloadsAtDifferentEventIdsAreConcurrentByGraph() {
        // Two unrelated creates with byte-identical payloads: the graph proves concurrency
        // (neither is an ancestor of the other); the equal-state join is the caller's D4-3
        // decision made from canonical payloads, never from this module.
        val v = view(
            "x" to GraphNode.Event(emptyList()),
            "y" to GraphNode.Event(emptyList()),
        )
        assertEquals(FrontierRelation.CONCURRENT,
            SyncEventGraph.compare(v, setOf("x"), setOf("y"), "y"))
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
            Category(id = "same", userId = 10, repoId = 42, name = "T", nameKey = "Add:same")))
        val samePayload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
            Category(id = "same", userId = 10, repoId = 42, name = "T", nameKey = "Add:same")))
        assertEquals(payload, samePayload)
    }

    // ---------------------------------------------------------------- GR8–GR10: limits

    @Test fun gr8TraversalBudgetFailsClosedAndSixtyFourLevelPayloadsAreRejected() {
        val ids = (0 until 40).map { "e$it" }.toTypedArray()
        val deep = chainView(*ids)
        // A budget smaller than the chain refuses instead of guessing (I15).
        try {
            SyncEventGraph.provenAncestor(deep, "e0", "e39", Budget(10))
            throw AssertionError("expected the traversal budget to fail closed")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.contains("too large"))
        }
        // With a realistic budget the same chain resolves normally.
        assertEquals(true, SyncEventGraph.provenAncestor(deep, "e0", "e39", Budget(10_000)))
        // The 64-level payload limit (SYNC_V3_MAX_DEPTH) rejects over-deep JSON outright.
        var deepPayload: JsonObject = JsonObject(mapOf("leaf" to JsonPrimitive("x")))
        repeat(SYNC_V3_MAX_DEPTH + 8) { deepPayload = JsonObject(mapOf("n" to deepPayload)) }
        try {
            SyncPackageV3Codec.canonicalPayload(deepPayload)
            throw AssertionError("expected the payload depth limit to reject the payload")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.contains("too complex"))
        }
    }

    @Test fun gr9CyclesTerminateAndAreRejectedByTheCodec() {
        // The pure walk must terminate on a cyclic view instead of looping forever.
        val cyclic = view(
            "a" to GraphNode.Event(listOf("b")),
            "b" to GraphNode.Event(listOf("a")),
            "root" to GraphNode.Event(emptyList()),
        )
        assertEquals(true, SyncEventGraph.provenAncestor(cyclic, "a", "b", budget()))
        assertEquals(false, SyncEventGraph.provenAncestor(cyclic, "root", "a", budget()))
        // The codec rejects cyclic packages before any traversal sees them.
        val src = WireSource(10, 42, SYNC_CATEGORY, "r1")
        fun event(id: String, parents: List<String>, op: String): WireEvent {
            val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
                Category(id = "r1", userId = 10, repoId = 42, name = "T", nameKey = "Add:r1")))
            return WireEvent(id, src, logicalIdFor(RecordKey(10, 42, SYNC_CATEGORY, "r1")),
                op, parents, false, payload, SyncPackageV3Codec.payloadHash(payload),
                "device", 100, false)
        }
        val one = event("one", listOf("two"), "edit")
        val two = event("two", listOf("one"), "edit")
        try {
            SyncPackageV3Codec.validate(SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION,
                "pkg-gr9", "device", 10, 100, listOf(WireRepoRef(42, "team", "test", "")),
                listOf(one, two), emptyList(), emptyList(), emptyList()))
            throw AssertionError("expected a cyclic package to be rejected")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.contains("cyclic"))
        }
    }

    @Test fun gr10CrossScopeParentsAreRejectedByCodecAndIngestion() {
        val src = WireSource(10, 42, SYNC_CATEGORY, "r1")
        val otherRepo = src.copy(repoId = 43)
        fun event(id: String, source: WireSource, parents: List<String>, op: String): WireEvent {
            val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
                Category(id = "r1", userId = 10, repoId = source.repoId, name = "T",
                    nameKey = "Add:r1")))
            return WireEvent(id, source, logicalIdFor(RecordKey(10, source.repoId, SYNC_CATEGORY, "r1")),
                op, parents, false, payload, SyncPackageV3Codec.payloadHash(payload),
                "device", 100, false)
        }
        // Codec: an edit may never take its parent from another repository.
        val local = event("one", src, listOf("two"), "edit")
        val remote = event("two", otherRepo, emptyList(), "create")
        try {
            SyncPackageV3Codec.validate(SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION,
                "pkg-gr10", "device", 10, 100,
                listOf(WireRepoRef(42, "team", "test", ""), WireRepoRef(43, "other", "repo", "")),
                listOf(local, remote), emptyList(), emptyList(), emptyList()))
            throw AssertionError("expected a cross-repository parent to be rejected")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.isNotBlank())
        }
        // Ingestion: a parent that is neither contained nor declared external is refused —
        // the child alone, before its parent exists anywhere locally.
        runBlocking {
            try {
                db.withTransaction {
                    SyncEventIngest.ingest(db, listOf(local), emptySet())
                }
                throw AssertionError("expected a missing parent to be rejected by ingestion")
            } catch (e: SyncRejectException) {
                assertTrue(e.message!!.contains("does not contain"))
            }
            db.withTransaction {
                SyncEventIngest.ingest(db, listOf(remote), emptySet())
            }
            // Declared as an explicit boundary it is accepted, and the boundary edge is kept.
            db.withTransaction {
                assertEquals(1, SyncEventIngest.ingest(db, listOf(local), setOf("two")))
            }
            assertEquals(listOf("two"), db.syncEventDao().parents("one").map { it.parentEventId })
        }
    }

    // ---------------------------------------------------------------- GR11–GR13: delivery

    private val ingestSource = WireSource(10, 42, SYNC_CATEGORY, "r1")

    private fun ingestEvent(id: String, parents: List<String> = emptyList(), name: String = "one"): WireEvent {
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
            Category(id = "r1", userId = 10, repoId = 42, name = name, nameKey = "Add:r1")))
        return WireEvent(id, ingestSource, logicalIdFor(RecordKey(10, 42, SYNC_CATEGORY, "r1")),
            if (parents.isEmpty()) "create" else "edit", parents, false, payload,
            SyncPackageV3Codec.payloadHash(payload), "device", 100, false)
    }

    @Test fun gr11SameIdWithDifferentBytesIsRejected() = runBlocking {
        val first = ingestEvent("evt-1", name = "one")
        db.withTransaction { assertEquals(1, SyncEventIngest.ingest(db, listOf(first), emptySet())) }
        val different = first.copy(payload = payloadJsonOf(SYNC_CATEGORY,
            canonicalPayloadJson(SYNC_CATEGORY,
                Category(id = "r1", userId = 10, repoId = 42, name = "two", nameKey = "Add:r1"))),
            payloadHash = SyncPackageV3Codec.payloadHash(payloadJsonOf(SYNC_CATEGORY,
                canonicalPayloadJson(SYNC_CATEGORY,
                    Category(id = "r1", userId = 10, repoId = 42, name = "two", nameKey = "Add:r1")))))
        try {
            db.withTransaction { SyncEventIngest.ingest(db, listOf(different), emptySet()) }
            throw AssertionError("expected a same-ID different-bytes event to be rejected")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.contains("different contents"))
        }
        // The original row is untouched (I13: the whole transaction rolled back).
        val row = db.syncEventDao().event("evt-1")!!
        assertEquals(first.payloadHash, row.payloadDigest)
    }

    @Test fun gr12DuplicateDeliveryIsIdempotent() = runBlocking {
        val event = ingestEvent("evt-2")
        db.withTransaction { assertEquals(1, SyncEventIngest.ingest(db, listOf(event), emptySet())) }
        val after = db.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); it.getInt(0) }
        db.withTransaction { assertEquals(0, SyncEventIngest.ingest(db, listOf(event), emptySet())) }
        val still = db.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); it.getInt(0) }
        assertEquals(after, still)
    }

    @Test fun gr13OutOfOrderDeliveryStoresTheParentsClosure() = runBlocking {
        val parent = ingestEvent("evt-p")
        val child = ingestEvent("evt-c", parents = listOf("evt-p"), name = "child")
        // The child arrives before its parent; both land, edges intact.
        db.withTransaction { assertEquals(2, SyncEventIngest.ingest(db, listOf(child, parent), emptySet())) }
        assertEquals(listOf("evt-p"), db.syncEventDao().parents("evt-c").map { it.parentEventId })
        assertTrue(db.syncEventDao().event("evt-p") != null)
        // Re-delivering the whole package in any order changes nothing.
        db.withTransaction { assertEquals(0, SyncEventIngest.ingest(db, listOf(child, parent), emptySet())) }
        assertFalse(db.syncEventDao().parents("evt-c").isEmpty())
    }
}

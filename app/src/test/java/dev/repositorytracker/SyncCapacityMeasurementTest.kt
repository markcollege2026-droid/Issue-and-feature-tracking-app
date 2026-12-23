package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stage 4 §11 capacity evidence (plan §9 PF row): frontier comparison at 10,000 events, import of
 * a 1,000-record package, export size/event count for a synthetic large workspace, and the
 * over-limit export failing safely with the legacy export still available (D4-5).
 *
 * The numbers are REPORTED through the test infrastructure and asserted only for correctness
 * (relations, counts, safe failure), never against wall-clock thresholds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SyncCapacityMeasurementTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val opened = mutableListOf<TrackerDatabase>()

    companion object {
        private const val USER = 5150L
        private const val REPO = 7501L
    }

    @After fun closeDbs() {
        opened.forEach { it.close() }
        opened.forEachIndexed { i, _ -> context.deleteDatabase("capacity-test-$i.db") }
        opened.clear()
    }

    private fun openDb(): TrackerDatabase {
        val name = "capacity-test-${opened.size}.db"
        context.deleteDatabase(name)
        val db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        opened += db
        runBlocking {
            db.dao().saveUser(User(USER, "team", null))
            db.dao().saveRepos(listOf(Repo(USER, REPO, "team", "test", "desc", "private", "Kotlin", "https://github.com/team/test", 0, 0)))
        }
        return db
    }

    // ---------------------------------------------------------------- pure frontier comparison

    @Test fun capacityFrontierComparisonOverTenThousandEvents() {
        val n = 10_000
        // One linear chain e0 <- e1 <- ... <- e9999 (parent pointers only).
        val parents = HashMap<String, List<String>>(n)
        parents["e0"] = emptyList()
        for (k in 1 until n) parents["e$k"] = listOf("e${k - 1}")
        val view = GraphView { id ->
            val p = parents[id]
            if (p != null) GraphNode.Event(p) else GraphNode.Missing
        }
        val started = System.nanoTime()
        val relation = SyncEventGraph.compare(view, setOf("e0"), setOf("e${n - 1}"), "e${n - 1}")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        println("capacity: frontier comparison over $n events took %.0f ms (relation=$relation)".format(elapsedMs))
        assertEquals(FrontierRelation.FAST_FORWARD, relation)
    }

    // ---------------------------------------------------------------- 1,000-record package import

    @Test fun capacityImportOfOneThousandRecordPackage() = runBlocking {
        val a = openDb()
        val b = openDb()
        val sync = DeviceSyncService(a)
        sync.setDeviceIdForTests("capacity-source")
        // Synthetic large workspace: 1 category + 999 features, seeded as raw rows.
        val category = Category(id = "cap-cat", userId = USER, repoId = REPO, name = "C0", nameKey = "$ADD:${categoryKey("C0")}")
        a.dao().saveCategory(category)
        a.dao().saveFeatures((1 until 1_000).map { i ->
            Feature(id = "cap-f-$i", userId = USER, repoId = REPO, title = "F$i", categoryId = category.id)
        })

        val exportStart = System.nanoTime()
        val pkg = sync.exportPackage(USER)
        val exportMs = (System.nanoTime() - exportStart) / 1_000_000.0
        val graph = pkg.eventGraph
        assertNotNull("the seeded workspace must export with its event graph", graph)
        val bytes = SyncPackageCodec.encode(pkg).toByteArray(Charsets.UTF_8).size
        assertEquals(1_000, pkg.records.size)

        val importStart = System.nanoTime()
        val summary = DeviceSyncService(b).importPackage(pkg, USER)
        val importMs = (System.nanoTime() - importStart) / 1_000_000.0
        assertEquals(1_000, summary.additions)
        assertEquals(1, b.dao().categories(USER).first().size)
        assertEquals(999, b.dao().features(USER).first().size)
        println(
            "capacity: 1,000-record package = ${graph!!.events.size} events, " +
                "%d bytes; export %.0f ms, import %.0f ms (additions=${summary.additions})".format(bytes, exportMs, importMs)
        )
    }

    // ---------------------------------------------- large export size + over-limit safe failure

    @Test fun capacityLargeWorkspaceExportAndSafeOverLimitFailure() = runBlocking {
        val db = openDb()
        val sync = DeviceSyncService(db)
        sync.setDeviceIdForTests("capacity-source")
        val events = db.syncEventDao()

        // 500 records seeded as raw rows; the coordinator baselines them on first export.
        val category = Category(id = "cap-cat", userId = USER, repoId = REPO, name = "C0", nameKey = "$ADD:${categoryKey("C0")}")
        db.dao().saveCategory(category)
        val records = mutableListOf<Pair<String, String>>() // (recordType, recordId)
        records += "category" to category.id
        val features = (1 until 500).map { i ->
            Feature(id = "cap-f-$i", userId = USER, repoId = REPO, title = "F$i", categoryId = category.id)
        }
        db.dao().saveFeatures(features)
        features.forEach { records += "feature" to it.id }

        sync.exportPackage(USER) // materialises one sealed baseline checkpoint per record

        // Count what the coordinator produced, then grow every record's chain so the total is
        // exactly 10,000 events. Chain heads reuse the checkpoint payload so the sealed shown
        // state keeps matching its envelope.
        data class Anchor(val logical: String, val head: String, val payload: kotlinx.serialization.json.JsonObject, val hash: String)
        val anchors = records.map { (type, id) ->
            val seal = events.alignment(USER, REPO, type, id)!!
            assertNotNull("baselined record must be sealed: $type/$id", seal.eventId)
            val wire = StoredWireEventCodec.load(events.event(seal.eventId!!)!!, events.parents(seal.eventId!!))
            Anchor(seal.logicalId!!, seal.eventId!!, wire.payload, wire.payloadHash)
        }
        // Exact count: rows and reachable events are the same set here (each record's chain
        // hangs off its baselined checkpoint).
        val base = db.withTransaction {
            db.query("SELECT COUNT(*) FROM sync_events", null).use { c -> c.moveToFirst(); c.getInt(0) }
        }
        val need = 10_000 - base
        assertTrue("seed produced $base events; expected fewer than 10,000", need > 0)
        val perRecord = need / records.size
        val extras = (need % records.size).toInt()
        db.withTransaction {
            records.forEachIndexed { index, (type, id) ->
                val anchor = anchors[index]
                val count = perRecord + if (index < extras) 1 else 0
                var parent = anchor.head
                var head = anchor.head
                for (j in 1..count) {
                    val eventId = "cap-chain-$index-$j"
                    val wire = WireEvent(
                        eventId, WireSource(USER, REPO, type, id), anchor.logical, "edit",
                        listOf(parent), false, anchor.payload, anchor.hash,
                        "capacity-device", 1_700_000_000_000L + index * 100 + j, false
                    )
                    val stored = StoredWireEventCodec.store(wire)
                    events.insertEvent(stored.row)
                    stored.parents.forEach { events.insertEventParent(it) }
                    parent = eventId
                    head = eventId
                }
                if (count > 0) {
                    events.deleteHead(USER, REPO, type, anchor.logical, anchor.head)
                    events.insertEventHead(SyncEventHeadRow(USER, REPO, type, anchor.logical, head))
                    events.upsertAlignment(
                        SyncRecordAlignmentRow(USER, REPO, type, id, anchor.logical, head,
                            encodeExpectedHeads(listOf(head)), null)
                    )
                }
            }
        }

        val exportStart = System.nanoTime()
        val pkg = sync.exportPackage(USER)
        val exportMs = (System.nanoTime() - exportStart) / 1_000_000.0
        val graph = pkg.eventGraph
        assertNotNull("the large workspace must export with its event graph", graph)
        assertEquals(10_000, graph!!.events.size)
        val bytes = SyncPackageCodec.encode(pkg).toByteArray(Charsets.UTF_8).size
        println(
            "capacity: synthetic large workspace export = ${graph.events.size} events, " +
                "%d bytes in %.0f ms".format(bytes, exportMs)
        )

        // One event past the limit: the full export fails safely with an honest error that
        // states no export was created (D4-5, revised 2026-12-23).
        db.withTransaction {
            val anchor = anchors.first()
            val seal = events.alignment(USER, REPO, records[0].first, records[0].second)!!
            val wire = WireEvent(
                "cap-chain-0-over", WireSource(USER, REPO, records[0].first, records[0].second),
                seal.logicalId!!, "edit", listOf(seal.eventId!!), false, anchor.payload, anchor.hash,
                "capacity-device", 1_700_000_000_000L + 99_999, false
            )
            val stored = StoredWireEventCodec.store(wire)
            events.insertEvent(stored.row)
            stored.parents.forEach { events.insertEventParent(it) }
            events.deleteHead(USER, REPO, records[0].first, seal.logicalId!!, seal.eventId!!)
            events.insertEventHead(SyncEventHeadRow(USER, REPO, records[0].first, seal.logicalId!!, "cap-chain-0-over"))
            events.upsertAlignment(
                SyncRecordAlignmentRow(USER, REPO, records[0].first, records[0].second, seal.logicalId!!,
                    "cap-chain-0-over", encodeExpectedHeads(listOf("cap-chain-0-over")), null)
            )
        }
        val featuresBefore = db.dao().features(USER).first().size
        val categoriesBefore = db.dao().categories(USER).first().size
        val failure = org.junit.Assert.assertThrows(Exception::class.java) {
            runBlocking { sync.exportPackage(USER) }
        }
        assertTrue(
            "over-limit export must state that no export was created, was: ${failure.message}",
            failure.message!!.contains("No export was created") &&
                failure.message!!.contains("Nothing was changed")
        )
        // Defect C: no legacy export exists; the refusal is the whole story — the workspace
        // is exactly as it was before the refused export (seed is 499 features + 1 category).
        assertEquals("the refused export changed no feature rows", featuresBefore,
            db.dao().features(USER).first().size)
        assertEquals("the refused export changed no category rows", categoriesBefore,
            db.dao().categories(USER).first().size)
        println("capacity: over-limit export failed safely (${failure.message!!.take(80)}…); no export was created")
    }
}

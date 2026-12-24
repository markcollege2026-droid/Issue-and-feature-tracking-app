package dev.repositorytracker

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.Modifier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P3 capacity measurement (plan section F6, first step before any export wiring) and the
 * EX1–EX9 export matrix: schema-3 files with full ancestry, the schema-2 compatibility
 * export, round-trip determinism, the consistency gate, and safe over-limit refusal (D4-5).
 *
 * The capacity numbers were surfaced through the Actions annotations by the deliberate
 * beacon in the first measurement run; the green bounds below document the measured
 * headroom and keep the suite honest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SyncEventExportTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val name = "sync-event-export-test.db"
    private lateinit var db: TrackerDatabase
    private lateinit var sync: DeviceSyncService

    @Before fun setup() {
        context.deleteDatabase(name)
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        sync = DeviceSyncService(db)
    }

    @After fun teardown() {
        db.close()
        context.deleteDatabase(name)
    }

    private suspend fun seedCategory(id: String, name: String) {
        db.dao().saveCategory(Category(id = id, userId = USER, repoId = REPO, name = name,
            nameKey = "$ADD:${categoryKey(name)}"))
        SyncEventRecorder(db).local(setOf(USER)) { }
    }

    /**
     * A feature whose history was built directly: [edits] edits over one create, then sealed.
     * The referenced category is written raw first (no coordinator has run, so no journal
     * fires), and a warm-up coordinator run baselines it before anything is exported.
     */
    private suspend fun seedFeatureChain(id: String, edits: Int, notes: String = "note") {
        db.dao().saveCategory(Category(id = "cat-1", userId = USER, repoId = REPO, name = "Cat",
            nameKey = "$ADD:${categoryKey("Cat")}"))
        val feature = Feature(id = id, userId = USER, repoId = REPO, title = "Chain $id",
            categoryId = "cat-1", notes = notes, sortOrder = 1, createdAt = 100, updatedAt = 100)
        db.dao().saveFeatures(listOf(feature))
        val logical = logicalIdFor(RecordKey(USER, REPO, SYNC_FEATURE, id))
        val payload = payloadJsonOf(SYNC_FEATURE, canonicalPayloadJson(SYNC_FEATURE, feature))
        val hash = SyncPackageV3Codec.payloadHash(payload)
        val source = WireSource(USER, REPO, SYNC_FEATURE, id)
        db.withTransaction {
            val eventDao = db.syncEventDao()
            eventDao.insertLogicalIdentity(SyncLogicalIdentityRow(USER, REPO, SYNC_FEATURE, logical, now()))
            eventDao.insertSourceIdentity(SyncSourceIdentityRow(USER, REPO, SYNC_FEATURE, id, logical))
            eventDao.insertProjection(SyncProjectionRow(USER, REPO, SYNC_FEATURE, logical, id))
            var previous: WireEvent? = null
            for (j in 0..edits) {
                val event = WireEvent(uuid(), source, logical,
                    if (previous == null) "create" else "edit",
                    previous?.let { listOf(it.eventId) } ?: emptyList(), false, payload, hash,
                    "device", 1_000L + j, false)
                if (previous == null) recorder().persist(event, false)
                else recorder().persist(event, false, previous)
                previous?.let { eventDao.deleteHead(USER, REPO, SYNC_FEATURE, logical, it.eventId) }
                eventDao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_FEATURE, logical, event.eventId))
                previous = event
            }
            val shown = previous!!.eventId
            eventDao.upsertAlignment(SyncRecordAlignmentRow(USER, REPO, SYNC_FEATURE, id,
                logical, shown, encodeExpectedHeads(setOf(shown)), null))
        }
        // Baseline the raw category so the export's graph covers every record; the sealed
        // chain itself is untouched (its writes predate the triggers, so no journal fires).
        SyncEventRecorder(db).local(setOf(USER)) { }
    }

    private fun recorder() = SyncEventRecorder(db)

    private fun eventCount(): Int = db.openHelper.readableDatabase
        .query("SELECT COUNT(*) FROM sync_events").use { it.moveToFirst(); it.getInt(0) }

    /**
     * Names the exact export gate an attached graph failed, mirroring eventGraphLocked's
     * per-record checks (when the graph is absent) and the encode consistency gate
     * (when it is present but unusable). Returns null when both would pass.
     */
    private suspend fun diagnose(pkg: SyncPackage): String? {
        val eventDao = db.syncEventDao()
        if (pkg.eventGraph == null) {
            for (envelope in pkg.records + pkg.tombstones) {
                val seal = eventDao.alignment(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                    envelope.recordType, envelope.recordId)
                    ?: return "no seal for ${envelope.recordType}/${envelope.recordId}"
                if (seal.reason != null) return "seal unrecordable for ${envelope.recordId}: ${seal.reason}"
                if (seal.logicalId != logicalIdFor(RecordKey(envelope.gitHubUserId,
                        envelope.gitHubRepositoryId, envelope.recordType, envelope.recordId)))
                    return "seal not deterministic for ${envelope.recordId}"
                val eventId = seal.eventId ?: return "seal has no event for ${envelope.recordId}"
                val shown = eventDao.event(eventId)
                    ?: return "seal event missing for ${envelope.recordId}"
                val frontier = Json.decodeFromString<List<String>>(seal.expectedHeads).toSet()
                if (frontier.isEmpty() || eventId !in frontier)
                    return "seal not on frontier for ${envelope.recordId}"
                val stored = eventDao.heads(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                    envelope.recordType, seal.logicalId).map { it.eventId }.toSet()
                if (stored != frontier) return "frontier drift for ${envelope.recordId}: stored=$stored frontier=$frontier"
                val payload = envelope.payload ?: return "no envelope payload for ${envelope.recordId}"
                if (SyncPackageV3Codec.payloadHash(payload) != shown.payloadDigest)
                    return "envelope payload != shown state for ${envelope.recordId}"
            }
            return "graph is null for another reason"
        }
        val graph = pkg.eventGraph
        val eventsById = graph.events.associateBy { it.eventId }
        val headsBySource = mutableMapOf<WireSource, MutableList<WireHead>>()
        for (head in graph.heads) {
            val event = eventsById[head.eventId] ?: return "head ${head.eventId} has no shipped event"
            if (event.logicalId != head.logicalId) return "head ${head.eventId} logical mismatch"
            headsBySource.getOrPut(event.source) { mutableListOf() } += head
        }
        val envelopeSources = mutableSetOf<WireSource>()
        for (envelope in pkg.records + pkg.tombstones) {
            val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            if (!envelopeSources.add(source)) return "duplicate envelope source $source"
            val heads = headsBySource[source] ?: return "no graph heads for envelope $source"
            val payload = envelope.payload ?: return "no payload for envelope $source"
            val matches = heads.any { head ->
                val event = eventsById[head.eventId] ?: return@any false
                if (event.deleted != envelope.deleted) return@any false
                try {
                    SyncPackageV3Codec.canonicalPayload(event.payload) ==
                        SyncPackageV3Codec.canonicalPayload(payload)
                } catch (_: SyncRejectException) {
                    false
                }
            }
            if (!matches) return "no head matches envelope $source (heads=${heads.map { it.eventId }})"
        }
        if (headsBySource.keys != envelopeSources)
            return "source sets differ: graph=${headsBySource.keys} envelopes=$envelopeSources"
        return null
    }

    // ---------------------------------------------------------------- capacity (F6)

    private fun feature(id: String, seed: Int, notesLength: Int) = Feature(
        id = id, userId = 10, repoId = 42,
        title = "Feature $seed: ship the ledger export path with realistic title text",
        categoryId = "cat-1",
        description = "A description of moderate length that mirrors what a real entry " +
            "carries through the sync pipeline, including punctuation, digits 12345 and " +
            "enough words to give the canonical payload a realistic size.",
        notes = "Notes ".repeat(notesLength / 7).trim(),
        sortOrder = seed.toLong(), createdAt = 1_000L + seed, updatedAt = 2_000L + seed,
    )

    /** Full-ancestry chain per record: one create plus (per - 1) edits, one head per record. */
    private fun syntheticPackage(records: Int, per: Int, notesLength: Int): SyncPackageV3 {
        val events = mutableListOf<WireEvent>()
        val heads = mutableListOf<WireHead>()
        var clock = 10_000L
        for (r in 0 until records) {
            val source = WireSource(10, 42, SYNC_FEATURE, "feat-$r")
            val logical = "logical-$r"
            val payload = payloadJsonOf(SYNC_FEATURE,
                canonicalPayloadJson(SYNC_FEATURE, feature("feat-$r", r, notesLength)))
            val hash = SyncPackageV3Codec.payloadHash(payload)
            var previous: String? = null
            for (j in 0 until per) {
                val id = "e-$r-$j"
                events += WireEvent(id, source, logical, if (j == 0) "create" else "edit",
                    previous?.let { listOf(it) } ?: emptyList(), false, payload, hash,
                    "device", clock++, false)
                previous = id
            }
            heads += WireHead(logical, previous!!)
        }
        return SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, "pkg-capacity", "device",
            10, 5_000L, listOf(WireRepoRef(42, "team", "test", "")), events, emptyList(), heads, emptyList())
    }

    private class Measurement(val label: String, val events: Int, val edges: Int,
        val bytes: Long?, val encodeMs: Long, val rejection: String?) {
        val report: String get() = "$label: events=$events edges=$edges " +
            (bytes?.let { "bytes=$it " } ?: "encode REJECTED ($rejection) ") +
            "encodeMs=$encodeMs"
    }

    private fun measure(label: String, records: Int, per: Int, notesLength: Int): Measurement {
        val pkg = syntheticPackage(records, per, notesLength)
        val edges = pkg.events.sumOf { it.parents.size }
        val started = System.currentTimeMillis()
        val result = runCatching { SyncPackageV3Codec.encode(pkg) }
        val ms = System.currentTimeMillis() - started
        return result.fold(
            onSuccess = { text -> Measurement(label, pkg.events.size, edges,
                text.toByteArray(Charsets.UTF_8).size.toLong(), ms, null) },
            onFailure = { e -> Measurement(label, pkg.events.size, edges, null, ms, e.message) },
        )
    }

    @Test fun ex0CapacityMeasurementReportsCodecHeadroom() {
        // A: moderately used workspace — 200 records with 15 events each.
        val moderate = measure("moderate(200x15, ~1KB payload)", 200, 15, 60)
        // B: the F6 illustration — 500 records with 20 events each, exactly at the event cap.
        val illustration = measure("illustration(500x20, ~1KB payload)", 500, 20, 60)
        // C: same illustration scale with ~2.5KB payloads, the F6 "2KB payload" stress case.
        val fat = measure("stress(500x20, ~2.5KB payload)", 500, 20, 1_500)
        val limits = "limits: events=$SYNC_V3_MAX_EVENTS edges=$SYNC_V3_MAX_EDGES " +
            "bytes=$SYNC_MAX_PACKAGE_BYTES"
        // Green bounds (measured headroom, F6): both ordinary scales encode within every
        // codec limit; the stress case is allowed to refuse — never to truncate.
        assertTrue("moderate must fit: ${moderate.report}",
            moderate.bytes!! <= SYNC_MAX_PACKAGE_BYTES &&
                moderate.events <= SYNC_V3_MAX_EVENTS && moderate.edges <= SYNC_V3_MAX_EDGES)
        assertTrue("illustration must fit: ${illustration.report}",
            illustration.bytes!! <= SYNC_MAX_PACKAGE_BYTES &&
                illustration.events <= SYNC_V3_MAX_EVENTS && illustration.edges <= SYNC_V3_MAX_EDGES)
        assertTrue("stress case must fit or refuse safely: ${fat.report} $limits",
            fat.bytes?.let { it <= SYNC_MAX_PACKAGE_BYTES } ?: fat.rejection != null)
    }

    // ---------------------------------------------------------------- defect A: repository metadata

    private fun repo(id: Long, owner: String, name: String, url: String) =
        Repo(USER, id, owner, name, "desc", "private", "Kotlin", url, 0, 0)

    private fun openSecondDb(): TrackerDatabase {
        val other = "sync-event-export-test-b.db"
        context.deleteDatabase(other)
        val built = Room.databaseBuilder(context, TrackerDatabase::class.java, other)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5,
                MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
            .build()
        openedSecond = built
        return built
    }

    private var openedSecond: TrackerDatabase? = null

    /** Defect A: the schema-3 FILE carries owner/name/url; a fresh device with no matching
     *  repo row imports it and materialises a correctly populated placeholder. */
    @Test fun ex10Schema3FileCarriesRepositoryMetadataIntoAFreshDevice() = runBlocking {
        db.dao().saveRepos(listOf(repo(REPO, "team", "test", "https://github.com/team/test")))
        seedCategory("ex10-cat", "One")
        val pkg = sync.exportPackage(USER)
        assertEquals(listOf(WireRepoRef(REPO, "team", "test", "https://github.com/team/test")),
            pkg.eventGraph!!.repositories)
        val text = SyncPackageCodec.encode(pkg)
        // The metadata is present in the serialized FILE, not merely in the SyncPackage.
        val file = SyncPackageV3Codec.decodeBytes(text.toByteArray())
        assertEquals(listOf(WireRepoRef(REPO, "team", "test", "https://github.com/team/test")),
            file.repositories)
        val decoded = SyncPackageCodec.decodeBytes(text.toByteArray())
        assertEquals("team", decoded.repositories.single().owner)
        assertEquals("test", decoded.repositories.single().name)
        assertEquals("https://github.com/team/test", decoded.repositories.single().url)
        // Import into a second device that has never seen this repository: the placeholder
        // row must be created with the file's metadata, never with blank fields.
        val fresh = openSecondDb()
        try {
            val summary = DeviceSyncService(fresh).importPackage(decoded, USER)
            assertEquals(1, summary.additions)
            val placeholder = fresh.dao().repo(USER, REPO)!!
            assertEquals("team", placeholder.owner)
            assertEquals("test", placeholder.name)
            assertEquals("https://github.com/team/test", placeholder.url)
        } finally {
            fresh.close()
            context.deleteDatabase("sync-event-export-test-b.db")
            openedSecond = null
        }
    }

    /** Defect A: every declared repository travels with full metadata, canonically ordered. */
    @Test fun ex11Schema3FileCarriesEveryDeclaredRepository() = runBlocking {
        db.dao().saveRepos(listOf(
            repo(42, "alpha", "first", "https://github.com/alpha/first"),
            repo(43, "beta", "second", "https://github.com/beta/second")))
        db.dao().saveCategory(Category(id = "ex11-cat", userId = USER, repoId = 43, name = "Other",
            nameKey = "$ADD:${categoryKey("Other")}"))
        seedCategory("ex11-cat-a", "One")
        val pkg = sync.exportPackage(USER)
        val text = SyncPackageCodec.encode(pkg)
        val file = SyncPackageV3Codec.decodeBytes(text.toByteArray())
        assertEquals(listOf(
            WireRepoRef(42, "alpha", "first", "https://github.com/alpha/first"),
            WireRepoRef(43, "beta", "second", "https://github.com/beta/second")),
            file.repositories)
        // Deterministic encoding: the canonical file re-encodes byte-for-byte.
        assertEquals(text, SyncPackageV3Codec.encode(file))
        val decoded = SyncPackageCodec.decodeBytes(text.toByteArray())
        assertEquals(file.repositories.map { it.owner },
            decoded.repositories.map { it.owner })
    }

    /** Defect A: a file missing mandatory repository metadata is rejected before any write. */
    @Test fun ex12FileMissingRepositoryMetadataIsRejectedWithoutWrites() = runBlocking {
        db.dao().saveRepos(listOf(repo(REPO, "team", "test", "https://github.com/team/test")))
        seedCategory("ex12-cat", "One")
        val text = SyncPackageCodec.encode(sync.exportPackage(USER))
        val stripped = text.replaceFirst("\"name\":\"test\",", "")
        assertTrue("the strip targeted the repository entry", stripped.length < text.length)
        val fresh = openSecondDb()
        try {
            val service = DeviceSyncService(fresh)
            assertThrows(SyncRejectException::class.java) {
                runBlocking { service.importPackage(SyncPackageCodec.decodeBytes(stripped.toByteArray()), USER) }
            }
            assertTrue("no rows", fresh.dao().categories(USER).first().isEmpty())
            assertTrue("no imports", fresh.syncDao().imports(USER).isEmpty())
            assertNull("no repo row", fresh.dao().repo(USER, REPO))
        } finally {
            fresh.close()
            context.deleteDatabase("sync-event-export-test-b.db")
            openedSecond = null
        }
    }

    // ------------------------------------------ defect B: export fails clearly, never schema 2

    @Test fun ex13FaultedSealRefusesExportWithClearError() = runBlocking {
        seedCategory("ex13-cat", "One")
        val dao = db.syncEventDao()
        val seal = dao.alignment(USER, REPO, SYNC_CATEGORY, "ex13-cat")!!
        dao.upsertAlignment(seal.copy(reason = "unrecordable: injected for the export test"))
        val eventsBefore = eventCount()
        val error = assertThrows(UserError::class.java) { runBlocking { sync.exportPackage(USER) } }
        assertTrue("${error.message}", error.message!!.contains("sync seal is missing or damaged"))
        assertTrue("${error.message}", error.message!!.contains("No export was created"))
        assertTrue("${error.message}", error.message!!.contains("Nothing was changed"))
        assertEquals("no events written", eventsBefore, eventCount())
        assertEquals("seal untouched", "unrecordable: injected for the export test",
            dao.alignment(USER, REPO, SYNC_CATEGORY, "ex13-cat")!!.reason)
        assertEquals("the record row is untouched", "One",
            db.syncDao().categoryById("ex13-cat")?.name)
    }

    @Test fun ex14MalformedFrontierRefusesExportWithClearError() = runBlocking {
        seedCategory("ex14-cat", "One")
        val dao = db.syncEventDao()
        val seal = dao.alignment(USER, REPO, SYNC_CATEGORY, "ex14-cat")!!
        dao.upsertAlignment(seal.copy(expectedHeads = "{not-json"))
        val eventsBefore = eventCount()
        val error = assertThrows(UserError::class.java) { runBlocking { sync.exportPackage(USER) } }
        assertTrue("${error.message}", error.message!!.contains("frontier is malformed"))
        assertTrue("${error.message}", error.message!!.contains("No export was created"))
        assertEquals(eventsBefore, eventCount())
        assertEquals("{not-json",
            dao.alignment(USER, REPO, SYNC_CATEGORY, "ex14-cat")!!.expectedHeads)
    }

    @Test fun ex15FrontierDriftRefusesExportWithClearError() = runBlocking {
        seedCategory("ex15-cat", "One")
        val dao = db.syncEventDao()
        val seal = dao.alignment(USER, REPO, SYNC_CATEGORY, "ex15-cat")!!
        val logical = seal.logicalId!!
        val source = WireSource(USER, REPO, SYNC_CATEGORY, "ex15-cat")
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY,
            Category(id = "ex15-cat", userId = USER, repoId = REPO, name = "One",
                nameKey = "$ADD:${categoryKey("One")}")))
        val wire = WireEvent("ex15-child", source, logical, "edit", listOf(seal.eventId!!),
            false, payload, SyncPackageV3Codec.payloadHash(payload), "device", 1_000, false)
        val stored = StoredWireEventCodec.store(wire)
        dao.insertEvent(stored.row)
        stored.parents.forEach { dao.insertEventParent(it) }
        // Heads move without the seal: the drift class (no record-table write, no journal).
        dao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_CATEGORY, logical, "ex15-child"))
        val eventsBefore = eventCount()
        val error = assertThrows(UserError::class.java) { runBlocking { sync.exportPackage(USER) } }
        assertTrue("${error.message}", error.message!!.contains("no longer match its seal"))
        assertTrue("${error.message}", error.message!!.contains("No export was created"))
        assertEquals(eventsBefore, eventCount())
        assertEquals(setOf(seal.eventId, "ex15-child"),
            dao.heads(USER, REPO, SYNC_CATEGORY, logical).map { it.eventId }.toSet())
    }

    @Test fun ex16MissingEventRefusesExportWithClearError() = runBlocking {
        seedCategory("ex16-cat", "One")
        val dao = db.syncEventDao()
        val seal = dao.alignment(USER, REPO, SYNC_CATEGORY, "ex16-cat")!!
        // Remove the shown event while the seal and heads still name it.
        db.openHelper.writableDatabase.apply {
            execSQL("DELETE FROM sync_event_parents WHERE eventId = '${seal.eventId}' OR parentEventId = '${seal.eventId}'")
            execSQL("DELETE FROM sync_events WHERE eventId = '${seal.eventId}'")
        }
        val error = assertThrows(UserError::class.java) { runBlocking { sync.exportPackage(USER) } }
        assertTrue("${error.message}", error.message!!.contains("missing a referenced event"))
        assertTrue("${error.message}", error.message!!.contains("No export was created"))
        assertNull(dao.event(seal.eventId!!))
        assertEquals(setOf(seal.eventId!!),
            dao.heads(USER, REPO, SYNC_CATEGORY, seal.logicalId!!).map { it.eventId }.toSet())
    }

    @Test fun ex17EnvelopeGraphDisagreementRefusesExportWithClearError() = runBlocking {
        seedCategory("ex17-cat", "One")
        val dao = db.syncEventDao()
        val seal = dao.alignment(USER, REPO, SYNC_CATEGORY, "ex17-cat")!!
        val logical = seal.logicalId!!
        val source = WireSource(USER, REPO, SYNC_CATEGORY, "ex17-cat")
        // Point the seal at a valid event whose payload is not the record's current state.
        val other = Category(id = "ex17-cat", userId = USER, repoId = REPO, name = "Two",
            nameKey = "$ADD:${categoryKey("Two")}")
        val payload = payloadJsonOf(SYNC_CATEGORY, canonicalPayloadJson(SYNC_CATEGORY, other))
        val wire = WireEvent("ex17-foreign", source, logical, "edit", listOf(seal.eventId!!),
            false, payload, SyncPackageV3Codec.payloadHash(payload), "device", 1_000, false)
        val stored = StoredWireEventCodec.store(wire)
        dao.insertEvent(stored.row)
        stored.parents.forEach { dao.insertEventParent(it) }
        dao.deleteHead(USER, REPO, SYNC_CATEGORY, logical, seal.eventId!!)
        dao.insertEventHead(SyncEventHeadRow(USER, REPO, SYNC_CATEGORY, logical, "ex17-foreign"))
        dao.upsertAlignment(seal.copy(eventId = "ex17-foreign",
            expectedHeads = encodeExpectedHeads(setOf("ex17-foreign"))))
        val eventsBefore = eventCount()
        val error = assertThrows(UserError::class.java) { runBlocking { sync.exportPackage(USER) } }
        assertTrue("${error.message}", error.message!!.contains("does not match its current state"))
        assertTrue("${error.message}", error.message!!.contains("No export was created"))
        assertEquals(eventsBefore, eventCount())
        assertEquals("One", db.syncDao().categoryById("ex17-cat")?.name)
    }

    // ---------------------------------------------------------------- EX1–EX9

    @Test fun ex1DefaultExportCarriesTheEventGraphAsASchema3File() = runBlocking {
        seedCategory("ex1-cat", "One")
        val pkg = sync.exportPackage(USER)
        val graph = pkg.eventGraph
        assertNotNull("default export carries a graph (D4-1)", graph)
        assertTrue(graph!!.events.isNotEmpty())
        assertEquals(1, graph.heads.size)
        val text = SyncPackageCodec.encode(pkg)
        assertTrue("the file is schema 3",
            SyncPackageV3Codec.decodeAny(text.toByteArray()) is DecodedSyncPackage.Events)
        val decoded = SyncPackageCodec.decodeBytes(text.toByteArray())
        assertNotNull(decoded.eventGraph)
        assertEquals(1, decoded.records.size)
        assertEquals(pkg.records.single().recordId, decoded.records.single().recordId)
    }

    @Test fun ex2ExportedGraphIsConsistentWithItsRecords() = runBlocking {
        seedCategory("ex2-cat", "One")
        val pkg = sync.exportPackage(USER)
        assertTrue("a fresh export takes the event path", eventPathUsable(pkg))
        // Dropping the head breaks the source-set/payload agreement: the gate refuses.
        val graph = pkg.eventGraph!!
        assertFalse(eventPathUsable(pkg.copy(eventGraph = graph.copy(heads = emptyList()))))
        // Without a graph there is no event path at all.
        assertFalse(eventPathUsable(pkg.copy(eventGraph = null)))
    }

    @Test fun ex4Schema3RoundTripIsCanonicalAndStable() = runBlocking {
        seedCategory("ex4-cat", "One")
        val pkg = sync.exportPackage(USER)
        val text = SyncPackageCodec.encode(pkg)
        val decoded = SyncPackageCodec.decodeBytes(text.toByteArray())
        assertEquals("canonical round trip", text, SyncPackageCodec.encode(decoded))
        assertEquals("digest is deterministic",
            syncContentHash(text), syncContentHash(SyncPackageCodec.encode(decoded)))
        assertEquals(pkg.records.map { it.recordId }, decoded.records.map { it.recordId })
        assertEquals(pkg.tombstones.size, decoded.tombstones.size)
    }

    @Test fun ex5MismatchedRecordsAndGraphRefuseTheEventPath() = runBlocking {
        seedCategory("ex5-cat", "One")
        val pkg = sync.exportPackage(USER)
        // A record the graph does not know about: source sets differ, so the entry
        // points reject the package (Stage 4 targeted corrections — no fallback path).
        val extra = pkg.records.single().copy(recordId = "some-other-record")
        assertFalse(eventPathUsable(pkg.copy(records = pkg.records + extra)))
        // The same package without its records list entirely.
        assertFalse(eventPathUsable(pkg.copy(records = emptyList(), tombstones = emptyList())))
    }

    /** Stage 4 targeted corrections: no public export path can serialize schema 2 —
     *  the service exposes exactly two export funnels, both end in the hardened codec. */
    @Test fun ex18PublicExportPathsCannotSerializeSchemaTwo() = runBlocking {
        seedCategory("ex18-cat", "One")
        // Every public, non-synthetic method that SERIALIZES an export is one of these two
        // funnels. (Suspend functions erase their return type to Object, so match on the
        // name: synthetic default-arg bridges and access$ helpers are filtered out, and
        // recordExport only stamps last-export state — it never serializes a package.)
        val exportFunnels = DeviceSyncService::class.java.methods
            .filter {
                Modifier.isPublic(it.modifiers) && !it.isSynthetic && !it.isBridge &&
                    !it.name.contains('$') && it.name.contains("xport", ignoreCase = true) &&
                    it.name != "recordExport"
            }
            .map { it.name }.toSet()
        assertEquals(setOf("exportPackage", "createExport"), exportFunnels)
        // Both funnels produce a schema-3 document that carries its event graph.
        val exported = sync.createExport(USER)
        assertTrue("createExport is schema 3",
            SyncPackageV3Codec.decodeAny(exported.json.toByteArray()) is DecodedSyncPackage.Events)
        val pkg = sync.exportPackage(USER)
        assertTrue("exportPackage carries the graph", eventPathUsable(pkg))
        // The codec refuses both former schema-2 carriers outright.
        val carrier = SyncPackage(SYNC_FORMAT, uuid(), SYNC_SCHEMA_VERSION, 1_000, "device-x", USER)
        assertThrows(SyncRejectException::class.java) { SyncPackageCodec.encode(carrier) }
        assertThrows(SyncRejectException::class.java) { SyncPackageCodec.encode(pkg.copy(eventGraph = null)) }
        // Records and graph disagree: encode must fail instead of silently writing the
        // legacy format (the removed line-185 fallback).
        val extra = pkg.records.single().copy(recordId = "some-other-record")
        assertThrows(SyncRejectException::class.java) {
            SyncPackageCodec.encode(pkg.copy(records = pkg.records + extra))
        }
        // Trailing Unit-valued assertion keeps the test method void for JUnit 4.
        assertEquals("exportPackage stays schema 3", SYNC_SCHEMA_VERSION, pkg.schemaVersion)
    }

    @Test fun ex6EmptyWorkspaceExportsAndRoundTrips() = runBlocking {
        val pkg = sync.exportPackage(USER)
        assertTrue(pkg.records.isEmpty())
        assertTrue(pkg.tombstones.isEmpty())
        // Nothing to prove ancestry for: an empty graph still round-trips losslessly.
        assertNotNull(pkg.eventGraph)
        val decoded = SyncPackageCodec.decodeBytes(SyncPackageCodec.encode(pkg).toByteArray())
        assertTrue(decoded.records.isEmpty())
        assertNotNull(decoded.eventGraph)
        assertTrue(eventPathUsable(decoded))
    }

    @Test fun ex7OverLimitExportFailsSafelyAndChangesNothing() = runBlocking {
        // ~120 events with a ~160KB payload each push the schema-3 file past 16 MiB.
        seedFeatureChain("ex7-chain", edits = 119, notes = "x".repeat(160_000))
        val before = eventCount()
        val featureBefore = db.dao().feature("ex7-chain")
        try {
            sync.exportPackage(USER)
            fail("expected the over-limit export to refuse; export gate: ${diagnose(sync.exportPackage(USER))}")
        } catch (e: UserError) {
            // Defect B/C: honest over-limit error — no legacy-export instruction.
            assertTrue("message states no export was created: ${e.message}",
                e.message!!.contains("No export was created"))
            assertTrue("message states nothing changed: ${e.message}",
                e.message!!.contains("Nothing was changed"))
            assertFalse("no legacy instruction: ${e.message}",
                e.message!!.contains("legacy"))
        }
        assertEquals("the refused export changed no events", before, eventCount())
        assertEquals("the refused export changed no rows", featureBefore, db.dao().feature("ex7-chain"))
    }

    @Test fun ex8FullAncestryShipsEveryEditOfA200EventRecord() = runBlocking {
        seedFeatureChain("ex8-chain", edits = 199)
        val pkg = sync.exportPackage(USER)
        assertNull("export gate refused: ${diagnose(pkg)}", diagnose(pkg))
        val graph = pkg.eventGraph!!
        val forRecord = graph.events.filter { it.source.sourceId == "ex8-chain" }
        assertEquals("create + 199 edits, full ancestry", 200, forRecord.size)
        assertTrue("the root create ships", forRecord.any { it.parents.isEmpty() && it.operation == "create" })
        val featureLogical = logicalIdFor(RecordKey(USER, REPO, SYNC_FEATURE, "ex8-chain"))
        assertEquals("one frontier head for the chain", 1,
            graph.heads.count { it.logicalId == featureLogical })
        val decoded = SyncPackageCodec.decodeBytes(SyncPackageCodec.encode(pkg).toByteArray())
        assertEquals(200, decoded.eventGraph!!.events.count { it.source.sourceId == "ex8-chain" })
        assertTrue(eventPathUsable(decoded))
    }

    companion object {
        const val USER = 10L
        const val REPO = 42L
    }
}

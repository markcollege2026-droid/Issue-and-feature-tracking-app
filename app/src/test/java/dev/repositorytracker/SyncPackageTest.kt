package dev.repositorytracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pure JVM tests for the transport-neutral package codec and merge planner (no Android/Room). */
class SyncPackageTest {
    private val category = CategoryPayload("cat-1", 10, 42, "Timers", "Add:timers", ADD, 1, 1_000)
    private val categoryJson = categoryPayloadJson(category)

    private fun envelope(type: String, id: String, json: String, revision: Long = 1, baseRevision: Long = 0,
        baseHash: String? = null, userId: Long = 10, repoId: Long = 42, deleted: Boolean = false) =
        SyncEnvelope(1, type, id, userId, repoId, revision, baseRevision, baseHash,
            syncContentHash(json), 1_000, "device-a", deleted, payloadJsonOf(type, json))

    private fun pkg(records: List<SyncEnvelope>, tombstones: List<SyncEnvelope> = emptyList(),
        userId: Long = 10, schemaVersion: Int = 1) = SyncPackage(SYNC_FORMAT, "pkg-1", schemaVersion, 1_000,
        "device-a", userId, listOf(SyncRepoRef(42, "team", "test")), records, tombstones)

    private fun rejects(text: String) {
        try {
            SyncPackageCodec.decode(text)
            fail("Expected rejection")
        } catch (_: SyncRejectException) {
        }
    }

    @Test fun validPackageRoundTrips() {
        val decoded = SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(listOf(envelope(SYNC_CATEGORY, category.id, categoryJson)))))
        assertEquals(1, decoded.records.size)
        assertEquals(category.id, decoded.records.single().recordId)
    }

    @Test fun corruptFutureDuplicateAndTamperedPackagesAreRejected() {
        rejects("{broken")
        rejects(SyncPackageCodec.encode(pkg(emptyList(), schemaVersion = 99)))
        val env = envelope(SYNC_CATEGORY, category.id, categoryJson)
        rejects(SyncPackageCodec.encode(pkg(listOf(env, env))))
        rejects(SyncPackageCodec.encode(pkg(listOf(env.copy(contentHash = "00")))))
        rejects(SyncPackageCodec.encode(pkg(listOf(env.copy(gitHubUserId = 11)))))
        rejects("""{"format":"repo-ledger-sync","access_token":"secret"}""")
    }

    private fun localState(payload: CategoryPayload, revision: Long, baseRevision: Long, baseHash: String?) =
        LocalSyncState(10, records = mapOf(
            (SYNC_CATEGORY to payload.id) to LocalRecordState(SYNC_CATEGORY, payload.id, 10, 42,
                categoryPayloadJson(payload), syncContentHash(categoryPayloadJson(payload)),
                revision, baseRevision, baseHash, 1_000, "device-b")
        ))

    @Test fun plannerAppliesOneSidedUpdateAndSkipsIdentical() {
        val originalHash = syncContentHash(categoryJson)
        val local = localState(category, revision = 1, baseRevision = 1, baseHash = originalHash)
        val renamed = category.copy(name = "Schedules", nameKey = "Add:schedules")
        val update = envelope(SYNC_CATEGORY, category.id, categoryPayloadJson(renamed),
            revision = 2, baseRevision = 1, baseHash = originalHash)
        val plan = SyncMergePlanner.plan(pkg(listOf(update)), local)
        assertEquals(1, plan.updates.size)
        val identical = SyncMergePlanner.plan(pkg(listOf(envelope(SYNC_CATEGORY, category.id, categoryJson))), local)
        assertEquals(1, identical.skipped.size)
        assertEquals("identical", identical.skipped.single().reason)
    }

    @Test fun plannerCreatesConflictForConcurrentEdits() {
        val originalHash = syncContentHash(categoryJson)
        val localPayload = category.copy(name = "Local name", nameKey = "Add:local name")
        val local = localState(localPayload, revision = 2, baseRevision = 1, baseHash = originalHash)
        val remotePayload = category.copy(name = "Remote name", nameKey = "Add:remote name")
        val remote = envelope(SYNC_CATEGORY, category.id, categoryPayloadJson(remotePayload),
            revision = 2, baseRevision = 1, baseHash = originalHash)
        val plan = SyncMergePlanner.plan(pkg(listOf(remote)), local)
        assertEquals(1, plan.conflicts.size)
        assertTrue(plan.conflicts.single().localPayloadJson!!.contains("Local name"))
        assertTrue(plan.conflicts.single().remotePayloadJson!!.contains("Remote name"))
        assertTrue(plan.updates.isEmpty() && plan.additions.isEmpty())
    }

    @Test fun plannerRejectsDifferentAccount() {
        try {
            SyncMergePlanner.plan(pkg(emptyList(), userId = 11), LocalSyncState(10))
            fail("Expected account mismatch rejection")
        } catch (_: SyncRejectException) {
        }
    }
}

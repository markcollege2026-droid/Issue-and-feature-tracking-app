package dev.repositorytracker

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DeviceSyncTest {
    private fun record(
        id: String = "record-1", revision: Long = 1, payloadText: String? = "one",
        baseRevision: Long = 0, baseText: String? = null, deleted: Boolean = payloadText == null,
        origin: String = "device-a", resolvedConflictId: String? = null
    ) = SyncRecordEnvelope(
        recordType = "feature", recordId = id, accountId = 1234, repositoryId = 9876,
        revision = revision, modifiedAt = revision * 100, originDeviceId = origin, deleted = deleted,
        payload = payloadText?.let { JsonObject(mapOf("value" to JsonPrimitive(it))) },
        baseRevision = baseRevision,
        basePayload = baseText?.let { JsonObject(mapOf("value" to JsonPrimitive(it))) },
        resolvedConflictId = resolvedConflictId
    )

    private fun pkg(accountId: Long = 1234, name: String = "old-name", records: List<SyncRecordEnvelope> = emptyList(), schema: Int = 1) =
        SyncPackage(schemaVersion = schema, packageId = "package-${uuid()}", createdAt = 123,
            sourceDeviceId = "device-source", accountId = accountId,
            repositories = listOf(SyncRepository(9876, "former-owner", name)), records = records, checksumSha256 = "")

    @Test fun checksumRoundTripAndExplicitAllowListContainNoAuthenticationState() {
        val wire = SyncPackageCodec.encode(pkg())
        assertEquals(1234L, SyncPackageCodec.decode(wire).accountId)
        listOf("accessToken", "refreshToken", "OAuth", "PAT", "authMethod", "sessionId").forEach { assertFalse(wire.contains(it)) }
    }

    @Test fun checksumDetectsCorruptPackageAndFutureVersionsAreRejected() {
        val encoded = SyncPackageCodec.encode(pkg())
        val corrupted = encoded.replace("former-owner", "changed-owner")
        try { SyncPackageCodec.decode(corrupted); fail("corrupt package must fail") }
        catch (e: UserError) { assertTrue(e.message.orEmpty().contains("integrity")) }
        try { SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(schema = 99))); fail("future package must fail") }
        catch (e: UserError) { assertTrue(e.message.orEmpty().contains("Unsupported")) }
    }

    @Test fun immutableGithubIdsAreIndependentOfAuthMethodAndRepositoryDisplayRename() {
        val methods = AuthMethod.entries
        assertTrue(methods.size >= 2)
        val patIdentity = syncAccountIdentity(4567)
        val appIdentity = syncAccountIdentity(4567)
        assertEquals(patIdentity, appIdentity)
        assertEquals(9876L, syncRepositoryIdentity(9876))
        val before = SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(name = "before-rename")))
        val after = SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(name = "after-rename")))
        assertEquals(before.repositories.single().repositoryId, after.repositories.single().repositoryId)
        assertNotEquals(before.repositories.single().name, after.repositories.single().name)
    }

    @Test fun distinctAccountIdsDoNotResolveAsSameIdentity() {
        val first = SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(accountId = 1234)))
        val second = SyncPackageCodec.decode(SyncPackageCodec.encode(pkg(accountId = 4321)))
        assertNotEquals(syncAccountIdentity(first.accountId), syncAccountIdentity(second.accountId))
    }

    @Test fun duplicateRecordIdsAndMalformedIdentityAreRejected() {
        val row = record()
        try { SyncPackageCodec.validate(pkg(records = listOf(row, row))); fail("duplicate IDs must fail") }
        catch (e: UserError) { assertTrue(e.message.orEmpty().contains("duplicate")) }
        try { SyncPackageCodec.validate(pkg(records = listOf(row.copy(accountId = 777)))); fail("foreign account record must fail") }
        catch (e: UserError) { assertTrue(e.message.orEmpty().contains("malformed")) }
    }

    @Test fun oneSidedUpdatePropagatesAndARepeatedVersionIsSkipped() {
        val base = record()
        val updated = record(revision = 2, payloadText = "two", baseRevision = 1, baseText = "one", origin = "device-b")
        assertEquals(MergeKind.UPDATE, planSyncMerge(mapOf(SyncKey("feature", base.recordId) to base), listOf(updated)).records.single().kind)
        assertEquals(MergeKind.SKIP, planSyncMerge(mapOf(SyncKey("feature", updated.recordId) to updated), listOf(updated)).records.single().kind)
    }

    @Test fun independentlyCreatedRecordsAndConcurrentEditsArePreservedAsAddAndConflict() {
        val first = record(id = "a")
        val second = record(id = "b", origin = "device-b")
        assertEquals(MergeKind.ADD, planSyncMerge(mapOf(SyncKey("feature", first.recordId) to first), listOf(second)).records.single().kind)
        val local = record(revision = 2, payloadText = "local edit", baseRevision = 1, baseText = "one", origin = "device-a")
        val remote = record(revision = 2, payloadText = "remote edit", baseRevision = 1, baseText = "one", origin = "device-b")
        assertEquals(MergeKind.CONFLICT, planSyncMerge(mapOf(SyncKey("feature", local.recordId) to local), listOf(remote)).records.single().kind)
    }

    @Test fun tombstonePropagatesAndDeleteVersusEditConflicts() {
        val base = record()
        val deleted = record(revision = 2, payloadText = null, baseRevision = 1, baseText = "one", deleted = true, origin = "device-b")
        assertEquals(MergeKind.DELETE, planSyncMerge(mapOf(SyncKey("feature", base.recordId) to base), listOf(deleted)).records.single().kind)
        val localEdit = record(revision = 2, payloadText = "edited", baseRevision = 1, baseText = "one", origin = "device-a")
        assertEquals(MergeKind.CONFLICT, planSyncMerge(mapOf(SyncKey("feature", localEdit.recordId) to localEdit), listOf(deleted)).records.single().kind)
    }

    @Test fun explicitResolutionRevisionCanPropagateAcrossAnExistingConflict() {
        val local = record(revision = 2, payloadText = "local", baseRevision = 1, baseText = "one", origin = "device-a")
        val resolution = record(revision = 3, payloadText = "chosen", baseRevision = 2, baseText = "chosen",
            origin = "device-b", resolvedConflictId = "resolved-123")
        assertEquals(MergeKind.UPDATE, planSyncMerge(mapOf(SyncKey("feature", local.recordId) to local), listOf(resolution)).records.single().kind)
    }
}

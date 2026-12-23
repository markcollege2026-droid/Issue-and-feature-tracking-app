package dev.repositorytracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pure JVM tests for the transport-neutral package codec and merge planner (no Android/Room). */
class SyncPackageTest {
    private val category = CategoryPayload("cat-1", 10, 42, "Timers", "Add:timers", ADD, 1, 1_000)
    private val categoryJson = categoryPayloadJson(category)
    private val feature = Feature(
        id = "feature-1", userId = 10, repoId = 42, title = "Timer feature", type = ADD,
        categoryId = category.id, sortOrder = 1, createdAt = 1_000, updatedAt = 1_000
    ).toPayload()

    private fun envelope(type: String, id: String, json: String, revision: Long = 1, baseRevision: Long = 0,
        baseHash: String? = null, userId: Long = 10, repoId: Long = 42, deleted: Boolean = false,
        previousHash: String? = null, previousRevision: Long = 0) =
        SyncEnvelope(1, type, id, userId, repoId, revision, baseRevision, baseHash,
            syncContentHash(json), 1_000, "device-a", deleted, payloadJsonOf(type, json),
            previousHash = previousHash, previousRevision = previousRevision)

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

    /** The content rules stay enforced on the in-memory carrier even though files are schema-3. */
    private fun rejectsValidate(p: SyncPackage) {
        try {
            SyncPackageCodec.validate(p)
            fail("Expected validation rejection")
        } catch (_: SyncRejectException) {
        }
    }

    @Test fun schemaOneContentIsValidatedButSchemaOneFilesAreRejected() {
        // Owner policy 2026-12-23 (defect C): schema 3 is the only file format. The content
        // rules still apply to the in-memory package the validator sees.
        val p = pkg(listOf(envelope(SYNC_CATEGORY, category.id, categoryJson)))
        SyncPackageCodec.validate(p)
        assertEquals(1, p.records.size)
        assertEquals(category.id, p.records.single().recordId)
        rejects(SyncPackageCodec.encode(p))
    }

    @Test fun credentialShapedNotesAreRejectedOnExportValidationAsWellAsImport() {
        // Synthetic placeholder, not a real credential.
        val sensitive = feature.copy(notes = "ghp_" + "x".repeat(25))
        val candidate = pkg(listOf(envelope(SYNC_FEATURE, sensitive.id, featurePayloadJson(sensitive))))
        try {
            SyncPackageCodec.validate(candidate)
            fail("Export validation must not emit this token-shaped value")
        } catch (_: SyncRejectException) {
        }
        rejects(SyncPackageCodec.encode(candidate))
    }

    @Test fun totalHistoryLimitRejectsWithoutTruncating() {
        val ancestors = (0 until SYNC_MAX_ANCESTORS_PER_RECORD).map { syncContentHash("history-$it") }
        fun record(i: Int): SyncEnvelope {
            val value = category.copy(id = "cat-$i", name = "Category $i", nameKey = "$ADD:category $i")
            return envelope(SYNC_CATEGORY, value.id, categoryPayloadJson(value))
                .copy(schemaVersion = 2, ancestorHashes = ancestors)
        }
        val within = pkg((0 until 156).map(::record), schemaVersion = 2)
        SyncPackageCodec.validate(within)
        val tooMany = pkg((0 until 157).map(::record), schemaVersion = 2)
        try {
            SyncPackageCodec.validate(tooMany)
            fail("History above the global limit must not be silently truncated")
        } catch (e: SyncRejectException) {
            assertTrue(e.message!!.contains("No data was changed"))
        }
        assertEquals(128, tooMany.records.first().ancestorHashes.size)
    }

    @Test fun supportedAddAndRemoveCategoryAndFeatureTypesAreAccepted() {
        val removalCategory = category.copy(
            id = "cat-remove", name = "Removal backlog", nameKey = "$REMOVE:${categoryKey("Removal backlog")}", type = REMOVE
        )
        val removalFeature = feature.copy(id = "feature-remove", type = REMOVE, categoryId = removalCategory.id)
        val records = listOf(
            envelope(SYNC_CATEGORY, category.id, categoryJson),
            envelope(SYNC_CATEGORY, removalCategory.id, categoryPayloadJson(removalCategory)),
            envelope(SYNC_FEATURE, feature.id, featurePayloadJson(feature)),
            envelope(SYNC_FEATURE, removalFeature.id, featurePayloadJson(removalFeature))
        )

        // The production package validator still accepts these types in memory; the schema-1
        // FILE they would serialize to is rejected (defect C).
        val p = pkg(records)
        SyncPackageCodec.validate(p)
        assertEquals(ADD, p.records.first { it.recordId == category.id }.let { decodeCategoryPayload(it.payload!!).type })
        assertEquals(REMOVE, p.records.first { it.recordId == removalCategory.id }.let { decodeCategoryPayload(it.payload!!).type })
        assertEquals(ADD, p.records.first { it.recordId == feature.id }.let { decodeFeaturePayload(it.payload!!).type })
        assertEquals(REMOVE, p.records.first { it.recordId == removalFeature.id }.let { decodeFeaturePayload(it.payload!!).type })
        assertEquals(1, p.schemaVersion)
        rejects(SyncPackageCodec.encode(p))
    }

    @Test fun malformedCategoryTypeAndNameKeysAreRejectedDuringDecode() {
        val wrongPrefix = category.copy(nameKey = "$REMOVE:${categoryKey(category.name)}")
        rejectsValidate(pkg(listOf(envelope(SYNC_CATEGORY, wrongPrefix.id, categoryPayloadJson(wrongPrefix)))))
        rejects(SyncPackageCodec.encode(pkg(listOf(
            envelope(SYNC_CATEGORY, wrongPrefix.id, categoryPayloadJson(wrongPrefix))
        ))))

        val wrongNormalizedName = category.copy(nameKey = "${ADD}:timer")
        rejects(SyncPackageCodec.encode(pkg(listOf(
            envelope(SYNC_CATEGORY, wrongNormalizedName.id, categoryPayloadJson(wrongNormalizedName))
        ))))

        val unsupportedType = category.copy(type = "Archive", nameKey = "Archive:${categoryKey(category.name)}")
        rejects(SyncPackageCodec.encode(pkg(listOf(
            envelope(SYNC_CATEGORY, unsupportedType.id, categoryPayloadJson(unsupportedType))
        ))))
    }

    @Test fun unsupportedFeatureAndEnvelopeRecordTypesAreRejectedDuringDecode() {
        val unsupportedFeature = feature.copy(type = "Archive")
        rejects(SyncPackageCodec.encode(pkg(listOf(
            envelope(SYNC_FEATURE, unsupportedFeature.id, featurePayloadJson(unsupportedFeature))
        ))))

        val unsupportedRecord = envelope("task", category.id, categoryJson)
        rejects(SyncPackageCodec.encode(pkg(listOf(unsupportedRecord))))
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

    @Test fun retainedAncestryIsValidatedAndLegacyVersionOneRemainsExplicit() {
        val v0 = syncContentHash(categoryJson)
        val v1 = syncContentHash(categoryPayloadJson(category.copy(name = "V1", nameKey = "Add:v1")))
        val v2Payload = category.copy(name = "V2", nameKey = "Add:v2")
        val json = categoryPayloadJson(v2Payload)
        val v2 = envelope(SYNC_CATEGORY, category.id, json, revision = 3, baseRevision = 1,
            baseHash = v0, previousHash = v1, previousRevision = 2).copy(
            schemaVersion = 2, ancestorHashes = listOf(v1, v0))
        val v2Package = pkg(listOf(v2), schemaVersion = 2)
        SyncPackageCodec.validate(v2Package)
        assertEquals(listOf(v1, v0), v2Package.records.single().ancestorHashes)
        rejects(SyncPackageCodec.encode(v2Package))

        // A full bounded list may legitimately have pruned a valid, older common base. Keep the
        // base field, but do not require the old hash to survive in the ancestry array.
        val fullHistory = (0 until SYNC_MAX_ANCESTORS_PER_RECORD)
            .map { it.toString(16).padStart(64, '0') }
        val prunedBaseHash = "f".repeat(64)
        val boundaryEnvelope = v2.copy(baseHash = prunedBaseHash,
            previousHash = fullHistory.first(), ancestorHashes = fullHistory)
        val boundaryPackage = pkg(listOf(boundaryEnvelope), schemaVersion = 2)
        SyncPackageCodec.validate(boundaryPackage)
        assertEquals(2, boundaryPackage.schemaVersion)
        assertEquals(SYNC_MAX_ANCESTORS_PER_RECORD, boundaryPackage.records.single().ancestorHashes.size)
        assertEquals(prunedBaseHash, boundaryPackage.records.single().baseHash)
        assertTrue(prunedBaseHash !in boundaryPackage.records.single().ancestorHashes)
        rejectsValidate(pkg(listOf(boundaryEnvelope.copy(baseHash = "g".repeat(64))), schemaVersion = 2))
        rejects(SyncPackageCodec.encode(pkg(listOf(boundaryEnvelope.copy(baseHash = "g".repeat(64))), schemaVersion = 2)))

        // Without a full history window, omission of the separately recorded base is malformed.
        rejectsValidate(pkg(listOf(v2.copy(ancestorHashes = listOf(v1))), schemaVersion = 2))

        // A v1 package may omit retained history, but may not smuggle v2 lineage fields under
        // the old schema number: old previousHash/baseHash keep their existing immediate meaning.
        val old = envelope(SYNC_CATEGORY, category.id, categoryJson)
        val oldPkg = pkg(listOf(old), schemaVersion = 1)
        SyncPackageCodec.validate(oldPkg)
        assertEquals(1, oldPkg.schemaVersion)
        // Every schema-1/2 file is rejected outright, whatever its content (defect C)…
        rejects(SyncPackageCodec.encode(oldPkg))
        // …while the content rules stay enforced on the in-memory packages the validator sees.
        val forgedV1 = old.copy(ancestorHashes = listOf(v0))
        rejectsValidate(pkg(listOf(forgedV1), schemaVersion = 1))
        rejectsValidate(pkg(listOf(v2.copy(ancestorHashes = listOf(v1, v1, v0))), schemaVersion = 2))
        rejectsValidate(pkg(listOf(v2.copy(ancestorHashes = listOf("bad", v1, v0))), schemaVersion = 2))
        rejectsValidate(pkg(listOf(v2.copy(ancestorHashes = listOf(v0))), schemaVersion = 2))
        val tooLong = (0..SYNC_MAX_ANCESTORS_PER_RECORD).map { it.toString(16).padStart(64, '0') }
        rejectsValidate(pkg(listOf(v2.copy(previousHash = tooLong.first(), baseHash = tooLong.last(),
            ancestorHashes = tooLong)), schemaVersion = 2))
    }

    @Test fun inconsistentAncestryIsRejected() {
        val env = envelope(SYNC_CATEGORY, category.id, categoryJson)
        // A previous hash without a previous revision (or vice versa) is malformed ancestry.
        rejects(SyncPackageCodec.encode(pkg(listOf(env.copy(previousHash = syncContentHash(categoryJson))))))
        rejects(SyncPackageCodec.encode(pkg(listOf(env.copy(previousRevision = 1)))))
        rejects(SyncPackageCodec.encode(pkg(listOf(env.copy(previousHash = "short", previousRevision = 1)))))
    }

    @Test fun plannerFastForwardsWhenRemoteDescendsFromLocalCurrent() {
        // Local holds v1 but its recorded common base is still v0 (for example it received v1
        // through a delayed package). Remote holds v2 whose previous version is v1, so this is
        // a one-sided fast-forward even though neither side's base points at the other's
        // current version.
        val v0 = syncContentHash(categoryJson)
        val v1Payload = category.copy(name = "V1 name", nameKey = "Add:v1 name")
        val v1Json = categoryPayloadJson(v1Payload)
        val v1 = syncContentHash(v1Json)
        val v2Payload = category.copy(name = "V2 name", nameKey = "Add:v2 name")
        val local = LocalSyncState(10, records = mapOf(
            (SYNC_CATEGORY to category.id) to LocalRecordState(SYNC_CATEGORY, category.id, 10, 42,
                v1Json, v1, revision = 5, baseRevision = 1, baseHash = v0,
                modifiedAt = 1_000, originDeviceId = "device-b", previousHash = v0, previousRevision = 1)))
        val remote = envelope(SYNC_CATEGORY, category.id, categoryPayloadJson(v2Payload),
            revision = 6, baseRevision = 1, baseHash = v0, previousHash = v1, previousRevision = 5)
        val plan = SyncMergePlanner.plan(pkg(listOf(remote)), local)
        assertEquals(1, plan.updates.size)
        assertTrue(plan.conflicts.isEmpty())
    }

    @Test fun plannerUsesCompleteHistoryForOldAncestorsAndRealDescendants() {
        val v0 = syncContentHash(categoryJson)
        val v1Payload = category.copy(name = "V1", nameKey = "Add:v1")
        val v1Json = categoryPayloadJson(v1Payload)
        val v1 = syncContentHash(v1Json)
        val v2Payload = category.copy(name = "V2", nameKey = "Add:v2")
        val v2Json = categoryPayloadJson(v2Payload)
        val v2 = syncContentHash(v2Json)
        val local = LocalSyncState(10, records = mapOf(
            (SYNC_CATEGORY to category.id) to LocalRecordState(SYNC_CATEGORY, category.id, 10, 42,
                v2Json, v2, revision = 3, baseRevision = 1, baseHash = v0,
                modifiedAt = 1_000, originDeviceId = "device-b", previousHash = v1, previousRevision = 2,
                ancestorHashes = listOf(v1, v0))))

        val old = envelope(SYNC_CATEGORY, category.id, categoryJson)
        val oldPlan = SyncMergePlanner.plan(pkg(listOf(old)), local)
        assertEquals("known-ancestor", oldPlan.skipped.single().reason)
        assertTrue(oldPlan.conflicts.isEmpty())

        val v3Payload = category.copy(name = "V3", nameKey = "Add:v3")
        val v3Json = categoryPayloadJson(v3Payload)
        val descendant = envelope(SYNC_CATEGORY, category.id, v3Json, revision = 4,
            baseRevision = 3, baseHash = v2, previousHash = v2, previousRevision = 3).copy(
            schemaVersion = 2, ancestorHashes = listOf(v2, v1, v0))
        val descendantPlan = SyncMergePlanner.plan(pkg(listOf(descendant), schemaVersion = 2), local)
        assertEquals(1, descendantPlan.updates.size)
        assertTrue(descendantPlan.conflicts.isEmpty())

        val unknownPayload = category.copy(name = "unrelated", nameKey = "Add:unrelated")
        val unknownJson = categoryPayloadJson(unknownPayload)
        val unknown = envelope(SYNC_CATEGORY, category.id, unknownJson, revision = 2)
        val unknownPlan = SyncMergePlanner.plan(pkg(listOf(unknown)), local)
        assertEquals(1, unknownPlan.conflicts.size)
        assertTrue(unknownPlan.updates.isEmpty())
    }

    @Test fun plannerRejectsDifferentAccount() {
        try {
            SyncMergePlanner.plan(pkg(emptyList(), userId = 11), LocalSyncState(10))
            fail("Expected account mismatch rejection")
        } catch (_: SyncRejectException) {
        }
    }
}

package dev.repositorytracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression scenarios against the real, transport-independent merge planner. */
class SyncPlannerRegressionTest {
    private val user = 10L
    private val repo = 42L
    private val device = "device-a"

    private fun category(id: String, name: String, repository: Long = repo) =
        CategoryPayload(id, user, repository, name, "$ADD:${categoryKey(name)}", ADD, 1L, 1000L)

    private fun feature(id: String, categoryId: String, repository: Long = repo, linkedId: String? = null) =
        Feature(id = id, userId = user, repoId = repository, title = id, categoryId = categoryId,
            linkedSimpleId = linkedId, sortOrder = 1L, createdAt = 1000L, updatedAt = 1000L).toPayload()

    private fun envelope(type: String, id: String, repository: Long, json: String,
        revision: Long = 1L, previousJson: String? = null): SyncEnvelope {
        val previousHash = previousJson?.let(::syncContentHash)
        return SyncEnvelope(SYNC_SCHEMA_VERSION, type, id, user, repository, revision,
            if (previousHash == null) 0L else revision - 1, previousHash, syncContentHash(json),
            1000L, device, payload = payloadJsonOf(type, json), previousHash = previousHash,
            previousRevision = if (previousHash == null) 0L else revision - 1,
            ancestorHashes = listOfNotNull(previousHash))
    }

    private fun pkg(vararg records: SyncEnvelope) = SyncPackage(
        SYNC_FORMAT, "package-1", SYNC_SCHEMA_VERSION, 1000L, device, user,
        records.map { it.gitHubRepositoryId }.distinct().map { SyncRepoRef(it) }, records.toList())

    private fun localCategory(value: CategoryPayload): LocalRecordState {
        val json = categoryPayloadJson(value)
        val hash = syncContentHash(json)
        return LocalRecordState(SYNC_CATEGORY, value.id, user, value.repoId, json, hash, 1L, 1L,
            hash, 1000L, "device-b")
    }

    private fun localFeature(value: FeaturePayload): LocalRecordState {
        val json = featurePayloadJson(value)
        val hash = syncContentHash(json)
        return LocalRecordState(SYNC_FEATURE, value.id, user, value.repoId, json, hash, 1L, 1L,
            hash, 1000L, "device-b")
    }

    private fun local(vararg records: LocalRecordState) = LocalSyncState(user,
        records = records.associateBy { it.recordType to it.recordId })

    @Test fun singleCategoryRenameFastForwards() {
        val original = category("a", "Alpha")
        val renamed = original.copy(name = "Gamma", nameKey = "$ADD:gamma")
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_CATEGORY, original.id, repo,
            categoryPayloadJson(renamed), 2, categoryPayloadJson(original))), local(localCategory(original)))
        assertEquals(1, plan.updates.size)
        assertTrue(plan.problems.isEmpty())
        assertTrue(plan.conflicts.isEmpty())
    }

    @Test fun categoryRenameCanReuseNameFreedByAnotherUpdate() {
        val alpha = category("a", "Alpha")
        val beta = category("b", "Beta")
        val alphaToGamma = alpha.copy(name = "Gamma", nameKey = "$ADD:gamma")
        val betaToAlpha = beta.copy(name = "Alpha", nameKey = "$ADD:alpha")
        val plan = SyncMergePlanner.plan(pkg(
            envelope(SYNC_CATEGORY, alpha.id, repo, categoryPayloadJson(alphaToGamma), 2, categoryPayloadJson(alpha)),
            envelope(SYNC_CATEGORY, beta.id, repo, categoryPayloadJson(betaToAlpha), 2, categoryPayloadJson(beta))
        ), local(localCategory(alpha), localCategory(beta)))
        assertTrue("Both renames are valid in the final state", plan.problems.isEmpty())
        assertEquals(setOf("a", "b"), plan.updates.map { it.canonicalId }.toSet())
    }

    @Test fun importedFeatureCannotUseAnotherRepositorysCategory() {
        val foreignCategory = category("foreign-category", "Foreign", repo + 1)
        val incoming = feature("feature", foreignCategory.id)
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_FEATURE, incoming.id, repo,
            featurePayloadJson(incoming))), local(localCategory(foreignCategory)))
        assertTrue("A category from a different repository must not satisfy the dependency", plan.additions.isEmpty())
        assertTrue(plan.problems.any { it.recordId == incoming.id })
    }

    @Test fun rejectedFeatureUpdateDoesNotHideTheExistingFeatureFromOtherRecords() {
        val cat = category("cat", "Timers")
        val current = feature("existing", cat.id)
        val invalidUpdate = current.copy(linkedSimpleId = "missing")
        val bug = Bug(id = "bug", userId = user, repoId = repo, title = "Bug", linkedItemId = current.id,
            createdAt = 1000L, updatedAt = 1000L).toPayload()
        val plan = SyncMergePlanner.plan(pkg(
            envelope(SYNC_FEATURE, current.id, repo, featurePayloadJson(invalidUpdate), 2, featurePayloadJson(current)),
            envelope(SYNC_BUG, bug.id, repo, bugPayloadJson(bug))
        ), local(localCategory(cat), localFeature(current)))
        assertTrue(plan.problems.any { it.recordId == current.id })
        assertTrue("The unchanged local feature still exists and can satisfy the bug's link",
            plan.additions.any { it.canonicalId == bug.id && it.envelope.recordType == SYNC_BUG })
    }

    @Test fun importedBugCannotLinkToFeatureInAnotherRepository() {
        val cat = category("foreign-cat", "Foreign", repo + 1)
        val foreignFeature = feature("foreign-feature", cat.id, repo + 1)
        val incoming = Bug(id = "bug", userId = user, repoId = repo, title = "Bug",
            linkedItemId = foreignFeature.id, createdAt = 1000L, updatedAt = 1000L).toPayload()
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_BUG, incoming.id, repo,
            bugPayloadJson(incoming))), local(localCategory(cat), localFeature(foreignFeature)))
        assertTrue("Cross-repository bug links must be rejected", plan.additions.isEmpty())
        assertTrue(plan.problems.any { it.recordId == incoming.id })
    }

    @Test fun importedFeatureCannotLinkToFeatureInAnotherRepository() {
        val localCategory = category("cat", "Local")
        val foreignCategory = category("foreign-cat", "Foreign", repo + 1)
        val foreignFeature = feature("foreign-feature", foreignCategory.id, repo + 1)
        val incoming = feature("feature", localCategory.id, linkedId = foreignFeature.id)
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_FEATURE, incoming.id, repo,
            featurePayloadJson(incoming))), local(localCategory(localCategory),
            localCategory(foreignCategory), localFeature(foreignFeature)))
        assertTrue("Cross-repository feature links must be rejected", plan.additions.isEmpty())
        assertTrue(plan.problems.any { it.recordId == incoming.id })
    }

    @Test fun missingFeatureLinkIsReportedAsDependencyProblem() {
        val cat = category("cat", "Timers")
        val incoming = feature("feature", cat.id, linkedId = "missing")
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_FEATURE, incoming.id, repo,
            featurePayloadJson(incoming))), local(localCategory(cat)))
        assertTrue(plan.additions.isEmpty())
        assertTrue(plan.problems.any { it.recordId == incoming.id })
    }

    @Test fun featureWithCategoryInSameRepositoryIsAccepted() {
        val cat = category("cat", "Timers")
        val incoming = feature("feature", cat.id)
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_FEATURE, incoming.id, repo,
            featurePayloadJson(incoming))), local(localCategory(cat)))
        assertEquals(1, plan.additions.size)
        assertTrue(plan.problems.isEmpty())
    }

    // Repeated content (X -> Y -> X) makes a bare hash match ambiguous. The planner must ask
    // the user (a preserved conflict) whenever the revision counters do not corroborate the
    // ancestry reading, instead of silently applying or skipping a version.

    @Test fun staleAncestorMatchConflictsInsteadOfFastForwarding() {
        val alpha = category("a", "Alpha")
        val beta = alpha.copy(name = "Beta", nameKey = "$ADD:beta")
        val gamma = alpha.copy(name = "Gamma", nameKey = "$ADD:gamma")
        // This device went Alpha -> Beta -> Alpha and is at revision 3 with Alpha content
        // again. The incoming Gamma is a concurrent revision-2 edit from the original Alpha;
        // its ancestor/base/previous hashes all match the current Alpha content, but it is
        // not a descendant of the revision-3 revert, so it must not fast-forward over it.
        val localState = localCategory(alpha).copy(revision = 3L, baseRevision = 1L,
            previousHash = syncContentHash(categoryPayloadJson(beta)), previousRevision = 2L,
            ancestorHashes = listOf(syncContentHash(categoryPayloadJson(beta))))
        val plan = SyncMergePlanner.plan(pkg(envelope(SYNC_CATEGORY, alpha.id, repo,
            categoryPayloadJson(gamma), 2, categoryPayloadJson(alpha))), local(localState))
        assertTrue(plan.updates.isEmpty())
        assertEquals(1, plan.conflicts.size)
    }

    @Test fun newerRepeatedContentIsNotSkippedAsKnownAncestor() {
        val alpha = category("a", "Alpha")
        val beta = alpha.copy(name = "Beta", nameKey = "$ADD:beta")
        val gamma = alpha.copy(name = "Gamma", nameKey = "$ADD:gamma")
        // Local Gamma (revision 2) lists Alpha as an ancestor. The incoming Alpha is a
        // concurrent revision-3 revert (Alpha -> Beta -> Alpha) whose lineage does not
        // include Gamma, so it is not the old ancestor version and must not be skipped.
        val localState = localCategory(gamma).copy(revision = 2L, baseRevision = 1L,
            baseHash = syncContentHash(categoryPayloadJson(alpha)),
            previousHash = syncContentHash(categoryPayloadJson(alpha)), previousRevision = 1L,
            ancestorHashes = listOf(syncContentHash(categoryPayloadJson(alpha))))
        val incoming = envelope(SYNC_CATEGORY, alpha.id, repo,
            categoryPayloadJson(alpha), 3, categoryPayloadJson(beta))
        val plan = SyncMergePlanner.plan(pkg(incoming), local(localState))
        assertTrue(plan.updates.isEmpty())
        assertTrue(plan.skipped.none { it.reason == "known-ancestor" || it.reason == "keep-local" })
        assertEquals(1, plan.conflicts.size)
    }

    @Test fun staleTombstoneDoesNotDeleteRecreatedRecord() {
        val alpha = category("a", "Alpha")
        val alphaJson = categoryPayloadJson(alpha)
        // The record was deleted at revision 2 on the other device, then recreated here and is
        // now at revision 3 with the same content. The delayed tombstone must not delete it.
        val localState = localCategory(alpha).copy(revision = 3L, baseRevision = 1L)
        val tombstone = SyncEnvelope(SYNC_SCHEMA_VERSION, SYNC_CATEGORY, alpha.id, user, repo,
            revision = 2L, baseRevision = 1L, baseHash = syncContentHash(alphaJson),
            contentHash = syncContentHash(alphaJson), modifiedAt = 1000L, originDeviceId = device,
            deleted = true, payload = payloadJsonOf(SYNC_CATEGORY, alphaJson),
            ancestorHashes = listOf(syncContentHash(alphaJson)))
        val plan = SyncMergePlanner.plan(
            SyncPackage(SYNC_FORMAT, "package-1", SYNC_SCHEMA_VERSION, 1000L, device, user,
                listOf(SyncRepoRef(repo)), emptyList(), listOf(tombstone)),
            local(localState))
        assertTrue(plan.deletions.isEmpty())
        assertEquals(1, plan.conflicts.size)
    }
}

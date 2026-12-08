package dev.repositorytracker

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SyncPackageV3Test {
    private val a = WireSource(10, 42, "category", "source-a")
    private val b = WireSource(10, 42, "category", "source-b")
    private fun payload(s: WireSource, title: String = "Timers") = JsonObject(linkedMapOf(
        "id" to JsonPrimitive(s.sourceId), "userId" to JsonPrimitive(s.userId),
        "repoId" to JsonPrimitive(s.repoId), "name" to JsonPrimitive(title),
        "nameKey" to JsonPrimitive("Add:" + title.lowercase()), "type" to JsonPrimitive("Add"),
        "sortOrder" to JsonPrimitive(1), "createdAt" to JsonPrimitive(100)))
    private fun event(id: String, source: WireSource = a, logical: String = "logical-a",
        op: String = "create", parents: List<String> = emptyList(), deleted: Boolean = false,
        unknown: Boolean = false, name: String = "Timers"): WireEvent {
        val payload = payload(source, name)
        return WireEvent(id, source, logical, op, parents, deleted, payload,
            SyncPackageV3Codec.payloadHash(payload), "device-a", 123, unknown)
    }
    private fun pkg(events: List<WireEvent> = listOf(event("one")),
        external: List<WireExternalEvent> = emptyList(), heads: List<WireHead> = emptyList(),
        decisions: List<WireReconciliation> = emptyList()) = SyncPackageV3(
        SYNC_FORMAT, 3, "pkg", "device", 10, 100, listOf(42), events, external, heads, decisions)
    private fun rejects(p: SyncPackageV3) = assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.validate(p) }
    private fun rejectsText(t: String) = assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decode(t) }

    @Test fun roundTripCanonicalHashesAreStableAndPayloadOrderDoesNotMatter() {
        val one = event("one")
        val reversed = JsonObject(one.payload.entries.reversed().associate { it.key to it.value })
        assertEquals(SyncPackageV3Codec.payloadHash(one.payload), SyncPackageV3Codec.payloadHash(reversed))
        assertEquals(SyncPackageV3Codec.canonicalPayload(one.payload), SyncPackageV3Codec.canonicalPayload(reversed))
        val first = SyncPackageV3Codec.encode(pkg(listOf(one)))
        assertEquals(first, SyncPackageV3Codec.encode(pkg(listOf(one.copy(payload = reversed)))))
        assertEquals(pkg(listOf(one)), SyncPackageV3Codec.decode(first))
        assertEquals(first, SyncPackageV3Codec.encode(SyncPackageV3Codec.decode(first)))
    }

    @Test fun featureAndBugPayloadShapesAreAccepted() {
        val featureSource = WireSource(10, 42, "feature", "feature-1")
        val bugSource = WireSource(10, 42, "bug", "bug-1")
        val feature = Feature(id = "feature-1", userId = 10, repoId = 42, categoryId = "source-a", title = "Feature")
        val bug = Bug(id = "bug-1", userId = 10, repoId = 42, title = "Bug")
        val fp = payloadJsonOf("feature", featurePayloadJson(feature.toPayload()))
        val bp = payloadJsonOf("bug", bugPayloadJson(bug.toPayload()))
        val fe = event("feature", featureSource).copy(payload = fp, payloadHash = SyncPackageV3Codec.payloadHash(fp))
        val be = event("bug", bugSource).copy(payload = bp, payloadHash = SyncPackageV3Codec.payloadHash(bp))
        val p = pkg(listOf(fe, be))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
    }

    @Test fun repeatedPayloadsAreDistinctEventsAndTamperingFails() {
        val one = event("one")
        val two = event("two", op = "edit", parents = listOf("one"))
        assertEquals(one.payloadHash, two.payloadHash)
        SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(pkg(listOf(one, two))))
        rejects(pkg(listOf(two.copy(payload = payload(a, "changed")))))
        val text = SyncPackageV3Codec.encode(pkg()).replace("Timers", "Modified")
        rejectsText(text)
    }

    @Test fun duplicateEventIdsAndChangedContentAreRejected() {
        val one = event("one")
        rejects(pkg(listOf(one, one)))
        rejects(pkg(listOf(one, event("one", name = "other"))))
    }

    @Test fun multipleParentsAndConcurrentHeadsAreAllowed() {
        val one = event("one")
        val left = event("left", op = "edit", parents = listOf("one"))
        val right = event("right", op = "edit", parents = listOf("one"))
        val resolved = event("resolved", op = "resolve", parents = listOf("left", "right"))
        val p = pkg(listOf(one, left, right, resolved), heads = listOf(WireHead("logical-a", "left"), WireHead("logical-a", "right")))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
        rejects(pkg(listOf(resolved.copy(parents = listOf("left", "left")))))
        rejects(pkg(listOf(event("self", op = "edit", parents = listOf("self")))))
    }

    @Test fun cyclesAndUndeclaredParentsAreRejectedButExplicitBoundariesAreUnknown() {
        val one = event("one", op = "edit", parents = listOf("two"))
        val two = event("two", op = "edit", parents = listOf("one"))
        rejects(pkg(listOf(one, two)))
        rejects(pkg(listOf(one)))
        val boundary = WireExternalEvent("two", a, "logical-a")
        val p = pkg(listOf(one), listOf(boundary))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
        rejects(pkg(listOf(one), listOf(boundary, boundary)))
        rejects(pkg(listOf(event("one")), listOf(boundary)))
    }

    @Test fun scopesAndRecordTypesMustMatchParentsAndPayload() {
        val one = event("one")
        rejects(pkg(listOf(one.copy(source = a.copy(userId = 20)))))
        rejects(pkg(listOf(one.copy(source = a.copy(repoId = 43)))))
        rejects(pkg(listOf(one.copy(source = a.copy(recordType = "other")))))
        val remote = event("two", source = a.copy(repoId = 43))
        rejects(pkg(listOf(one.copy(operation = "edit", parents = listOf("two")), remote)).copy(repositoryIds = listOf(42, 43)))
        rejects(pkg(listOf(one.copy(payload = payload(a.copy(userId = 20)), payloadHash = SyncPackageV3Codec.payloadHash(payload(a.copy(userId = 20)))))))
        val missing = JsonObject(one.payload.filterKeys { it != "name" })
        rejects(pkg(listOf(one.copy(payload = missing, payloadHash = SyncPackageV3Codec.payloadHash(missing)))))
        val wrongType = JsonObject(one.payload + ("sortOrder" to JsonPrimitive("not-a-number")))
        rejects(pkg(listOf(one.copy(payload = wrongType, payloadHash = SyncPackageV3Codec.payloadHash(wrongType)))))
    }

    @Test fun reconciliationRequiresReviewedMembersAndMatchingHeadParents() {
        val one = event("one")
        val two = event("two", b, "logical-b")
        val join = event("join", a, "shared", "reconcile", listOf("one", "two"))
        val decision = WireReconciliation("join", "shared", listOf(WireReviewedHead(a, "one"), WireReviewedHead(b, "two")))
        val p = pkg(listOf(one, two, join), decisions = listOf(decision), heads = listOf(WireHead("shared", "join")))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
        rejects(p.copy(reconciliations = emptyList()))
        rejects(p.copy(reconciliations = listOf(decision, decision)))
        rejects(p.copy(reconciliations = listOf(decision.copy(logicalId = "wrong"))))
        rejects(p.copy(reconciliations = listOf(decision.copy(reviewed = listOf(WireReviewedHead(a, "one"), WireReviewedHead(a, "two"))))))
        rejects(p.copy(reconciliations = listOf(decision.copy(reviewed = listOf(WireReviewedHead(a, "one"), WireReviewedHead(b.copy(repoId = 99), "two"))))))
    }

    @Test fun competingReconciliationsAreRepresentableNotAutomaticAliases() {
        val one = event("one"); val two = event("two", b, "logical-b")
        val j1 = event("join-1", a, "shared-1", "reconcile", listOf("one", "two"))
        val j2 = event("join-2", b, "shared-2", "reconcile", listOf("one", "two"))
        val heads = listOf(WireReviewedHead(a, "one"), WireReviewedHead(b, "two"))
        val p = pkg(listOf(one, two, j1, j2), decisions = listOf(
            WireReconciliation("join-1", "shared-1", heads), WireReconciliation("join-2", "shared-2", heads)))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
    }

    @Test fun deletedRestoreAndCheckpointStateMustBeExplicit() {
        val one = event("one")
        val deleted = event("delete", op = "delete", parents = listOf("one"), deleted = true)
        val restore = event("restore", op = "restore", parents = listOf("delete"))
        val checkpoint = event("checkpoint", op = "checkpoint", unknown = true)
        SyncPackageV3Codec.validate(pkg(listOf(one, deleted, restore, checkpoint)))
        rejects(pkg(listOf(one, deleted.copy(deleted = false))))
        rejects(pkg(listOf(one, restore.copy(deleted = true))))
        rejects(pkg(listOf(checkpoint.copy(ancestryUnknown = false))))
        rejects(pkg(listOf(one.copy(deleted = true))))
    }

    @Test fun malformedJsonVersionAndMetadataAreRejected() {
        rejectsText("{broken")
        val encoded = SyncPackageV3Codec.encode(pkg())
        rejectsText(encoded.replace("\"schemaVersion\":3", "\"schemaVersion\":4"))
        rejectsText(encoded.replace("\"schemaVersion\":3", "\"schemaVersion\":3,\"schemaVersion\":3"))
        rejectsText(encoded.dropLast(1))
        rejects(pkg().copy(packageId = ""))
        rejects(pkg().copy(repositoryIds = listOf(42, 42)))
        rejects(pkg(heads = listOf(WireHead("wrong", "one"))))
        assertThrows(SyncRejectException::class.java) { SyncPackageCodec.decode(encoded) }
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decodeAny("{\"schemaVersion\":4}".toByteArray()) }
    }

    @Test fun exactByteLimitAndTooManyRecordsAreRejectedBeforeDecodeAllocation() {
        val text = SyncPackageV3Codec.encode(pkg(emptyList()))
        val exact = text.toByteArray() + ByteArray(SYNC_MAX_PACKAGE_BYTES - text.toByteArray().size) { ' '.code.toByte() }
        assertEquals(pkg(emptyList()), SyncPackageV3Codec.decodeBytes(exact))
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decodeBytes(exact + byteArrayOf(32)) }
        val huge = text.replace("\"events\":[]", "\"events\":[" + List(SYNC_V3_MAX_EVENTS + 1) { "{}" }.joinToString(",") + "]")
        rejectsText(huge)
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decodeBytes(byteArrayOf(0xC3.toByte(), 0x28)) }
    }

    @Test fun legacyVersionsDecodeWithoutFabricatingEventAncestry() {
        for (version in listOf(1, 2)) {
            val old = SyncPackage(SYNC_FORMAT, "package-$version", version, 1, "device", 10)
            val result = SyncPackageV3Codec.decodeAny(SyncPackageCodec.encode(old).toByteArray())
            assertTrue(result is DecodedSyncPackage.Legacy)
            result as DecodedSyncPackage.Legacy
            assertEquals(old, result.value)
            assertFalse(result.eventAncestryKnown)
        }
        assertTrue(SyncPackageV3Codec.decodeAny(SyncPackageV3Codec.encode(pkg()).toByteArray()) is DecodedSyncPackage.Events)
    }
}

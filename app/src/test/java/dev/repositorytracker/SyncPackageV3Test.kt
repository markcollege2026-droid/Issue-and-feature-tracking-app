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
        SYNC_FORMAT, 3, "pkg", "device", 10, 100, listOf(WireRepoRef(42, "team", "test", "")),
        events, external, heads, decisions)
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
        val p = pkg(listOf(one, left, right), heads = listOf(WireHead("logical-a", "left"), WireHead("logical-a", "right")))
        assertEquals(p, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(p)))
        val joined = pkg(listOf(one, left, right, resolved), heads = listOf(WireHead("logical-a", "resolved")))
        assertEquals(joined, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(joined)))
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
        rejects(pkg(listOf(one), listOf(boundary.copy(source = a.copy(repoId = 43)))).copy(
            repositories = listOf(WireRepoRef(42, "team", "test", ""), WireRepoRef(43, "other", "repo", ""))))
        rejects(pkg(listOf(event("one")), listOf(boundary)))
    }

    @Test fun scopesAndRecordTypesMustMatchParentsAndPayload() {
        val one = event("one")
        rejects(pkg(listOf(one.copy(source = a.copy(userId = 20)))))
        rejects(pkg(listOf(one.copy(source = a.copy(repoId = 43)))))
        rejects(pkg(listOf(one.copy(source = a.copy(recordType = "other")))))
        val remote = event("two", source = a.copy(repoId = 43))
        rejects(pkg(listOf(one.copy(operation = "edit", parents = listOf("two")), remote)).copy(
            repositories = listOf(WireRepoRef(42, "team", "test", ""), WireRepoRef(43, "other", "repo", ""))))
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
        rejects(pkg().copy(repositories = listOf(WireRepoRef(42, "team", "test", ""), WireRepoRef(42, "other", "repo", ""))))
        rejects(pkg().copy(repositories = listOf(WireRepoRef(42, "team", "test", ""), WireRepoRef(41, "a", "b", ""))))
        rejects(pkg().copy(repositories = listOf(WireRepoRef(0, "team", "test", ""))))
        rejects(pkg().copy(repositories = listOf(WireRepoRef(42, "x".repeat(SYNC_MAX_TEXT + 1), "test", ""))))
        rejects(pkg(heads = listOf(WireHead("wrong", "one"))))
        // Defect C: the legacy codec's decode entry now reads schema-3 files itself.
        assertNotNull(SyncPackageCodec.decode(encoded).eventGraph)
        // Defect A: repository metadata is mandatory on the wire — a document that omits a
        // field is malformed and is rejected by the real file decoder without any writes.
        val missingName = encoded.replaceFirst("\"name\":\"test\",", "")
        assertThrows(SyncRejectException::class.java) { SyncPackageCodec.decodeBytes(missingName.toByteArray()) }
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

    @Test fun ordinaryParentsMustKeepLogicalIdentityIncludingExternalBoundaries() {
        val one = event("one")
        for (op in listOf("edit", "delete", "restore")) {
            val child = event("child", logical = "different", op = op, parents = listOf("one"), deleted = op == "delete")
            val parent = if (op == "restore") one.copy(operation = "checkpoint", deleted = true, ancestryUnknown = true) else one
            rejects(pkg(listOf(parent, child)))
            rejects(pkg(listOf(child), listOf(WireExternalEvent("one", a, "logical-a"))))
        }
        val oneOther = event("other")
        val resolution = event("resolution", logical = "different", op = "resolve", parents = listOf("one", "other"))
        rejects(pkg(listOf(one, oneOther, resolution)))
        rejects(pkg(listOf(resolution), listOf(WireExternalEvent("one", a, "logical-a"), WireExternalEvent("other", a, "logical-a"))))
        val valid = event("child", op = "edit", parents = listOf("one"))
        assertEquals(pkg(listOf(one, valid)), SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(pkg(listOf(one, valid)))))
        val external = pkg(listOf(valid), listOf(WireExternalEvent("one", a, "logical-a")))
        assertEquals(external, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(external)))
    }

    @Test fun onlyTerminalIncludedEventsCanBeDeclaredHeads() {
        val one = event("one")
        val middle = event("middle", op = "edit", parents = listOf("one"))
        val end = event("end", op = "edit", parents = listOf("middle"))
        rejects(pkg(listOf(one, middle, end), heads = listOf(WireHead("logical-a", "one"))))
        rejects(pkg(listOf(one, middle, end), heads = listOf(WireHead("logical-a", "middle"))))
        SyncPackageV3Codec.validate(pkg(listOf(one, middle, end), heads = listOf(WireHead("logical-a", "end"))))
        // Head declarations may be incomplete; only listed heads are checked.
        SyncPackageV3Codec.validate(pkg(listOf(one, middle, end)))
    }

    @Test fun staleReviewedHeadsAreRejectedOnlyWhenDecisionKnewTheirDescendant() {
        val old = event("old", logical = "shared-old")
        val newer = event("newer", logical = "shared-old", op = "edit", parents = listOf("old"))
        val other = event("other", b, "shared-old", "edit", listOf("newer"))
        val join = event("join", a, "new-logical", "reconcile", listOf("old", "other"))
        val decision = WireReconciliation("join", "new-logical", listOf(WireReviewedHead(a, "old"), WireReviewedHead(b, "other")))
        rejects(pkg(listOf(old, newer, other, join), decisions = listOf(decision)))
        // A branch unknown to the decision is concurrent, not proof the decision lied.
        val independent = event("other", b, "logical-b")
        val concurrent = pkg(listOf(old, newer, independent, join), decisions = listOf(decision),
            heads = listOf(WireHead("shared-old", "newer"), WireHead("new-logical", "join")))
        assertEquals(concurrent, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(concurrent)))
        // Reviewed external ancestry cannot be guessed when the boundary is absent.
        val boundary = WireExternalEvent("old", a, "shared-old")
        val external = pkg(listOf(independent, join), listOf(boundary), decisions = listOf(decision))
        assertEquals(external, SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(external)))
    }

    @Test fun knownParentStateMustMatchOrdinaryOperationButBoundaryStateIsUnknown() {
        val live = event("live")
        val deleted = event("deleted", op = "delete", parents = listOf("live"), deleted = true)
        rejects(pkg(listOf(live, event("restore", op = "restore", parents = listOf("live")))))
        rejects(pkg(listOf(live, deleted, event("edit", op = "edit", parents = listOf("deleted")))))
        rejects(pkg(listOf(live, deleted, event("delete-again", op = "delete", parents = listOf("deleted"), deleted = true))))
        val restore = event("restore", op = "restore", parents = listOf("deleted"))
        SyncPackageV3Codec.validate(pkg(listOf(live, deleted, restore)))
        SyncPackageV3Codec.validate(pkg(listOf(restore), listOf(WireExternalEvent("deleted", a, "logical-a"))))
    }

    @Test fun reconciliationReviewTraversalHasAnExplicitBudget() {
        val events = mutableListOf<WireEvent>()
        var lastA = "a-0"; var lastB = "b-0"
        events += event(lastA)
        events += event(lastB, b, "logical-b")
        for (i in 1..1100) {
            val nextA = "a-$i"; val nextB = "b-$i"
            events += event(nextA, op = "edit", parents = listOf(lastA))
            events += event(nextB, b, "logical-b", "edit", listOf(lastB))
            lastA = nextA; lastB = nextB
        }
        val decisions = (0 until 500).map { i ->
            val id = "join-$i"; val logical = "joined-$i"
            events += event(id, a, logical, "reconcile", listOf(lastA, lastB))
            WireReconciliation(id, logical, listOf(WireReviewedHead(a, lastA), WireReviewedHead(b, lastB)))
        }
        val error = assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.validate(pkg(events, decisions = decisions)) }
        assertTrue(error.message!!.contains("too much reconciliation history"))
    }

    @Test fun malformedUnicodeCannotCollapseDistinctPayloadHashes() {
        val malformed = payload(a, "broken" + '\uD800')
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.payloadHash(malformed) }
        val malformedKey = JsonObject(payload(a) + ("key" + '\uDC00' to JsonPrimitive("value")))
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.payloadHash(malformedKey) }
        val valid = event("one", name = "Clock \uD83D\uDD52")
        assertEquals(pkg(listOf(valid)), SyncPackageV3Codec.decode(SyncPackageV3Codec.encode(pkg(listOf(valid)))))
        val encoded = SyncPackageV3Codec.encode(pkg()).replace("Timers", "\\uD800")
        rejectsText(encoded)
    }

    @Test fun escapedCredentialsCannotEvadeSchemaThreeHeuristic() {
        val token = "ghp_" + "x".repeat(25) // synthetic token-shaped text
        val sensitive = pkg(listOf(event("one", name = token)))
        val raw = syncJson.encodeToString(SyncPackageV3.serializer(), sensitive).replace("ghp_", "gh\\u0070_")
        val error = assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decode(raw) }
        assertTrue(error.message!!.contains("credentials"))
    }

    @Test fun legacySchemaOneAndTwoFilesAreRejectedByEveryDecoder() {
        // Owner policy 2026-12-23 (defect C): schema 3 is the only supported file format.
        for (version in listOf(1, 2)) {
            val old = SyncPackage(SYNC_FORMAT, "package-$version", version, 1, "device", 10)
            val bytes = SyncPackageCodec.encode(old).toByteArray()
            assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decodeAny(bytes) }
            assertThrows(SyncRejectException::class.java) { SyncPackageCodec.decodeBytes(bytes) }
            assertThrows(SyncRejectException::class.java) {
                SyncPackageCodec.decode(String(bytes, Charsets.UTF_8)) }
        }
        val oldPayload = CategoryPayload("cat", 10, 42, "Timers", "Add:timers", ADD, 1, 2)
        val payloadJson = categoryPayloadJson(oldPayload)
        val ancestor = syncContentHash("legacy-previous")
        val envelope = SyncEnvelope(2, "category", "cat", 10, 42, 2, 1, ancestor,
            syncContentHash(payloadJson), 3, "device", payload = payloadJsonOf("category", payloadJson),
            previousHash = ancestor, previousRevision = 1, ancestorHashes = listOf(ancestor))
        val oldPackage = SyncPackage(SYNC_FORMAT, "legacy-record", 2, 3, "device", 10,
            repositories = listOf(SyncRepoRef(42)), records = listOf(envelope))
        val bytes = SyncPackageCodec.encode(oldPackage).toByteArray()
        assertThrows(SyncRejectException::class.java) { SyncPackageV3Codec.decodeAny(bytes) }
        assertThrows(SyncRejectException::class.java) { SyncPackageCodec.decodeBytes(bytes) }
        // The schema-3 dispatch itself is unchanged.
        assertTrue(SyncPackageV3Codec.decodeAny(SyncPackageV3Codec.encode(pkg()).toByteArray())
            is DecodedSyncPackage.Events)
    }
}

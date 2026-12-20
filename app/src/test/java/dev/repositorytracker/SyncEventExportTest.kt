package dev.repositorytracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 capacity measurement (plan section F6, first step before any export wiring): encode
 * synthetic workspaces at realistic and illustration scale and record events, edges, bytes
 * and encode time against the codec limits (10,000 events, 50,000 edges, 16 MiB).
 *
 * The final assertions document the measured headroom; the deliberate beacon at the end of
 * the first measurement run made the exact numbers visible in the Actions annotations
 * before any export code was written (replaced by the green bounds in the wiring commit).
 */
class SyncEventExportTest {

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
            10, 5_000L, listOf(42), events, emptyList(), heads, emptyList())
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
        val report = listOf(moderate.report, illustration.report, fat.report, limits)
            .joinToString("\n")
        // Measurement beacon (F6: report before wiring). The green bounds that replace this
        // line after the numbers are captured assert the headroom directly.
        assertEquals(report, "capacity-report-read-from-annotations")
    }
}

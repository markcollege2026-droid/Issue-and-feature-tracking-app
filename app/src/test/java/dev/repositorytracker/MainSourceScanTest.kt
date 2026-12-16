package dev.repositorytracker

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MP10 (plan section 9): canonical DAO write names may appear as call sites only in
 * allowlisted files, and every allowlist entry carries a written reason. This is the
 * review-time guard that keeps bypass from returning after the Stage 3 wiring.
 *
 * The pattern requires a leading dot, so DAO interface declarations in Models.kt and
 * SyncModels.kt (e.g. `fun saveCategory(...)`) are not call sites and never match.
 */
class MainSourceScanTest {

    /** Call sites are allowed only where the reason explains why the coordinator still owns them. */
    private val allowlist = mapOf(
        "TrackerStore.kt" to (
            "Every mutation entry point runs inside SyncEventRecorder.local: createCategory, rename, " +
            "merge, reorderCategories, reorderFeatures, save, bulk, delete, mark, saveBug, archiveBug, " +
            "the publish guard/rejection/acknowledgement, resetUnconfirmedPublish and refreshIssues. " +
            "sample() stays on a raw transaction but writes only user -1, which the journal trigger " +
            "condition (userId > 0 AND repoId > 0) excludes."),
        "DeviceSync.kt" to (
            "Import, conflict-resolution, tombstone and deleteRecordLocked paths run inside " +
            "eventRecorder.legacy(...) or eventRecorder.local(...); SyncRecorder's touch/tombstone " +
            "helpers are only invoked from within those coordinator transactions."),
    )

    private val canonicalWrites = listOf(
        "saveCategory", "deleteCategory", "orderCategory", "moveCategory",
        "saveFeatures", "deleteFeatures", "orderFeature", "unlinkFeature", "unlinkBug",
        "saveBug", "archiveBug", "attachIssue", "setPublishState", "saveTombstone",
    )

    @Test fun canonicalDaoWritesAppearOnlyInAllowlistedFiles() {
        val roots = listOf(
            File("src/main/java/dev/repositorytracker"),
            File("app/src/main/java/dev/repositorytracker"),
        )
        val dir = roots.firstOrNull { it.isDirectory }
            ?: error("main source directory not found from ${File(".").absolutePath}")
        val files = dir.listFiles()!!.filter { it.isFile && it.extension == "kt" }
        assertTrue("expected main sources in $dir", files.isNotEmpty())

        val offenders = files
            .filter { file -> file.name !in allowlist && canonicalWrites.any { name ->
                Regex("""\.$name\(""").containsMatchIn(file.readText())
            } }
            .map { it.name }
            .sorted()
        assertTrue(
            "canonical DAO writes outside the allowlist (route them through the coordinator or " +
            "add the file with a written reason): $offenders",
            offenders.isEmpty(),
        )

        // Every allowlist entry exists, matches real call sites, and states a written reason.
        allowlist.forEach { (name, reason) ->
            val file = files.singleOrNull { it.name == name }
            assertTrue("allowlisted $name must exist in $dir", file != null)
            assertTrue("allowlist entry $name needs a written reason", reason.length > 80)
            val matches = canonicalWrites.count { Regex("""\.$it\(""").containsMatchIn(file!!.readText()) }
            assertTrue("allowlist entry $name should cover actual call sites", matches > 0)
        }
    }
}

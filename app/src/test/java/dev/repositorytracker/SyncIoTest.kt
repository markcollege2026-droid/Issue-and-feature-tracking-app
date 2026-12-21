package dev.repositorytracker

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SyncIoTest {
    @Test fun acceptsExactLimitAndRejectsTrailingByte() {
        val input = ByteArray(8192) { 42 }
        assertArrayEquals(input, readLimited(ByteArrayInputStream(input), input.size))
        assertThrows(SyncRejectException::class.java) {
            readLimited(ByteArrayInputStream(input + byteArrayOf(1)), input.size)
        }
    }

    @Test fun conflictDifferencesIncludeNotesNotJustTitles() {
        val differences = conflictDifferences(
            """{"title":"Same","notes":"local note"}""",
            """{"title":"Same","notes":"remote note"}"""
        )
        org.junit.Assert.assertEquals(1, differences.size)
        org.junit.Assert.assertTrue(differences.single().contains("local note"))
        org.junit.Assert.assertTrue(differences.single().contains("remote note"))
    }

    @Test fun rejectsOversizedValidLookingPrefixRatherThanTruncating() {
        val prefix = "{}".toByteArray()
        assertThrows(SyncRejectException::class.java) {
            readLimited(ByteArrayInputStream(prefix + "junk".toByteArray()), prefix.size)
        }
    }
}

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

    @Test fun rejectsOversizedValidLookingPrefixRatherThanTruncating() {
        val prefix = "{}".toByteArray()
        assertThrows(SyncRejectException::class.java) {
            readLimited(ByteArrayInputStream(prefix + "junk".toByteArray()), prefix.size)
        }
    }
}

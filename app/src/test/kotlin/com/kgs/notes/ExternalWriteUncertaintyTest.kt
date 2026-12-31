package com.kgs.notes

import android.content.Intent
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalWriteUncertaintyTest {
    private val original = "Original text".toByteArray()
    private val attempt = "Edited text that was being written".toByteArray()

    @Test
    fun onlyContentsOurOwnInterruptedWriteCanLeaveAreAccepted() {
        assertTrue(providerHoldsOwnContents(original, original, emptyList()))
        // Truncate-then-throw and partial writes leave a prefix of the attempted bytes.
        assertTrue(providerHoldsOwnContents(ByteArray(0), original, listOf(attempt)))
        assertTrue(providerHoldsOwnContents(attempt.copyOf(9), original, listOf(attempt)))
        assertTrue(providerHoldsOwnContents(attempt, original, listOf(attempt)))
        // Without a recorded interruption an emptied file is someone else's change.
        assertFalse(providerHoldsOwnContents(ByteArray(0), original, emptyList()))
        // Another app's edit is never overwritten.
        assertFalse(providerHoldsOwnContents("Changed elsewhere".toByteArray(), original, listOf(attempt)))
    }

    @Test
    fun recentsHistoryFlagRejectsExternalFileIntents() {
        assertTrue(isExternalFileIntentAllowed(Intent.ACTION_VIEW, "content", 0))
        assertTrue(isExternalFileIntentAllowed(Intent.ACTION_EDIT, "content", Intent.FLAG_GRANT_READ_URI_PERMISSION))
        assertFalse(isExternalFileIntentAllowed(Intent.ACTION_VIEW, "content", Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertFalse(
            isExternalFileIntentAllowed(
                Intent.ACTION_EDIT,
                "content",
                Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY or Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ),
        )
        assertFalse(isExternalFileIntentAllowed(Intent.ACTION_VIEW, "file", 0))
        assertFalse(isExternalFileIntentAllowed(Intent.ACTION_MAIN, "content", 0))
    }

    @Test
    fun externalTextFormatPreservesLineEndingsAndHandlesLfFastPath() {
        val lfBytes = "Line 1\nLine 2\nLine 3".toByteArray(Charsets.UTF_8)
        val (lfText, lfFormat) = ExternalTextFormat.decode(lfBytes)
        assertEquals("Line 1\nLine 2\nLine 3", lfText)
        assertEquals("\n", lfFormat.lineEnding)
        assertArrayEquals(lfBytes, lfFormat.encode(lfText))

        val crlfBomBytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) +
            "One\r\nTwo\r\n".toByteArray(Charsets.UTF_8)
        val (crlfText, crlfFormat) = ExternalTextFormat.decode(crlfBomBytes)
        assertEquals("One\nTwo\n", crlfText)
        assertEquals("\r\n", crlfFormat.lineEnding)
        assertArrayEquals(crlfBomBytes, crlfFormat.encode(crlfText))

        val crUtf16Le = byteArrayOf(0xff.toByte(), 0xfe.toByte()) +
            "Alpha\rBeta\r".toByteArray(Charsets.UTF_16LE)
        val (crText, crFormat) = ExternalTextFormat.decode(crUtf16Le)
        assertEquals("Alpha\nBeta\n", crText)
        assertEquals("\r", crFormat.lineEnding)
        assertArrayEquals(crUtf16Le, crFormat.encode(crText))

        val utf16Be = byteArrayOf(0xfe.toByte(), 0xff.toByte()) +
            "First\nSecond".toByteArray(Charsets.UTF_16BE)
        val (beText, beFormat) = ExternalTextFormat.decode(utf16Be)
        assertEquals("First\nSecond", beText)
        assertEquals("\n", beFormat.lineEnding)
        assertArrayEquals(utf16Be, beFormat.encode(beText))
    }

    @Test
    fun streamMatchesBytesComparesMultiChunkStreamsAccurately() {
        val payload = ByteArray(25_000) { (it * 31 + 7).toByte() }
        assertTrue(streamMatchesBytes(ByteArrayInputStream(payload), payload))
        assertTrue(streamMatchesBytes(ChunkedInputStream(payload, chunkSize = 13), payload))

        val mutatedStart = payload.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertFalse(streamMatchesBytes(ByteArrayInputStream(mutatedStart), payload))

        val mutatedBoundary = payload.copyOf().apply { this[8192] = (this[8192].toInt() xor 1).toByte() }
        assertFalse(streamMatchesBytes(ByteArrayInputStream(mutatedBoundary), payload))

        val mutatedEnd = payload.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertFalse(streamMatchesBytes(ByteArrayInputStream(mutatedEnd), payload))

        assertFalse(streamMatchesBytes(ByteArrayInputStream(payload.copyOf(payload.size - 1)), payload))
        assertFalse(streamMatchesBytes(ByteArrayInputStream(payload + byteArrayOf(0)), payload))
        assertTrue(streamMatchesBytes(ByteArrayInputStream(ByteArray(0)), ByteArray(0)))
        assertFalse(streamMatchesBytes(ByteArrayInputStream(ByteArray(0)), byteArrayOf(1)))
        assertFalse(streamMatchesBytes(ByteArrayInputStream(byteArrayOf(1)), ByteArray(0)))
    }

    private class ChunkedInputStream(private val data: ByteArray, private val chunkSize: Int) : InputStream() {
        private var offset = 0
        override fun read(): Int = if (offset < data.size) data[offset++].toInt() and 0xff else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= data.size) return -1
            val count = minOf(len, chunkSize, data.size - offset)
            data.copyInto(b, off, offset, offset + count)
            offset += count
            return count
        }
    }
}

package app.pocketdsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class McpFramesTest {
    @Test fun eventsAreBoundedAndOnlyCompleteFramesAdvanceTheCursor() {
        val stream = McpFrames()
        val got = mutableListOf<String>()
        stream.events(("\uFEFF:ignore\r\nid: first\rretry: 3\rdata:\r\rid: next\n" +
            "data: one\r\ndata: two\r\n\r\nid: interrupted\ndata: partial").reader(), {}) { got.add(it) }
        assertEquals(listOf("one\ntwo"), got)
        assertEquals("next", stream.lastId)
        assertEquals(250L, stream.retryMs)
        stream.events("retry: 999999\nid: foo\u0000bar\n\n".reader(), {}) { got.add(it) }
        assertEquals(30_000L, stream.retryMs)
        assertEquals("next", stream.lastId)
        stream.events("id:\n\n".reader(), {}) { got.add(it) }
        assertNull(stream.lastId)
    }

    @Test fun oversizedFramesAndCancellationStopTheReader() {
        val huge = "a".repeat(McpFrames.LIMIT + 1)
        assertThrows(IllegalStateException::class.java) { McpFrames().lines(huge.reader(), {}) {} }
        assertThrows(IllegalStateException::class.java) { McpFrames.json(huge.reader()) {} }
        val row = "data: " + huge.take(2048) + "\n"
        assertThrows(IllegalStateException::class.java) { McpFrames().events(row.repeat(512).reader(), {}) { true } }
        var checked = 0
        assertThrows(InterruptedException::class.java) {
            McpFrames().events(huge.reader(), { if (++checked == 2) throw InterruptedException() }) { true }
        }
    }

    @Test fun stdioPreservesEscapesAndFinalLine() {
        val got = mutableListOf<String>()
        McpFrames().lines("\uFEFFone\\n\r\n\r\ntwo\rthree".reader(), {}) { got.add(it) }
        assertEquals(listOf("one\\n", "two", "three"), got)
    }
}

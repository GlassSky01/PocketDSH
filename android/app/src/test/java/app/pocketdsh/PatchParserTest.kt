package app.pocketdsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PatchParserTest {
    private fun parse(body: String) = parsePatch("*** Begin Patch\n$body\n*** End Patch")
    private fun update(text: String, body: String) =
        updateText(text, "target", parse("*** Update File: target\n$body").single().hunks)

    @Test fun originalLinesAndLiteralContent() {
        val plan = parsePatch("\n\n<<'EOF'\r\n*** Begin Patch\r\n *** Add File: new.txt \r\n+text  \r\n+\r\n" +
            "*** Update File: old.txt\r\n*** Move to: moved.txt\r\n@@ title\r\n-x\r\n+y\r\n*** End Patch\r\nEOF\n")
        assertEquals(listOf(5, 8), plan.map { it.line })
        assertEquals("text  \n\n", plan.first().content.toString())
        assertEquals("moved.txt", plan.last().move)
        assertEquals(10, plan.last().hunks.single().line)
        assertEquals("title\ny\n", updateText("title\nx", "old.txt", plan.last().hunks))
        assertEquals(0, parsePatch("*** Begin Patch\n*** End Patch").size)
        assertEquals("*** End Patch\nok\n", update("*** End Patch\nold", " *** End Patch\n-old\n+ok"))
    }

    @Test fun syntaxIsRejectedWithOriginalLocations() {
        val invalid = mapOf(
            "*** Environment ID: desktop" to 2, "*** Add File: a\nwrong" to 3,
            "*** Delete File: file\n+extra" to 3, "*** Update File: a\n*** Move to: b" to 2,
            "*** Update File: a\n@@\n@@ name\n-old" to 4,
            "*** Update File: a\n@@\n*** End of File" to 4,
            "*** Update File: a\n-old\n*** End of File\n+extra" to 5,
            "*** Update File: a\nmissing prefix" to 3,
            "*** End Patch\n*** Delete File: file" to 3
        )
        for ((body, line) in invalid) {
            val syntax = assertThrows(PatchSyntax::class.java) { parse(body) }
            assertEquals(body, line, syntax.line)
            assertTrue(syntax.message!!.startsWith("Invalid patch at line $line: "))
        }
        assertEquals(3, assertThrows(PatchSyntax::class.java) {
            parsePatch("\n\nwrong\n*** End Patch")
        }.line)
    }

    @Test fun relaxedMatchingAndRepeatedAnchors() {
        assertEquals("start\nnext\nsame\nlast\n",
            update("start\nsame\nsame\nsame", "@@ start\n-same\n+next\n@@\n-same\n+last\n*** End of File"))
        assertEquals("  x\ny\n", update("  x\nx  \n", "-x\n+y"))
        assertEquals("“title”\nok\n", update("“title”\na—b\u00a0c", "@@ \"title\"\n-a-b c\n+ok"))
        assertEquals("a\nb\nc\n", update("a\n\n", "@@\n+b\n@@\n+c"))
        assertEquals("a\nc\n", update("a\nb", "@@\n-b\n+c\n "))
        assertEquals("", update("a", "-a"))
        val failure = assertThrows(PatchMismatch::class.java) { update("a", "@@ head\n-a\n+b") }
        assertEquals(3, failure.hunkLine)
        assertEquals("context", failure.stage)
        val emoji = "📂".repeat(80)
        val old = assertThrows(PatchMismatch::class.java) { update("a", "@@\n-$emoji!\n+b") }
        assertEquals("oldLines", old.stage)
        assertTrue(old.message!!.endsWith("$emoji…"))
    }

    @Test fun repeatedLineSearchDoesNotRescanEveryPrefix() {
        val before = "same\n".repeat(60_000) + "stop\n"
        val patch = "-same\n".repeat(5_000) + "-stop\n+done"
        assertEquals("same\n".repeat(55_000) + "done\n", update(before, patch))
    }
}

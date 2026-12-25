package cx.snag.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTests {
    @Test
    fun numberedLists() {
        assertEquals(listOf(MdBlock.Numbered(1, "One"), MdBlock.Numbered(2, "Two")), MdBlock.parse("1. One\n2. Two"))
    }

    // An in-app message or chat reply starting with a long number crashed the host app (Int overflow).
    @Test
    fun longNumbersAreParagraphsNotCrashes() {
        assertEquals(listOf(MdBlock.Paragraph("18005551234. Call us")), MdBlock.parse("18005551234. Call us"))
        assertEquals(listOf(MdBlock.Paragraph("99999999999999999999. x")), MdBlock.parse("99999999999999999999. x"))
        assertEquals(listOf(MdBlock.Numbered(999999999, "max")), MdBlock.parse("999999999. max"))
    }
}

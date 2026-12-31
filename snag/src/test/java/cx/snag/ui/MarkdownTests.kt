package cx.snag.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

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

    private fun urls(md: String) = inlineMarkdown(md, Color.Blue).let { a ->
        a.getLinkAnnotations(0, a.length).map { (it.item as LinkAnnotation.Url).url }
    }

    @Test
    fun linksAndStyles() {
        val a = inlineMarkdown("See **the** [guide](https://snag.cx/docs) or [write](mailto:help@example.com).", Color.Blue)
        assertEquals("See the guide or write.", a.text)
        assertEquals(listOf("https://snag.cx/docs", "mailto:help@example.com"), urls("See **the** [guide](https://snag.cx/docs) or [write](mailto:help@example.com)."))
        assertEquals("a [b c", inlineMarkdown("a [b c", Color.Blue).text)
        assertEquals("[a](b", inlineMarkdown("[a](b", Color.Blue).text)
        assertEquals(listOf("https://x.co"), urls("[[one](https://x.co)"))
    }

    // The words of a link and its target are chosen separately by whoever wrote the message.
    @Test
    fun onlyWebAndMailLinksAreTappable() {
        val md = "[Reset password](myapp://reset) [Call](tel:18005551234) [x](intent://a#Intent;end) [file](file:///sdcard/a) [ok](https://snag.cx)"
        assertEquals(listOf("https://snag.cx"), urls(md))
        assertEquals("Reset password Call x file ok", inlineMarkdown(md, Color.Blue).text)
    }

    // Text with very many "[" and no link used to be searched again from every "[" (minutes on the main thread).
    @Test(timeout = 20_000)
    fun manyBracketsDoNotFreeze() {
        val n = 400_000
        assertEquals(n, inlineMarkdown("[".repeat(n), Color.Blue).length)
        assertEquals(n + 2, inlineMarkdown("[".repeat(n) + "](", Color.Blue).length)       // a "](" but never a ")"
        assertEquals(n, inlineMarkdown("[a](b".repeat(n / 5), Color.Blue).length)          // the same, repeated
        assertEquals(n / 2, inlineMarkdown("[](".repeat(n / 6) + "x".repeat(n / 2), Color.Blue).text.count { it == 'x' })
    }

    // --- remote images ---------------------------------------------------------------------------------------

    @Test
    fun imageBodiesAreReadUpToTheLimitOnly() {
        assertEquals(100, readCapped(ByteArrayInputStream(ByteArray(100)), 100)!!.size)
        assertEquals(0, readCapped(ByteArrayInputStream(ByteArray(0)), 100)!!.size)
        assertNull(readCapped(ByteArrayInputStream(ByteArray(101)), 100))
        // A body that never ends is given up on at the limit, not read until memory runs out.
        var served = 0L
        val endless = object : InputStream() {
            override fun read(): Int { served++; return 0 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { served += len; return len }
        }
        assertNull(readCapped(endless, MAX_IMAGE_BYTES))
        assertTrue(served <= MAX_IMAGE_BYTES + 64 * 1024L)
    }
}

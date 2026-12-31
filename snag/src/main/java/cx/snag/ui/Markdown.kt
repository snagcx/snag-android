package cx.snag.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/** Block-level Markdown: headings, bullet and numbered lists, paragraphs. */
internal sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Bullet(val text: String) : MdBlock()
    data class Numbered(val n: Int, val text: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()

    companion object {
        // At most 9 digits, so toInt() can't overflow: "18005551234. Call us" is a paragraph, not a crash.
        private val numbered = Regex("""^(\d{1,9})\.\s+(.*)$""")

        fun parse(md: String): List<MdBlock> {
            val out = mutableListOf<MdBlock>()
            val para = mutableListOf<String>()
            fun flush() { if (para.isNotEmpty()) { out += Paragraph(para.joinToString(" ")); para.clear() } }
            for (raw in md.lines()) {
                val line = raw.trim()
                when {
                    line.isEmpty() -> flush()
                    line.startsWith("#") -> {
                        flush()
                        out += Heading(line.takeWhile { it == '#' }.length, line.dropWhile { it == '#' }.trim())
                    }
                    line.startsWith("- ") || line.startsWith("* ") || line.startsWith("+ ") -> { flush(); out += Bullet(line.drop(2).trim()) }
                    numbered.matches(line) -> {
                        flush()
                        val m = numbered.find(line)!!
                        out += Numbered(m.groupValues[1].toInt(), m.groupValues[2].trim())
                    }
                    else -> para += line
                }
            }
            flush()
            return out
        }
    }
}

/** Inline Markdown: **bold**, *italic*, `code`, [links](url). */
internal fun inlineMarkdown(s: String, linkColor: Color): AnnotatedString = buildAnnotatedString { appendInline(s, linkColor) }

/**
 * Finds where a `[text](url)` closes, remembering what it found: without that, text with many `[` and no link
 * (or no closing bracket) is searched again from every `[`, which freezes the screen on a long message.
 */
private class LinkScan(private val s: String) {
    private var mid = 0   // the first "](" at or after the last position asked for; -1 = none left
    private var close = 0 // the same for ')'

    fun midAfter(i: Int): Int {
        if (mid != -1 && mid <= i) mid = s.indexOf("](", i + 1)
        return mid
    }

    fun closeFrom(i: Int): Int {
        if (close != -1 && close < i) close = s.indexOf(')', i)
        return close
    }
}

private fun AnnotatedString.Builder.appendInline(s: String, link: Color) {
    var i = 0
    val links = LinkScan(s)
    while (i < s.length) {
        val next = inlineAt(s, i, link, links)
        if (next > i) { i = next; continue }
        append(s[i]); i++
    }
}

/** Renders the span starting at [i] if there is one; returns the index after it, or [i] if plain text. */
private fun AnnotatedString.Builder.inlineAt(s: String, i: Int, link: Color, links: LinkScan): Int {
    val c = s[i]
    if ((c == '*' || c == '_') && s.startsWith("$c$c", i)) {
        val end = s.indexOf("$c$c", i + 2)
        if (end > i + 2) {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { appendInline(s.substring(i + 2, end), link) }
            return end + 2
        }
    }
    if (c == '*' || (c == '_' && (i == 0 || !s[i - 1].isLetterOrDigit()))) {
        val end = s.indexOf(c, i + 1)
        if (end > i + 1 && !s[i + 1].isWhitespace()) {
            withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(s.substring(i + 1, end), link) }
            return end + 1
        }
    }
    if (c == '`') {
        val end = s.indexOf('`', i + 1)
        if (end > i + 1) {
            withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(s.substring(i + 1, end)) }
            return end + 1
        }
    }
    if (c == '[') {
        val mid = links.midAfter(i)
        val end = if (mid > 0) links.closeFrom(mid + 2) else -1
        if (mid > i && end > mid) {
            val url = s.substring(mid + 2, end).trim()
            // Only web and mail links become tappable; with any other target the words are shown as plain text.
            if (cx.snag.internal.NotificationLinks.isContentLink(url)) {
                withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline)))) {
                    appendInline(s.substring(i + 1, mid), link)
                }
            } else appendInline(s.substring(i + 1, mid), link)
            return end + 1
        }
    }
    return i
}

@Composable
internal fun MarkdownText(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, linkColor: Color = MaterialTheme.colorScheme.primary) {
    val annotated = remember(text, linkColor) { inlineMarkdown(text, linkColor) }
    Text(annotated, modifier, color = color, style = LocalTextStyle.current)
}

@Composable
internal fun MarkdownBody(markdown: String, modifier: Modifier = Modifier) {
    val blocks = remember(markdown) { MdBlock.parse(markdown) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val body = MaterialTheme.typography.bodyLarge
        blocks.forEach { b ->
            when (b) {
                is MdBlock.Heading -> Text(
                    inlineMarkdown(b.text, MaterialTheme.colorScheme.primary),
                    Modifier.padding(top = 4.dp),
                    style = if (b.level <= 1) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                is MdBlock.Bullet -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("•", style = body)
                    Text(inlineMarkdown(b.text, MaterialTheme.colorScheme.primary), style = body)
                }
                is MdBlock.Numbered -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${b.n}.", style = body)
                    Text(inlineMarkdown(b.text, MaterialTheme.colorScheme.primary), style = body)
                }
                is MdBlock.Paragraph -> Text(inlineMarkdown(b.text, MaterialTheme.colorScheme.primary), style = body)
            }
        }
    }
}

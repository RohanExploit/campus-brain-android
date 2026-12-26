package com.campusbrain.app.data

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/**
 * Plain text out of a .docx, with no new Gradle dependency.
 *
 * A .docx is a zip; the body is one entry, `word/document.xml`. Both halves of
 * that are in the JDK and in Android already -- `java.util.zip.ZipInputStream`
 * and `javax.xml.parsers` -- so reading one costs nothing at build time. That
 * matters here: the brief's other candidate, PDF, needs PdfBox and about 16MB
 * of APK, which is a decision for Rohan and not for this file.
 *
 * SAX rather than XmlPullParser, which was the suggestion. XmlPullParser on
 * Android comes from `android.util.Xml`, which is a stub in a plain JVM unit
 * test and would have forced this class onto Robolectric or onto the device.
 * `javax.xml.parsers` is present in both runtimes, so the extractor is tested
 * on the JVM in milliseconds against a zip built in the test itself. Same
 * output, no framework.
 *
 * What comes out is deliberately markdown-shaped -- `#` for headings, `|` for
 * table cells -- because everything downstream already understands that shape.
 * [TextChunker] reads headings to set a chunk's section, and
 * `AnswerCheck.parseBands` reads pipe rows to answer "can I ... with 60%"
 * against a table. A user's own attendance rules become answerable the same
 * way the college's are, without a second parser.
 */
object DocxText {

    /** The entry that matters. Headers and footers are skipped: they are page
     * furniture, and indexing them puts a running header into every chunk of
     * the document. */
    private const val BODY = "word/document.xml"

    /** Footnotes and endnotes are not furniture: the exception to a rule is
     * often only stated there. Read after the body, under their own heading. */
    private val NOTES = setOf("word/footnotes.xml", "word/endnotes.xml")

    /**
     * An 8MB zip can unpack to gigabytes. Counted over the whole archive,
     * because reaching the body means unpacking whatever sits before it.
     */
    private const val MAX_UNPACKED_BYTES = 256L * 1024 * 1024

    /** Far past what the section limit would accept, and small in memory. */
    private const val MAX_TEXT_CHARS = 4 * 1024 * 1024

    class NotADocxException(message: String) : Exception(message)

    class TooLargeException : Exception("The document unpacks to more than can be indexed.")

    /**
     * Reads [input] to the end. Throws [NotADocxException] when the stream is
     * not a zip or carries no document body -- the caller turns that into an
     * `Unsupported` result rather than a crash.
     */
    fun extract(input: InputStream): String {
        var body: String? = null
        val notes = StringBuilder()
        ZipInputStream(input).use { zip ->
            val counted = Counted(zip)
            try {
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.name == BODY && body == null) body = parse(counted)
                    else if (entry.name in NOTES) notes.append(parse(counted)).append("\n\n")
                    counted.drain()
                }
            } catch (e: Exception) {
                // A damaged picture after the body costs the picture, not the text.
                if (body == null) throw e
            }
        }
        val text = body ?: throw NotADocxException(
            "No $BODY inside the file, so it is not a Word document."
        )
        return if (notes.isBlank()) text else "$text\n\n# Notes\n\n${notes.trim()}"
    }

    /** One zip entry at a time, never closed by the parser, with a running total. */
    private class Counted(private val zip: InputStream) : InputStream() {
        private var total = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = zip.read(b, off, len)
            if (n > 0) total += n
            if (total > MAX_UNPACKED_BYTES) throw TooLargeException()
            return n
        }

        fun drain() {
            val skip = ByteArray(1 shl 16)
            while (read(skip, 0, skip.size) >= 0) Unit
        }
    }

    private fun parse(xml: InputStream): String {
        val handler = BodyHandler()
        // Namespace processing off on purpose: the qualified names are
        // "w:p", "w:t" and so on, and [local] strips the prefix. Turning
        // namespaces on would mean carrying the wordprocessingml URI around
        // for no gain, and would break on the handful of generators that emit
        // the body with a different prefix.
        val factory = SAXParserFactory.newInstance()
        factory.isNamespaceAware = false
        // These two are the reason a hostile .docx cannot make the parser
        // fetch a URL or expand a billion-laughs entity. A user-supplied file
        // is untrusted input even when the user supplied it to themselves.
        // A parser that refuses the features still meets resolveEntity and the
        // text limit in BodyHandler.
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        try {
            factory.newSAXParser().parse(xml, handler)
        } catch (e: SAXException) {
            // The parser wraps what the handler throws, and the caller has a
            // different sentence for a file that is too large.
            throw e.exception as? TooLargeException ?: e
        }
        return handler.finish()
    }

    private fun local(qName: String): String = qName.substringAfter(':')

    private class BodyHandler : DefaultHandler() {
        private val doc = StringBuilder()
        private val para = StringBuilder()

        /** Heading level from w:pStyle, 0 for body text. */
        private var headingLevel = 0
        private var listItem = false

        /** 1 inside a table, 2 inside a table in one of its cells, and so on. */
        private var tableDepth = 0
        private val row = ArrayList<String>()
        private var headerRow = false

        /** Above 0 inside markup whose text is not part of the document. */
        private var skipping = 0
        private var inText = false

        /** The paragraph around a text box, put aside while the box is read. */
        private val outer = ArrayList<Triple<String, Int, Boolean>>()

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
            InputSource(StringReader(""))

        override fun startElement(uri: String?, localName: String?, qName: String, attrs: Attributes?) {
            val name = local(qName)
            if (name in SKIPPED) skipping++
            if (skipping > 0) return
            when (name) {
                "t" -> inText = true
                "tbl" -> tableDepth++
                "tr" -> if (tableDepth == 1) { row.clear(); headerRow = false }
                "tblHeader" -> if (tableDepth == 1) headerRow = true
                "tab" -> para.append(' ')
                "br", "cr" -> para.append(' ')
                "noBreakHyphen" -> para.append('-')
                "numPr" -> listItem = true
                "txbxContent" -> {
                    outer += Triple(para.toString(), headingLevel, listItem)
                    startParagraph()
                }
                "pStyle" -> {
                    val style = attrs?.let { a ->
                        (0 until a.length).firstOrNull { local(a.getQName(it)) == "val" }?.let(a::getValue)
                    } ?: return
                    headingLevel = headingLevelOf(style)
                    if (LIST_STYLE.containsMatchIn(style)) listItem = true
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            // Every character node inside a run's w:t lands here. Word splits a
            // single sentence across many w:t runs whenever formatting
            // changes, so text is accumulated and only broken at paragraph
            // level -- breaking per run would shatter sentences and defeat
            // the chunker's "never split mid-sentence" guarantee.
            //
            // Only w:t: a field's code, tracked deletions and a drawing's
            // coordinates are character data too, and none of it is on the page.
            if (!inText || skipping > 0) return
            para.append(ch, start, length)
            if (doc.length + para.length > MAX_TEXT_CHARS) throw TooLargeException()
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            val name = local(qName)
            if (name in SKIPPED) { skipping--; return }
            if (skipping > 0) return
            when (name) {
                "t" -> inText = false
                "p" -> endParagraph()
                "tc" -> if (tableDepth == 1) { row += para.toString().trim(); startParagraph() }
                    else endNested(", ")
                "tr" -> if (tableDepth == 1) endRow() else endNested("; ")
                "tbl" -> { tableDepth--; if (tableDepth == 0) doc.append('\n') }
                "txbxContent" -> outer.removeAt(outer.size - 1).let { (text, level, list) ->
                    if (tableDepth > 0) para.insert(0, text)
                    else { para.setLength(0); para.append(text) }
                    headingLevel = level
                    listItem = list
                }
            }
        }

        private fun startParagraph() {
            para.setLength(0)
            headingLevel = 0
            listItem = false
        }

        /**
         * A table inside a cell stays in that cell. Committing its rows on
         * their own used to throw away the cells of the outer row already read.
         */
        private fun endNested(separator: String) {
            while (para.isNotEmpty() && para.last() in " ,") para.setLength(para.length - 1)
            if (para.isNotEmpty()) para.append(separator)
        }

        /**
         * A w:p inside a table cell must not terminate the cell -- a cell can
         * hold several paragraphs, and the cell's own end tag is what commits
         * it. Outside a table, the paragraph is the unit.
         */
        private fun endParagraph() {
            if (tableDepth > 0) {
                if (para.isNotEmpty() && para.last() != ' ') para.append(' ')
                return
            }
            val text = para.toString().trim()
            val level = headingLevel
            val item = listItem
            startParagraph()
            if (text.isEmpty()) return
            if (level > 0) doc.append("\n").append("#".repeat(level)).append(' ').append(text).append("\n\n")
            // Word draws the bullet, so it is not in the text. Without one,
            // nothing downstream can tell that these lines are a list.
            else if (item) doc.append("- ").append(text).append('\n')
            else doc.append(if (doc.endsWith("\n\n") || doc.isEmpty()) "" else "\n").append(text).append("\n\n")
        }

        private fun endRow() {
            if (row.all { it.isEmpty() }) return
            // A row of one cell is a boxed paragraph or a caption, not a row.
            if (row.size == 1) {
                doc.append('\n').append(row[0]).append("\n\n")
                return
            }
            // Markdown pipe row, so the same table parsing that reads the
            // college's attendance tiers reads a user's too.
            doc.append(TextChunker.pipeRow(row)).append('\n')
            if (headerRow) doc.append(TextChunker.pipeRow(row.map { "---" })).append('\n')
            row.clear()
        }

        private fun headingLevelOf(style: String): Int {
            val s = style.lowercase().replace("-", "").replace(" ", "")
            if (s == "title") return 1
            if (s == "subtitle") return 2
            if (!s.startsWith("heading")) return 0
            return s.removePrefix("heading").toIntOrNull()?.coerceIn(1, 6) ?: 0
        }

        fun finish(): String {
            endParagraph()
            // Word emits non-breaking spaces and soft hyphens freely; they read
            // as ordinary characters on screen but break substring matching in
            // both retrieval arms, so they are folded here rather than being
            // discovered later as a mysterious retrieval miss.
            return foldInvisible(doc.toString())
                .replace(Regex("[ \\t]+"), " ")
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
        }
    }

    /** Shared with plain text, which carries the same characters after a paste. */
    internal fun foldInvisible(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) when (c) {
            // Escaped rather than written literally: a bare U+00A0 in source is
            // indistinguishable from a space in every diff and code review this
            // file will ever get.
            '\u00A0', '\u2007', '\u202F' -> out.append(' ')        // non-breaking spaces
            '\u2011' -> out.append('-')                            // non-breaking hyphen
            '\u00AD', '\u200B', '\u2060', '\uFEFF' -> Unit         // soft hyphen, zero width
            else -> out.append(c)
        }
        return out.toString()
    }

    /** Text moved elsewhere, deleted, or repeated for older versions of Word. */
    private val SKIPPED = setOf("moveFrom", "del", "Fallback")
    private val LIST_STYLE = Regex("^List(?:Bullet|Number)", RegexOption.IGNORE_CASE)
}

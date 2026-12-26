package com.campusbrain.app

import com.campusbrain.app.answer.AnswerComposer
import com.campusbrain.app.data.DocxText
import com.campusbrain.app.data.FileText
import com.campusbrain.app.data.RetrievedChunk
import com.campusbrain.app.data.TextChunker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Files as people have them, not as they should be.
 *
 * Each case failed on 26 December 2026, when 98 invented files were imported
 * into the real stack: the text came out garbled, went missing, was stored but
 * could not be asked about, or took minutes. All text here is invented.
 */
class ImportStressTest {

    private val fact = "The Zorvane Club meets every Tuesday at 6 pm in Room 214."

    private fun ask(question: String, text: String): AnswerComposer.Composed {
        val chunks = TextChunker.chunk(text).mapIndexed { i, c ->
            RetrievedChunk(i + 1L, "stock.csv", c.section, c.content, 0.0)
        }
        return AnswerComposer.compose(question, chunks)
    }

    // --- bytes to text ----------------------------------------------------

    @Test fun `every encoding Windows writes is read`() {
        val bom = "\uFEFF"
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, charset("UTF-32LE"), charset("UTF-32BE"))) {
            assertEquals("$cs", fact, FileText.decode((bom + fact).toByteArray(cs)))
        }
        assertEquals(fact, FileText.decode(fact.toByteArray(Charsets.UTF_16LE)))
        assertEquals(fact, FileText.decode(fact.toByteArray(Charsets.UTF_16BE)))
        val smart = "The club\u2019s \u201Copen evening\u201D costs \u20AC12 \u2013 caf\u00E9 included."
        assertEquals(smart, FileText.decode(smart.toByteArray(charset("windows-1252"))))
    }

    @Test fun `one damaged byte does not turn a Hindi file into Latin`() {
        val hindi = "\u0915\u094D\u0932\u092C \u092E\u0902\u0917\u0932\u0935\u093E\u0930"
        val text = FileText.decode(hindi.toByteArray() + byteArrayOf(0xFF.toByte()))!!
        assertTrue(text, text.startsWith(hindi))
    }

    @Test fun `a renamed picture, zip or PDF is refused and stray control characters are dropped`() {
        val noise = ByteArray(5000).also { java.util.Random(4).nextBytes(it) }
        for (head in listOf("%PDF-1.4\n", "PK\u0003\u0004", "\u007FELF", "")) {
            assertNull(head, FileText.decode(head.toByteArray(Charsets.ISO_8859_1) + noise))
        }
        assertEquals("$fact Bring a torch.", FileText.decode("$fact\u0000 Bring\u00A0a torch.".toByteArray()))
    }

    @Test fun `a saved web page is read without its markup, and other text keeps its brackets`() {
        val page = "<!doctype html><html><head><style>p{color:red}</style></head><body><h1>Club</h1>" +
            "<p>The Zorvane&nbsp;Club meets every <b>Tuesday</b>.</p><!-- old --></body></html>"
        val chunk = TextChunker.chunk(FileText.stripHtml(page)).single()
        assertEquals("Club", chunk.section)
        assertEquals("The Zorvane Club meets every Tuesday.", chunk.content)
        assertEquals("if a < b and c > d", FileText.stripHtml("if a < b and c > d"))
    }

    @Test fun `a file name is one line and never a path`() {
        assertEquals("x.txt", FileText.cleanName("../../x.txt"))
        assertEquals("x.txt", FileText.cleanName("C:\\notes\\x.txt"))
        assertEquals("two lines.txt", FileText.cleanName("two\nlines.txt"))
        assertEquals("notes exe.txt", FileText.cleanName("notes \u202Eexe.txt"))
        assertEquals("document", FileText.cleanName(null))
        assertEquals("a\"b'); DROP TABLE x;--.txt", FileText.cleanName("a\"b'); DROP TABLE x;--.txt"))
    }

    // --- tables -----------------------------------------------------------

    private val csv = "Item,Store,Price,Phone number\nTorvik lamp,Store 4,Rs 310,5550142\n" +
        "\"Tent, canvas \"\"XL\"\"\",Store 2,\"Rs 2,750\",5550177\n\"Kettle\nbrass\",Store 9,Rs 455,5550190\n"

    @Test fun `a question about one CSV row gets that row`() {
        val table = FileText.csvToTable(csv)
        assertTrue(ask("What is the price of the canvas tent?", table).lead.contains("Rs 2,750"))
        assertTrue(ask("What is the price of the brass kettle?", table).lead.contains("Rs 455"))
        for (d in listOf(";", "\t")) {
            val other = FileText.csvToTable("Item${d}Price\nTorvik lamp${d}Rs 310\nClay oven${d}Rs 90\n")
            assertTrue(ask("What is the price of the clay oven?", other).lead.contains("Rs 90"))
        }
    }

    @Test fun `a row that is not there is not answered with another row`() {
        val table = FileText.csvToTable(csv)
        assertTrue(ask("What is the price of the copper anchor?", table).abstained)
        // "Phone number" written into every row matched two words by itself.
        assertTrue(ask("What phone number does the gardener have?", table).abstained)
    }

    @Test fun `every chunk of a long table starts with the header`() {
        val rows = (1..400).joinToString("\n") { "Widget $it,Store ${it % 9},Rs ${it * 7}" }
        val chunks = TextChunker.chunk(FileText.csvToTable("Item,Store,Price\n$rows"))
        assertTrue(chunks.size > 5)
        chunks.forEach {
            assertTrue(it.content.take(60), it.content.startsWith("| Item | Store | Price |\n"))
            assertTrue(it.content.length <= TextChunker.MAX_CHARS)
        }
        assertEquals(400, chunks.sumOf { c -> c.content.lines().count { it.startsWith("Widget ") } })
    }

    @Test fun `a very wide row names its row and column on every line`() {
        val names = (1..60).map { "Column$it" }
        val md = "| Item | ${names.joinToString(" | ")} |\n|${"---|".repeat(61)}\n" +
            listOf("Lamp", "Tent").joinToString("\n") { n -> "| $n | ${names.joinToString(" | ") { "$n${it}x" }} |" }
        val lines = TextChunker.chunk(md).flatMap { it.content.lines() }.filter { "Column57" in it }
        assertEquals(2, lines.size)
        assertTrue(lines.any { it.startsWith("Tent; ") && "Column57: TentColumn57x" in it })
        lines.forEach { assertTrue(it.length <= 400) }
    }

    @Test fun `two figure columns with long names can be told apart`() {
        val text = TextChunker.chunk("| Space | Half day | Full day |\n|---|---|---|\n| Hall | Rs 45 | Rs 80 |").single().content
        assertTrue(text, text.contains("Hall; Half: Rs 45; Full: Rs 80"))
    }

    @Test fun `tables the answer rules read stay tables`() {
        val bands = "| Below 40% | Locker is withdrawn |\n| 40% to 59% | Locker is shared |"
        val text = TextChunker.chunk("| Visits | Consequence |\n|---|---|\n$bands").single().content
        assertTrue(text, text.contains(bands))
    }

    @Test fun `prose named csv, and a quote nobody closed, lose nothing`() {
        assertEquals(fact, FileText.csvToTable(fact))
        val broken = FileText.csvToTable("Item,Price\n\"Tent,Rs 27\nKettle,Rs 45\n" + "Lamp,Rs 3\n".repeat(2000))
        assertTrue(broken.contains("| Kettle | Rs 45 |"))
    }

    // --- the chunker ------------------------------------------------------

    @Test fun `text that is only in headings is kept`() {
        val all = TextChunker.chunk("# Hill camp\n## Bring a torch\n## Wear strong boots\n").single()
        assertEquals("Hill camp", all.section)
        assertEquals("Bring a torch\nWear strong boots", all.content)
        assertTrue(TextChunker.chunk("$fact\n-----\nMore below the line.").first().content.contains("Tuesday"))
        assertTrue(TextChunker.chunk("# $fact\n## Rules\nNo pets.").any { "Tuesday" in it.content })
    }

    @Test fun `a hash in a code block is not a heading`() {
        val chunks = TextChunker.chunk("# Setup\n\n```\n# a comment\nrun it\n```\n\n$fact")
        assertEquals(listOf("Setup"), chunks.map { it.section }.distinct())
        assertTrue(chunks.single().content.contains("# a comment"))
    }

    @Test fun `a long list is cut between items`() {
        val items = (1..200).map { "- kit item $it is kept on shelf ${it + 300}" }
        val lines = TextChunker.chunk(items.joinToString("\n")).flatMap { it.content.lines() }.filter { it.isNotBlank() }
        assertEquals(items, lines)
    }

    @Test fun `an emoji is never cut in half`() {
        val text = "x" + "\uD83C\uDF89".repeat(3000)
        val chunks = TextChunker.chunk(text)
        assertEquals(text, chunks.joinToString("") { it.content })
        chunks.forEach { assertFalse(it.content.last().isHighSurrogate()) }
    }

    @Test(timeout = 20_000) fun `huge files without blank lines, or with nothing else, do not take minutes`() {
        TextChunker.chunk("Visitors sign the green book before noon.\n".repeat(190_000))
        TextChunker.chunk("tick\n".repeat(1_000_000))
        TextChunker.chunk("one\n" + "\n".repeat(4_000_000) + "two")
        TextChunker.chunk("a".repeat(2_000_000))
        TextChunker.chunk("| a | b |\n\n".repeat(300_000))
    }

    // --- Word -------------------------------------------------------------

    private fun docx(body: String, vararg parts: Pair<String, String>, prolog: String = ""): String {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, xml) in listOf("word/document.xml" to "$prolog<w:document><w:body>$body</w:body></w:document>") + parts) {
                zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray()); zip.closeEntry()
            }
        }
        return DocxText.extract(ByteArrayInputStream(out.toByteArray()))
    }

    private fun p(text: String, props: String = "") = "<w:p>$props<w:r><w:t>$text</w:t></w:r></w:p>"
    private fun tbl(vararg rows: List<String>) = rows.joinToString("", "<w:tbl>", "</w:tbl>") { r ->
        r.joinToString("", "<w:tr>", "</w:tr>") { "<w:tc>${if (it.startsWith("<")) it else p(it)}</w:tc>" }
    }

    @Test fun `only what is on the page comes out`() {
        val text = docx(
            "<w:p><w:r><w:t>Meets every </w:t></w:r><w:del><w:r><w:delText>Monday</w:delText></w:r></w:del>" +
                "<w:ins><w:r><w:t>Tuesday</w:t></w:r></w:ins>" +
                "<w:moveFrom><w:r><w:t>GONE</w:t></w:r></w:moveFrom>" +
                "<w:r><w:instrText>HYPERLINK x</w:instrText></w:r><w:r><wp:posOffset>914400</wp:posOffset></w:r></w:p>"
        )
        assertEquals("Meets every Tuesday", text)
    }

    @Test fun `a text box is read once and does not cut the paragraph around it`() {
        val box = "<w:txbxContent>${p("The desk opens at 7 am.")}</w:txbxContent>"
        val text = docx(
            "<w:p><w:r><w:t>Before </w:t></w:r><mc:AlternateContent><mc:Choice>$box</mc:Choice>" +
                "<mc:Fallback>$box</mc:Fallback></mc:AlternateContent><w:r><w:t>and after.</w:t></w:r></w:p>"
        )
        assertEquals("The desk opens at 7 am.\n\nBefore and after.", text)
    }

    @Test fun `a table inside a table keeps the cells around it`() {
        val inner = p("Open daily") + tbl(listOf("Phone", "Hours"), listOf("5550199", "9 to 5")) + p("Ask for Ravi")
        val text = docx(tbl(listOf("North desk", inner), listOf("South desk", "Closed")))
        assertEquals("| North desk | Open daily Phone, Hours; 5550199, 9 to 5; Ask for Ravi |\n| South desk | Closed |", text)
    }

    @Test fun `lists stay lists and footnotes are kept`() {
        val item = "<w:pPr><w:numPr><w:numId w:val=\"1\"/></w:numPr></w:pPr>"
        val text = docx(
            p("Rules:") + p("Bring a torch", item) + p("Wear boots", item) + p("Lights out at ten."),
            "word/footnotes.xml" to "<w:footnotes><w:footnote>${p("Joining costs Rs 640.")}</w:footnote></w:footnotes>",
        )
        assertEquals("Rules:\n\n- Bring a torch\n- Wear boots\n\nLights out at ten.\n\n# Notes\n\nJoining costs Rs 640.", text)
    }

    @Test(timeout = 60_000) fun `a small file that unpacks to gigabytes is refused in little memory`() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("word/document.xml"))
            zip.write("<w:document><w:body><w:p><w:r><w:t>".toByteArray())
            val block = ByteArray(1 shl 20) { 'a'.code.toByte() }
            repeat(300) { zip.write(block) }
            zip.write("</w:t></w:r></w:p></w:body></w:document>".toByteArray())
            zip.closeEntry()
        }
        val refused = runCatching { DocxText.extract(ByteArrayInputStream(out.toByteArray())) }.exceptionOrNull()
        assertTrue("$refused", refused is DocxText.TooLargeException)
    }

    @Test fun `entities cannot read a file or multiply`() {
        val local = java.io.File.createTempFile("private", ".txt").apply { writeText("LOCALSECRET"); deleteOnExit() }
        for (entity in listOf("SYSTEM \"${local.toURI()}\"", "\"${"lol".repeat(50)}\"")) {
            val got = runCatching { docx(p("&x;"), prolog = "<!DOCTYPE d [<!ENTITY x $entity>]>") }
            assertFalse(got.getOrDefault("").contains("LOCALSECRET"))
        }
    }
}

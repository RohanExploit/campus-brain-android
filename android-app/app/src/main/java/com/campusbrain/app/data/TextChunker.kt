package com.campusbrain.app.data

/**
 * Splits a document into the same shape of chunk the bundled corpus already
 * holds, because a chunk that is shaped differently retrieves differently.
 *
 * Measured from brain.db (493 chunks): median 568 characters, max 1000,
 * boundaries on paragraph and heading breaks, and a `section` carrying the
 * heading the chunk sits under. Everything here is chosen to land inside that
 * distribution rather than to be independently sensible. A user's document
 * chunked into 3000-character blocks would dominate the RRF context budget
 * (5000 chars, `HybridSearch.CONTEXT_BUDGET_CHARS`) and crowd the college's
 * own documents out of every answer it appeared in; chunked into single
 * sentences it would lose to them every time on bm25. Matching the existing
 * corpus is the only setting that makes a user's document compete on merit.
 *
 * Pure: no Android types, no I/O, no database. That is deliberate -- it is the
 * one part of ingestion whose behaviour is worth pinning in a unit test that
 * runs in milliseconds.
 */
object TextChunker {

    /** Hard ceiling, matching the largest chunk in the shipped bundle. */
    const val MAX_CHARS = 1000

    /**
     * Below this a chunk is merged into its neighbour instead of standing
     * alone. The bundle does contain a 2-character chunk, but that is an
     * export artefact and not a thing worth reproducing: a two-word chunk
     * carries a full FTS5 row and an embedding for no retrievable content.
     */
    const val MIN_CHARS = 80

    data class Chunk(
        /** The heading this text sits under, or null at the top of a document. */
        val section: String?,
        val content: String,
    )

    private val ATX_HEADING = Regex("""^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
    private val SETEXT_UNDERLINE = Regex("""^\s{0,3}(={3,}|-{3,})\s*$""")

    /**
     * Sentence boundary for the oversize path only. Requires whitespace after
     * the terminator so "3.5%" and "Rs 50.00" do not become two sentences.
     */
    private val SENTENCE_END = Regex("""(?<=[.!?\u0964\u0965])\s+""")   // and the danda

    private val CODE_FENCE = Regex("""^\s{0,3}(?:```|~~~)""")

    private val ANY_DIGIT = Regex("""\d""")

    private val READ_AS_ROW = Regex("""%|scholarship|freeship|grant""", RegexOption.IGNORE_CASE)

    /** A longer header would leave the rows it is repeated for no room. */
    private const val MAX_HEADER_CHARS = 300

    /** Rows too wide for one chunk become lines short enough to be quoted. */
    private const val MAX_FIELD_LINE = 380

    /**
     * A line that carries its own structure and must keep its own newline: a
     * bullet, a numbered item, a table row, or a `key: value` field. Joining
     * these to the line above would run two list items into one sentence.
     */
    private val STRUCTURAL_LINE = Regex("""^\s*(?:[-*•·]|\d{1,3}[.)]|\|)\s+|^[^\s:]{1,40}:\s""")

    /**
     * Whether [prev] flows into [next] as one wrapped sentence.
     *
     * A hard-wrapped paragraph is the normal shape of a .txt file, and until
     * this existed every wrap became a sentence boundary downstream:
     * AnswerCheck.SENTENCE_SPLIT treats a bare newline as a terminator, which
     * it must, because that is what separates one bullet from the next. The
     * consequence on a device was an answer that stopped mid-clause -- "meets
     * every Thursday at 5:30 pm in" -- with the rest of the sentence sitting
     * one line below, unread.
     *
     * The bundled corpus never showed this: its chunks were built by an offline
     * exporter that had already unwrapped them. Only imported documents carry
     * source wrapping, which is why the defect appeared the day ingestion did.
     *
     * Conservative on purpose. A line is joined only when the previous line
     * does not end a sentence AND neither line is structural, so anything that
     * might be a list keeps its break. A missed join costs a slightly short
     * extract; a wrong join welds two list items together and reads as
     * nonsense.
     */
    private fun continuesSentence(prev: String, next: String): Boolean {
        if (prev.isEmpty() || next.isEmpty()) return false
        if (STRUCTURAL_LINE.containsMatchIn(next)) return false
        if (STRUCTURAL_LINE.containsMatchIn(prev)) return false
        // A terminator ends the sentence even mid-paragraph; the next line is a
        // new one and deserves its own boundary.
        return prev.last() !in ".!?:;"
    }

    fun chunk(rawText: String): List<Chunk> {
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<Chunk>()

        var section: String? = null
        val buffer = StringBuilder()
        var bufferSection: String? = null

        /**
         * Where the last line in [buffer] starts. Kept, not looked up: in a
         * file with no blank line the buffer is the whole file, and searching
         * it for every line took minutes.
         */
        var lineStart = 0
        fun addLine(line: String) {
            lineStart = buffer.length
            buffer.append(line).append('\n')
        }

        /** The heading just read, until some text turns up under it. */
        var openHeading: Pair<Int, String>? = null
        val bare = StringBuilder()
        var bareSection: String? = null

        fun flushBare() {
            val text = bare.toString().trim()
            bare.setLength(0)
            if (text.isNotEmpty()) splitOversize(text).forEach { out += Chunk(bareSection, it) }
        }

        /**
         * A heading with neither text nor a subheading under it is itself the
         * text ("## Bring a torch"). A section name is not searched, so
         * without this the line would be gone from the document.
         */
        fun keepBareHeading(nextLevel: Int) {
            val (level, text) = openHeading ?: return
            openHeading = null
            if (nextLevel > level) {
                flushBare()
                bareSection = text
                return
            }
            if (bare.length + text.length > MAX_CHARS) flushBare()
            bare.append(text).append('\n')
        }

        fun flush() {
            val text = buffer.toString().trim()
            buffer.setLength(0)
            lineStart = 0
            if (text.isEmpty()) return
            flushBare()
            // Merge a runt into whatever came before it, provided that does not
            // push the previous chunk past the ceiling and they share a section.
            val last = out.lastOrNull()
            if (text.length < MIN_CHARS && last != null &&
                last.section == bufferSection &&
                last.content.length + text.length + 2 <= MAX_CHARS
            ) {
                out[out.size - 1] = last.copy(content = last.content + "\n\n" + text)
                return
            }
            splitOversize(text).forEach { out += Chunk(bufferSection, it) }
        }

        /**
         * Whole rows only, and the header again at the top of every chunk, so
         * a row in the middle of a long table still has its columns named.
         */
        fun addTable(table: Table) {
            val header = table.header
            val repeated = header?.let { pipeRow(it) + "\n" }?.takeIf { it.length <= MAX_HEADER_CHARS }.orEmpty()
            var headed = false
            for (row in table.rows) for (line in linesFor(header, row, repeated.isNotEmpty())) {
                val lead = if (headed) "" else repeated
                if (buffer.isNotEmpty() && buffer.length + lead.length + line.length + 1 > MAX_CHARS) {
                    flush()
                    headed = false
                }
                if (buffer.isEmpty()) bufferSection = section
                if (!headed) { buffer.append(repeated); headed = true }
                addLine(line)
            }
        }

        var i = 0
        var inCode = false
        while (i < lines.size) {
            val line = lines[i]
            if (CODE_FENCE.containsMatchIn(line)) inCode = !inCode
            // A `# comment` in a code block is not a heading.
            val atx = if (inCode) null else atxHeading(line)
            // A setext heading is the line above a run of === or ---, which is
            // how a DOCX converted to text and a hand-written note both tend to
            // mark a title. A full sentence there is a sentence above a
            // divider: as a heading it would be out of reach of any question.
            val setext = !inCode && i + 1 < lines.size && line.isNotBlank() &&
                SETEXT_UNDERLINE.matchEntire(lines[i + 1]) != null &&
                line.trimEnd().last() !in ".!?;,\u0964"

            if (atx != null || setext) {
                // A heading closes the chunk before it. Retrieval quality
                // depends on this: text either side of a heading is about two
                // different things, and fusing them makes both harder to find.
                flush()
                val level = atx?.groupValues?.get(1)?.length ?: if ('=' in lines[i + 1]) 1 else 2
                keepBareHeading(level)
                section = (atx?.groupValues?.get(2) ?: line).trim()
                openHeading = level to section
                bufferSection = section
                // A heading that is a whole sentence is text as well.
                if (section.last() in ".\u0964" && ' ' in section) {
                    openHeading = null
                    addLine(section)
                }
                if (setext) i++   // consume the underline
                i++
                continue
            }

            if (line.isBlank()) {
                // Paragraph break: close only if another paragraph would not
                // fit. Packing to the ceiling is what reproduces the corpus's
                // median size; closing on every blank line would not.
                val from = i
                while (i < lines.size && lines[i].isBlank()) i++
                if (buffer.isNotEmpty()) {
                    val next = nextParagraphLength(lines, from)
                    if (next > 0 && buffer.length + next + 2 > MAX_CHARS) flush()
                    else buffer.append("\n\n")
                }
                continue
            }

            openHeading = null
            val table = if (inCode) null else tableAt(lines, i)
            if (table != null) {
                addTable(table)
                i = table.end
                continue
            }

            if (buffer.isEmpty()) bufferSection = section
            val trimmed = line.trim()
            // Join a wrapped continuation to the line above with a space rather
            // than a newline. See [continuesSentence]: downstream a newline is
            // a sentence boundary, so keeping the source's wrapping here is
            // what cut imported answers off mid-clause.
            var end = buffer.length
            while (end > lineStart && buffer[end - 1] == '\n') end--
            // Only the marker and the last character of a line are looked at.
            val prev = if (end - lineStart <= 200) buffer.substring(lineStart, end)
            else buffer.substring(lineStart, lineStart + 100) + buffer.substring(end - 100, end)
            if (buffer.isNotEmpty() && continuesSentence(prev, trimmed)) {
                buffer.setLength(buffer.length - 1)   // drop the pending '\n'
                buffer.append(' ').append(trimmed).append('\n')
            } else {
                addLine(trimmed)
            }
            i++
        }
        flush()
        keepBareHeading(0)
        flushBare()
        return out.filter { it.content.isNotBlank() }
    }

    // --- tables -----------------------------------------------------------

    private class Table(val header: List<String>?, val rows: List<List<String>>, val end: Int)

    /** The table that starts at line [i], or null when none does. */
    private fun tableAt(lines: List<String>, i: Int): Table? {
        val ruled = i + 1 < lines.size && '|' in lines[i] && isRule(lines[i + 1])
        if (!ruled && !isPipeRow(lines[i])) return null
        var end = i
        val rows = ArrayList<List<String>>()
        while (end < lines.size && if (ruled) '|' in lines[end] else isPipeRow(lines[end])) {
            if (!isRule(lines[end])) rows += cellsOf(lines[end])
            end++
        }
        val hasHeader = rows.size > 1 && (ruled || looksLikeHeader(rows))
        return if (hasHeader) Table(rows[0], rows.drop(1), end) else Table(null, rows, end)
    }

    /** The line under a table's header: `|---|:--:|`, outer pipes optional. */
    private fun isRule(line: String) = '|' in line && "--" in line && line.all { it in "|:- \t" }

    private fun isPipeRow(line: String): Boolean {
        val t = line.trim()
        return t.length > 2 && t.startsWith("|") && t.indexOf('|', 1) > 0
    }

    private fun cellsOf(line: String): List<String> =
        line.trim().replace("\\|", "/").removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    /**
     * Word and a pasted table do not say which row is the header. Three
     * columns or more, every cell filled, none with a digit: a header. Two
     * columns are as often "Venue | Main hall" as "Item | Price", so no guess.
     */
    private fun looksLikeHeader(rows: List<List<String>>): Boolean {
        val first = rows[0]
        return first.size > 2 && first.distinct().size == first.size &&
            first.all { it.isNotBlank() && it.length <= 40 && !ANY_DIGIT.containsMatchIn(it) }
    }

    /** One table row in the shape the answer rules read. */
    internal fun pipeRow(cells: List<String>): String =
        cells.joinToString(" | ", "| ", " |") { it.replace('|', '/').replace('\n', ' ') }

    /**
     * One row as the lines it is stored in.
     *
     * A row the answer rules read as a table (a percentage band, a scholarship)
     * stays a pipe row, and so does one whose columns have no names. Any other
     * becomes "Stone Jetty; 4:45 pm; Fare: Rs 80": a row of pipes is never
     * quoted as an answer, so a question about it had none.
     *
     * A column name of several words is left to the header row above. Written
     * into every row, "Phone number" alone matched two words of "what is the
     * phone number of <someone not listed>", and the first person in the table
     * was given as the answer. Only where two such columns hold figures does
     * each keep one word of its name ("Half: Rs 4,500; Full: Rs 8,000"),
     * because two bare amounts do not say which is which.
     */
    private fun linesFor(header: List<String>?, row: List<String>, headerShown: Boolean): List<String> {
        if (header == null || READ_AS_ROW.containsMatchIn(row[0])) return listOf(pipeRow(row))
        // Every line starts with the row's first cell, so a row too wide for
        // one line still says on each which row it is.
        val name = row[0].take(MAX_FIELD_LINE / 3)
        val figures = row.indices.filter { it > 0 && ' ' in header.getOrNull(it).orEmpty() && ANY_DIGIT.containsMatchIn(row[it]) }
        val short = if (figures.size > 1) figures.zip(shortNames(figures.map { header[it] })).toMap() else emptyMap()
        val out = ArrayList<String>()
        val line = StringBuilder()
        // A line this short is never quoted, so it says what its name is too.
        if (row.sumOf { it.length + 2 } < 25 && row.size > 1) line.append(header[0]).append(": ")
        line.append(row[0])
        row.drop(1).forEachIndexed { i, cell ->
            if (cell.isEmpty()) return@forEachIndexed
            val full = header.getOrNull(i + 1).orEmpty()
            val label = if (!headerShown || ' ' !in full) full else short[i + 1].orEmpty()
            val field = if (label.isEmpty()) cell else "$label: $cell"
            if (line.contains("; ") && line.length + field.length > MAX_FIELD_LINE) {
                out += line.toString()
                line.setLength(0)
                line.append(name)
            }
            line.append("; ").append(field)
        }
        out += line.toString()
        return out
    }

    /** The first word of each name, or the last where the first is shared. */
    private fun shortNames(names: List<String>): List<String> =
        listOf<(String) -> String>({ it.substringBefore(' ') }, { it.substringAfterLast(' ') })
            .map { names.map(it) }.firstOrNull { it.distinct().size == names.size } ?: names

    private fun atxHeading(line: String): MatchResult? =
        if (line.length > MAX_CHARS) null else ATX_HEADING.matchEntire(line)

    /** Characters in the paragraph starting after the blank line at [from]. */
    private fun nextParagraphLength(lines: List<String>, from: Int): Int {
        var n = 0
        var i = from
        while (i < lines.size && lines[i].isBlank()) i++
        // A table splits between rows, so only its first line has to fit.
        if (i < lines.size && tableAt(lines, i) != null) return lines[i].trim().length + 1
        while (i < lines.size && lines[i].isNotBlank() && n <= MAX_CHARS) {
            if (atxHeading(lines[i]) != null) break
            n += lines[i].trim().length + 1
            i++
        }
        return n
    }

    /**
     * Last resort for a single paragraph longer than the ceiling: split on
     * line ends, then sentence boundaries, and only if one sentence is itself oversize, on
     * word boundaries. A chunk that ends mid-sentence produces a lead sentence
     * that ends mid-sentence, and that is what the reader sees.
     */
    private fun splitOversize(text: String): List<String> {
        if (text.length <= MAX_CHARS) return listOf(text)
        val out = ArrayList<String>()
        val current = StringBuilder()
        // Line by line first: a long list has no full stops, and cutting it at
        // spaces separates an item from the end of its own line.
        for (line in text.split('\n')) {
            var joint = "\n"
            val sentences = if (line.length <= MAX_CHARS) listOf(line) else line.split(SENTENCE_END)
            for (piece in sentences.flatMap(::hardSplit)) {
                if (current.isNotEmpty() && current.length + piece.length + 1 > MAX_CHARS) {
                    out += current.toString().trim()
                    current.setLength(0)
                }
                if (current.isNotEmpty()) current.append(joint)
                current.append(piece)
                joint = " "
            }
        }
        if (current.isNotBlank()) out += current.toString().trim()
        return out.filter { it.isNotBlank() }
    }

    /** A single sentence longer than the ceiling, cut at spaces. */
    private fun hardSplit(sentence: String): List<String> {
        if (sentence.length <= MAX_CHARS) return listOf(sentence)
        val out = ArrayList<String>()
        val current = StringBuilder()
        for (word in sentence.split(' ')) {
            // A "word" can be longer than the ceiling on its own -- a base64
            // blob or a long URL pasted into a note. Without this the ceiling
            // is only a ceiling for well-formed prose, and the one document
            // that breaks it is the one nobody tested.
            for (part in chunked(word)) {
                if (current.isNotEmpty() && current.length + part.length + 1 > MAX_CHARS) {
                    out += current.toString()
                    current.setLength(0)
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(part)
            }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /** [String.chunked], without cutting an emoji's two halves apart. */
    private fun chunked(word: String): List<String> {
        val out = ArrayList<String>()
        var from = 0
        while (from < word.length) {
            var to = minOf(from + MAX_CHARS, word.length)
            if (to < word.length && word[to - 1].isHighSurrogate()) to--
            out += word.substring(from, to)
            from = to
        }
        return out
    }
}

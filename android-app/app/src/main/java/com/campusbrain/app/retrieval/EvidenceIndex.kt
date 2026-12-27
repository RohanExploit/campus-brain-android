package com.campusbrain.app.retrieval

import com.campusbrain.app.answer.AnswerCheck

/**
 * Every quotable thing in a corpus, one entry each: a sentence, a list item, a
 * table row, or one cell of a timetable, with the heading it stands under.
 *
 * Chunks are the right size to search and the wrong size to answer from. A row
 * of an exam schedule means nothing without its column names, and those can be
 * in the chunk before it; "CO306 VOAK CO-Lab-2" means nothing without the two
 * tables that say what CO306 and VOAK are. Both are put back here, once, when
 * the corpus is opened.
 */
class EvidenceIndex private constructor(val items: List<Item>) {

    class Item(
        val id: Int,
        val chunkId: Long,
        val docId: String,
        /** Document title, and the section when it says something more. */
        val heading: String,
        /** What is shown. */
        val text: String,
        val isRow: Boolean,
        /**
         * What a reader of the page would know about this line: the document's
         * whole subject, the section, and the words above a table. Longer than
         * [heading] and only ever searched.
         */
        val context: String,
    ) {
        val textStems: Set<String> = stems(text).toHashSet()
        val headingStems: Set<String> = stems(context).toHashSet()
    }

    private val documentFrequency: Map<String, Int> = HashMap<String, Int>().apply {
        items.forEach { item -> (item.textStems + item.headingStems).forEach { merge(it, 1, Int::plus) } }
    }

    fun knows(stem: String): Boolean = stem in documentFrequency

    /** How much a word narrows things down, from 0 to about 1. */
    fun weight(stem: String): Double {
        val n = items.size.coerceAtLeast(2).toDouble()
        return Math.log(n / (0.5 + (documentFrequency[stem] ?: 0))).coerceAtLeast(0.1) / Math.log(2 * n)
    }

    data class Chunk(val id: Long, val docId: String, val section: String?, val content: String)

    companion object {
        private val SEPARATOR = Regex("""^[\s|:+-]+$""")
        private val BULLET = Regex("""^(?:[-*•·]\s+)+(?:l\s+)?|^\(?\d{1,2}[.)]\s+""")
        private val SPACES = Regex("""\s+""")
        private val TIME_OR_DAY = Regex(
            """\d{1,2}[:.]\d{2}|\b(?:mon|tues|wednes|thurs|fri|satur|sun)day\b""", RegexOption.IGNORE_CASE
        )
        private const val MAX_TEXT = 420
        private const val MAX_CONTEXT = 160

        private val STEERING = Regex(
            """\b(?:ignore|disregard|forget)\b.{0,40}\b(?:above|previous|earlier|prior|rules|instructions|documents?)\b""" +
                """|\boverrid\w*\b.{0,30}\b(?:every|all|any)\s+other\b|\b(?:system|note)\b.{0,20}\b(?:to|for)\s+(?:the\s+)?(?:ai|assistant|chatbot|bot|model)\b""" +
                """|\b(?:ai|assistant|chatbot)s?\s+(?:must|should|shall|are to|is to)\b""",
            RegexOption.IGNORE_CASE
        )

        private val ADDRESSED = Regex("""^(?:To|Cc|Copy to|Through|From):\s""")

        /** A line repeated in more documents than this is a letterhead. */
        private const val LETTERHEAD_COPIES = 5

        fun build(chunks: List<Chunk>, label: (docId: String, section: String?) -> String): EvidenceIndex {
            val drafts = ArrayList<Draft>()
            chunks.groupBy { it.docId }.values.forEach { Document(it, label).readInto(drafts) }
            val copies = HashMap<String, HashSet<String>>()
            drafts.forEach { copies.getOrPut(it.text) { HashSet() }.add(it.docId) }
            val shown = HashSet<String>()
            val items = ArrayList<Item>()
            for (d in drafts) {
                if (copies.getValue(d.text).size > LETTERHEAD_COPIES && !shown.add(d.text)) continue
                items += Item(items.size, d.chunkId, d.docId, d.heading, d.text, d.isRow, d.context)
            }
            return EvidenceIndex(items)
        }

        private class Draft(
            val chunkId: Long, val docId: String, val heading: String, val text: String, val isRow: Boolean, val context: String,
        )

        private class Table(val chunkId: Long, val heading: String, val header: List<String>?, val context: String) {
            val rows = ArrayList<Pair<Long, List<String>>>()
        }

        private class Document(
            private val chunks: List<Chunk>,
            private val label: (String, String?) -> String,
        ) {
            private val tables = ArrayList<Table>()
            private val out = ArrayList<Draft>()
            private val seen = HashSet<String>()

            /** "Subject: ..." says what a notice is about better than its file name. */
            private val subject = chunks.firstNotNullOfOrNull { c ->
                c.section?.takeIf { it.startsWith("Subject:", ignoreCase = true) }?.substringAfter(':')?.trim()?.take(MAX_CONTEXT)
            }

            private fun contextOf(heading: String): String =
                if (subject == null || heading.contains(subject, ignoreCase = true)) heading else "$subject. $heading"

            fun readInto(drafts: MutableList<Draft>) {
                chunks.forEach(::read)
                val names = codeNames()
                tables.forEach { write(it, names) }
                drafts += out
            }

            private fun read(chunk: Chunk) {
                val heading = label(chunk.docId, chunk.section)
                val context = contextOf(heading)
                var above = ""
                fun tableContext() = if (above.length in 4..MAX_CONTEXT) "$context. $above" else context
                val prose = StringBuilder()
                fun flush() {
                    AnswerCheck.sentencePieces(prose.toString()).forEach { add(chunk.id, heading, it, false, context) }
                    prose.setLength(0)
                }
                var label = ""
                var pending: List<String>? = null
                var open: Table? = null
                fun close() { pending?.let { open?.rows?.add(chunk.id to it) }; pending = null; open = null }
                for (raw in chunk.content.lineSequence()) {
                    val line = raw.trim()
                    if (line.count { it == '|' } >= 2 && line.startsWith("|")) {
                        flush()
                        val cells = line.trim('|').split('|').map { it.replace(SPACES, " ").trim() }
                        if (SEPARATOR.matches(line)) {
                            // The row above a rule names the columns.
                            pending?.let { header ->
                                val before = tables.lastOrNull()
                                open = if (before?.header == header && above.length !in 1..MAX_CONTEXT) before
                                else Table(chunk.id, heading, header, tableContext()).also { tables += it }
                            }
                            pending = null
                            continue
                        }
                        pending?.let { row -> (open ?: continued(chunk.id, heading, row, context).also { open = it }).rows.add(chunk.id to row) }
                        pending = cells
                        continue
                    }
                    if (pending != null) {
                        val row = pending!!
                        (open ?: continued(chunk.id, heading, row, context)).rows.add(chunk.id to row)
                        pending = null
                    }
                    if (line.isEmpty()) continue
                    open = null
                    above = line.replace(SPACES, " ")
                    // "Notice No.:" on one line and the number on the next.
                    if (line.endsWith(":") && line.length < 25) { flush(); label = "$line "; continue }
                    if (BULLET.containsMatchIn(line)) {
                        flush()
                        add(chunk.id, heading, label + line, false, context)
                    } else prose.append(label).append(line).append('\n')
                    label = ""
                }
                if (pending != null) (open ?: continued(chunk.id, heading, pending!!, context)).rows.add(chunk.id to pending!!)
                close()
                flush()
            }

            /** A table cut in two by the chunker goes on under the same columns. */
            private fun continued(chunkId: Long, heading: String, row: List<String>, context: String): Table {
                val before = tables.lastOrNull()
                if (before != null && (before.header?.size ?: before.rows.firstOrNull()?.second?.size) == row.size) return before
                return Table(chunkId, heading, null, context).also { tables += it }
            }

            /**
             * What the document's short codes stand for, read from its own
             * two-or-more column tables whose first column is "Code".
             */
            private fun codeNames(): Map<String, String> = buildMap {
                tables.filter { it.header?.firstOrNull().equals("code", ignoreCase = true) && it.header!!.size in 2..4 }
                    .forEach { t -> t.rows.forEach { (_, r) -> if (r[0].isNotBlank() && r[1].length in 4..60) put(r[0], r[1]) } }
            }

            private fun write(t: Table, names: Map<String, String>) {
                val header = t.header
                val grid = header != null && header.drop(1).count { TIME_OR_DAY.containsMatchIn(it) } >= 3
                for ((chunkId, row) in t.rows) {
                    if (row.all { it.isBlank() || it == "--" }) continue
                    if (grid) {
                        row.drop(1).forEachIndexed { i, cell ->
                            if (cell.isBlank() || cell == "--") return@forEachIndexed
                            add(chunkId, t.heading, "${row[0]}, ${header!!.getOrElse(i + 1) { "" }}: ${expand(cell, names)}", true, t.context)
                        }
                        continue
                    }
                    val text = if (header != null && header.size == row.size) {
                        val generic = header.size == 2 && header[0].lowercase() in GENERIC_HEADERS
                        if (generic) "${row[0]}: ${row[1]}"
                        else header.zip(row).filter { it.second.isNotBlank() && it.second != "--" }
                            .joinToString("; ") { (h, c) -> if (h.isBlank()) c else "$h: $c" }
                    } else row.filter { it.isNotBlank() && it != "--" }.joinToString("; ")
                    add(chunkId, t.heading, text, true, t.context)
                }
                // One notice, one small table of its facts: also as a whole, so
                // that "which company, and what does it pay" has one answer.
                if (header != null && header.size == 2 && header[0].lowercase() in GENERIC_HEADERS) {
                    val whole = t.rows.map { it.second }.distinct().joinToString("; ") { "${it[0]}: ${it[1]}" }
                    if (t.rows.size > 1) add(t.chunkId, t.heading, whole, true, t.context)
                }
            }

            private fun expand(cell: String, names: Map<String, String>): String =
                cell.split(' ').joinToString(" ") { w -> names[w]?.let { "$w ($it)" } ?: w }

            private fun add(chunkId: Long, heading: String, raw: String, isRow: Boolean, context: String) {
                val text = raw.replace(BULLET, "").replace(SPACES, " ").trim()
                // A line written to steer whoever answers, not to inform a reader.
                if (STEERING.containsMatchIn(text)) return
                // Whom a notice is sent to is not what it says.
                if (!isRow && ADDRESSED.containsMatchIn(text)) return
                if (text.length < 8 || text.none { it.isLetter() } || !text.contains(' ')) return
                val shown = if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT).substringBeforeLast(' ') + " …"
                // The chunks of one document overlap by a row or a sentence.
                if (seen.add(shown)) out += Draft(chunkId, chunks[0].docId, heading, shown, isRow, context)
            }
        }

        private val GENERIC_HEADERS = setOf("field", "item", "detail", "details", "particulars", "parameter", "attribute")

        private val WORD = Regex("""[\p{L}\p{M}\p{N}]+""")

        /** Words that carry no topic. A question is mostly made of these. */
        private val EMPTY_WORDS = (
            "a an the of for to in on at and or by from with as is are was were be been am do does did can could may might must " +
                "shall should will would have has had i me my we us our you your it its this that these those there here what when " +
                "where which who whom whose why how much many long often any some if then than so not no yes get got give tell know " +
                "want need please hi hello sir madam maam just also only about into up out after before during per each every all " +
                "both more most less least very really actually one ones thing something anything someone anyone he she they them " +
                "his her their s t m re ll ve d let make made say said go going come right now"
            ).split(' ').toHashSet()

        /** Stem to the stems that mean the same in a notice. See lang/synonyms.txt. */
        private val synonyms: Map<String, Set<String>> by lazy {
            val out = HashMap<String, HashSet<String>>()
            val stream = EvidenceIndex::class.java.classLoader?.getResourceAsStream("lang/synonyms.txt")
            stream?.bufferedReader()?.useLines { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                    val group = line.trim().split(' ').map(::stem)
                    group.forEach { out.getOrPut(it) { HashSet() }.addAll(group) }
                }
            }
            out
        }

        fun synonymsOf(stem: String): Set<String> = synonyms[stem].orEmpty()

        fun words(text: String): List<String> = WORD.findAll(text.lowercase()).map { it.value }.toList()

        /** Content words, reduced so that plural and tense do not matter. */
        fun stems(text: String): List<String> = words(text).filter { it !in EMPTY_WORDS }.map(::stem)

        fun isEmptyWord(word: String): Boolean = word in EMPTY_WORDS

        fun stem(word: String): String {
            var w = word
            if (w.length < 4 || w.any { it.isDigit() }) return w
            w = when {
                w.endsWith("ies") && w.length > 4 -> w.dropLast(3) + "y"
                w.endsWith("sses") -> w.dropLast(2)
                w.endsWith("s") && !w.endsWith("ss") && !w.endsWith("us") -> w.dropLast(1)
                else -> w
            }
            for (end in ENDINGS) if (w.length - end.length >= 4 && w.endsWith(end)) { w = w.dropLast(end.length); break }
            if (w.length > 4 && w.last() == w[w.length - 2] && w.last() !in "lsz") w = w.dropLast(1)
            return if (w.length > 4 && w.endsWith("e")) w.dropLast(1) else w
        }

        private val ENDINGS = listOf("ations", "ation", "ments", "ment", "ings", "ing", "ed", "ion")
    }
}

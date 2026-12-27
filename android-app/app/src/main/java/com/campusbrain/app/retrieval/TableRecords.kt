package com.campusbrain.app.retrieval

import com.campusbrain.app.answer.AnswerCheck
import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.Route
import com.campusbrain.app.data.query
import com.campusbrain.app.pack.TableSpec
import com.campusbrain.app.pack.TableSpec.Column
import com.campusbrain.app.pack.TableSpec.Type
import kotlin.math.abs

/**
 * Exact answers over any one table, from nothing but its description in a pack.
 *
 * The same promise the college templates make: a figure here was computed, not
 * written. A question is read into filters, one measure and one shape (a total,
 * a ranking, an average, a list), and that becomes one parameterised SELECT.
 *
 * **It only answers a question it understood completely.** Every word has to be
 * a value in the table, a word the pack gave a column, or plain English filler.
 * One word left over and the whole question goes to the documents instead. That
 * is stricter than [SqlTemplates], which can afford to be loose because each of
 * its templates was measured against one known table. This class has never seen
 * the table it is reading, and "how many Zorba pumps do we have" must not be
 * answered with the number of pumps.
 */
class TableRecords(
    private val db: BrainDb,
    private val spec: TableSpec,
    private val scope: Scope,
) : RecordsEngine {

    private sealed interface Reading {
        /** Understood, and the table does not hold it. */
        class Refusal(val text: String) : Reading

        class Plan(
            val shape: Shape,
            /** The figures wanted, the main one first. */
            val measures: List<Column>,
            /** Each superlative with the figure it ranks: usually one. */
            val ranks: List<Rank>,
            val mentions: List<Mention>,
            val narrowed: List<Narrowing>,
            /** Codes or groups the question wants named: "which category is it in". */
            val asked: List<Column>,
            val by: Column?,
            /** One line per item, whatever else was asked. */
            val eachItem: Boolean,
            /** The best item in each group, and not the best group. */
            val bestInEach: Boolean,
            /** Rank single rows, not totals: "the biggest pile". */
            val perRow: Boolean,
            /** Conditions are read row by row, not on an item's total. */
            val rowLevel: Boolean,
            /** Only items that meet the condition in every place. */
            val everywhere: Boolean,
            /** "Which has the most products" can also mean kinds of product. */
            val kindsToo: Boolean,
            val limit: Int?,
            /** 2 for "the second cheapest". */
            val nth: Int,
        ) : Reading {
            val measure: Column? get() = measures.firstOrNull()
            val filters: List<Mention> get() = mentions.filter { !it.excluded }
            val namesItems: Boolean get() = filters.any { it.column.type != Type.GROUP }
            fun on(c: Column): List<Mention> = filters.filter { it.column == c }
        }
    }

    private enum class Shape { COUNT_ITEMS, COUNT_GROUPS, TOTAL, LIST, AVERAGE, RANK, COMPARE, LOOKUP }

    private class Rank(val high: Boolean, val measure: Column)

    /** One thing the question named, and the values it stands for: "Dhara" is
     * three products. [at] and [end] are where it was said. */
    private class Mention(
        val column: Column, val label: String, val values: List<String>,
        val at: Int, val end: Int, val excluded: Boolean = false,
    )

    /** A condition from the pack, or a comparison the question wrote out. */
    private class Narrowing(
        val column: Column?, val sql: String, val op: String, val binds: List<Double>, val label: String,
    )

    /** The distinct values of every text column, read once. */
    private val values: Map<Column, List<String>> by lazy {
        spec.texts.associateWith { c ->
            db.conn.query("SELECT DISTINCT ${c.name} FROM ${spec.table} ORDER BY ${c.name}") { it.getText(0) }
        }
    }

    /** The largest figure in each number column, read once. */
    private val largest: Map<Column, Double> by lazy {
        spec.numbers.associateWith { c ->
            db.conn.query("SELECT MAX(${c.sql}) FROM ${spec.table}") { it.getDouble(0) }.firstOrNull() ?: 0.0
        }
    }

    override fun route(query: String): Pair<Route, String>? {
        // Another company's stock is still a question about stock. Routed here
        // so the scope gate, which guards this route, can refuse it by name.
        val foreign = scope.foreign(query)
        if (foreign != null && read(query.replace(foreign, " ")) != null) {
            return Route.TABULAR to "rule: ${spec.title}, another organization"
        }
        return if (read(query) != null) Route.TABULAR to "rule: ${spec.title}" else null
    }

    override fun answer(
        query: String,
        trace: MutableList<Pair<String, String>>,
    ): RecordsEngine.Reply = when (val r = read(query)) {
        null -> RecordsEngine.Reply("")
        is Reading.Refusal -> {
            trace += "table" to "${spec.table}: not held"
            RecordsEngine.Reply(r.text, refused = true)
        }
        is Reading.Plan -> {
            trace += "table" to spec.table
            trace += "template" to "table_" + r.shape.name.lowercase()
            RecordsEngine.Reply(run(r, trace))
        }
    }

    // --- reading the question ---------------------------------------------

    /** The question as words, with a note of which ones have been explained. */
    private class Words(text: String) {
        val all: List<String> = TOKEN.findAll(text).map { it.value }.toList()
        private val stems = all.map(::stem)
        val explained = BooleanArray(all.size)

        /** Where [phrase] occurs, skipping an article the question put inside
         * it: "value of all the stock" is "value of stock". */
        private fun match(phrase: List<String>, from: Int, free: Boolean): IntRange? {
            for (i in from..all.size - phrase.size) {
                var at = i
                var ok = true
                for ((j, p) in phrase.withIndex()) {
                    while (j > 0 && at < all.size && stems[at] != p && all[at] in GAP) at++
                    if (at >= all.size || stems[at] != p || (free && explained[at])) { ok = false; break }
                    at++
                }
                if (ok) return i until at
            }
            return null
        }

        fun find(phrase: String, free: Boolean = true): IntRange? = parts(phrase)?.let { match(it, 0, free) }

        fun claim(at: IntRange) = at.forEach { explained[it] = true }

        /** Claims every occurrence of [phrase] and says where they were. */
        fun take(phrase: String): List<IntRange> {
            val p = parts(phrase) ?: return emptyList()
            val out = ArrayList<IntRange>()
            while (true) {
                val at = match(p, 0, true) ?: return out
                claim(at)
                out += at
            }
        }

        fun has(vararg phrases: String): Boolean = phrases.any { find(it, free = false) != null }

        /** The word before [at], over any article: "in the warehouse" is "in". */
        fun before(at: Int): String? {
            var i = at - 1
            while (i >= 0 && all[i] in ARTICLES) i--
            return all.getOrNull(i)
        }

        fun prefix(at: Int, vararg words: String): Boolean =
            words.isNotEmpty() && at >= words.size && words.indices.all { all[at - words.size + it] == words[it] }

        companion object {
            val TOKEN = Regex("""\d+(?:\.\d+)?(?![a-z0-9])|[a-z0-9]+""")
            val ARTICLES = setOf("the", "a", "an", "our", "your", "its", "their", "his", "her", "my")
            val GAP = ARTICLES + setOf("all", "this", "that", "these", "those", "is", "are")

            /** "pumps" and "pump" are one word. "3s" and "is" are left alone. */
            fun stem(w: String): String =
                if (w.length > 3 && w.endsWith("s") && !w.endsWith("ss")) w.dropLast(1) else w

            fun parts(phrase: String): List<String>? {
                val t = tokens(phrase)
                return (if (t.size > 1) t.filter { it !in ARTICLES } else t).map(::stem).takeIf { it.isNotEmpty() }
            }

            fun tokens(s: String): List<String> = TOKEN.findAll(s.lowercase()).map { it.value }.toList()
        }
    }

    private fun tokens(s: String) = Words.tokens(s)

    private fun longestFirst(phrases: List<String>) = phrases.sortedByDescending { it.length }

    private val codes: List<String> by lazy {
        spec.texts.filter { it.type == Type.CODE }.flatMap { values.getValue(it) }
    }

    private fun bare(code: String) = code.lowercase().filter(Char::isLetterOrDigit)

    /**
     * One spelling for things people write several ways: "JP 202" and "jp-202",
     * "Dhara100", "Rs.50,000", "50k", "top three".
     */
    private fun normalise(query: String): String {
        var q = query.lowercase().replace("₹", " rs ").replace(Regex("[’‘`]"), "'")
            .replace("&", " and ").replace(Regex("""(?<=\d),(?=\d)"""), "")
            .replace(Regex("""\brs\.?\s*(?=\d)"""), " rs ").replace("/-", " ")
            .replace(Regex("""\bno\.?s?\s+of\b"""), "number of")
        // Codes lose their punctuation, and so does anything shaped like one,
        // so that a code this table lacks can be refused by name.
        codes.mapNotNull { Regex("""^([a-z]+)\d+$""").find(bare(it))?.groupValues?.get(1) }.distinct()
            .forEach { head -> q = q.replace(Regex("""\b$head[\s\-_/]*(\d+)\b"""), "$head$1") }
        codes.forEach { c ->
            val loose = tokens(c).joinToString("""[\s\-_/]*""") { Regex.escape(it) }
            q = q.replace(Regex("""\b$loose\b"""), bare(c))
        }
        val names = spec.texts.filter { it.type == Type.NAME }.flatMap { values.getValue(it) }.map { tokens(it) }
        q = GLUED.replace(q) { m ->
            val (word, digits) = m.destructured
            if (names.any { n -> n.zipWithNext().any { it.first == word && it.second[0].isDigit() } }) "$word $digits"
            else m.value
        }
        q = Regex("""(?<![\w.])(\d+(?:\.\d+)?)\s*([a-z]+)\b""").replace(q) { m ->
            SCALE[m.groupValues[2]]?.let { grouped(m.groupValues[1].toDouble() * it).replace(",", "") } ?: m.value
        }
        q = q.replace(Regex("""\b(?:cheaper|less expensive|less costly) than\b"""), "price less than")
            .replace(Regex("""\b(?:costlier|dearer|pricier|more expensive|more costly) than\b"""), "price more than")
            .takeIf { money != null } ?: q
        return Regex("""\b[a-z]+\b""").replace(q) { m ->
            SHORTHAND[m.value] ?: DIGITS.indexOf(m.value).takeIf { it >= 0 }?.let { "${it + 2}" } ?: m.value
        }
    }

    private val default get() = spec.numbers.first { it.default }
    private val money get() = spec.numbers.firstOrNull { it.prefix != null && !it.addsUp }

    private fun read(query: String): Reading? {
        // Hindi and Marathi words are words too, and none are in the table's
        // vocabulary. Skipping over them would answer whatever was left.
        if (FOREIGN_LETTER.containsMatchIn(query)) return null
        val q = normalise(query)
        val (reading, left) = read(Words(q), q)
        val odd = left.filter { t -> t.any(Char::isLetter) }.distinct()
        if (reading != null || odd.isEmpty() || odd.size > 3) return reading
        // Near spellings are tried only for words nothing explained, and only
        // when that explains every one of them.
        val fixes = odd.associateWith { respell(it, q) ?: return null }
        val fixed = Regex("""\b[a-z]+\b""").replace(q) { fixes[it.value] ?: it.value }
        return read(Words(fixed), fixed).first
    }

    /** The reading, or null and the words that were in the way. */
    private fun read(w: Words, q: String): Pair<Reading?, List<String>> {
        if (w.all.isEmpty()) return null to emptyList()
        val none = null to emptyList<String>()

        // Values first. A product called "Dhara 100" must not leave a stray 100
        // for the comparison step to pick up.
        var unknownName: String? = null
        val said = ArrayList<Mention>()
        for (c in spec.texts) {
            if (c.type == Type.NAME) {
                unknownName = names(w, c, said) ?: unknownName
            } else {
                val spoken = values.getValue(c).flatMap { v ->
                    (listOf(if (c.type == Type.CODE) bare(v) else v) + c.aliases[v].orEmpty()).map { it to v }
                }
                spoken.sortedByDescending { it.first.length }.forEach { (words, v) ->
                    w.take(words).forEach { said += Mention(c, v, listOf(v), it.first, it.last + 1) }
                }
            }
        }
        if (unknownName == null) {
            val heads = codes.map { bare(it).takeWhile(Char::isLetter) }.filter { it.isNotEmpty() }.distinct()
            unknownName = w.all.withIndex().firstOrNull { (i, t) ->
                !w.explained[i] && heads.any { t.startsWith(it) && t.length > it.length && t.drop(it.length).all(Char::isDigit) }
            }?.let { (i, t) -> w.claim(i..i); t.uppercase() }
        }
        said.sortBy { it.at }

        // The pack's own phrases, longest first so that "stock value" is not
        // read as "stock", nor "sold out" as a sale.
        val narrowed = ArrayList<Narrowing>()
        val conditionAt = ArrayList<IntRange>()
        val named = ArrayList<Pair<Column, IntRange>>()
        var missing: TableSpec.NotHeld? = null
        var pile = false
        val codeAsked = ArrayList<Pair<Column, IntRange>>()
        val steps = ArrayList<Pair<String, (List<IntRange>) -> Unit>>()
        spec.conditions.forEach { c ->
            c.words.forEach { p ->
                steps += p to { at ->
                    conditionAt += at
                    if (narrowed.none { it.label == c.label }) narrowed += Narrowing(null, c.sql, "", emptyList(), c.label)
                }
            }
        }
        spec.numbers.forEach { c ->
            c.words.forEach { p -> steps += p to { at -> at.forEach { named += c to it } } }
            c.rowWords.forEach { p -> if (w.has(p)) pile = true }
        }
        spec.texts.filter { it.type == Type.CODE }.forEach { c ->
            c.words.forEach { p -> steps += p to { at -> at.forEach { codeAsked += c to it } } }
        }
        spec.notHeld.forEach { n -> n.words.forEach { p -> steps += p to { _ -> missing = missing ?: n } } }
        spec.plain.forEach { p -> steps += p to { _ -> } }
        steps.sortedByDescending { it.first.length }.forEach { (p, found) ->
            w.take(p).takeIf { it.isNotEmpty() }?.let(found)
        }
        named.sortBy { it.second.first }

        // Groups first: "product line" is not a product.
        val groupAt = spec.groups.flatMap { g -> longestFirst(g.words).flatMap { p -> w.take(p).map { g to it } } }
        val itemAt = longestFirst(spec.item.words).flatMap { p -> w.take(p).map { p to it } }

        val bound = comparisons(w, named, said, narrowed) ?: return none
        val measured = named.map { it.first }.distinct()
        val thresholds = narrowed.mapNotNull { it.column }.toSet()

        // "No Dhara Quiet", "none in Nashik": the figure is nothing.
        if (narrowed.isEmpty() && (said.isNotEmpty() || itemAt.isNotEmpty())) {
            listOf("no", "none", "zero").forEach { z ->
                if (narrowed.isEmpty() && w.take(z).isNotEmpty()) {
                    narrowed += Narrowing(null, "${default.sql} = 0", "", emptyList(), "at zero ${default.label}")
                }
            }
        }

        val mentions = excluded(w, said)
        val kept = mentions.filter { !it.excluded }
        val namesItems = kept.any { it.column.type != Type.GROUP }
        val several = kept.groupBy { it.column }.filterValues { m -> m.map { it.label }.distinct().size > 1 }.keys
        val place = spec.places.firstOrNull()

        // Superlatives, each with the figure nearest after it.
        val supers = ArrayList<Triple<Int, Boolean, Column?>>()
        for ((words, high) in listOf(HIGHEST to true, LOWEST to false)) for (s in words) w.take(s).forEach { at ->
            val rich = s in MONEY_SUPERLATIVE || w.all.getOrNull(at.last + 1) in MONEY_ADJECTIVE
            supers += Triple(at.first, high, if (rich) money else null)
        }
        supers.sortBy { it.first }
        var limit: Int? = null
        var nth = 1
        if (supers.isNotEmpty()) {
            ORDINALS[w.all.getOrNull(supers[0].first - 1)]?.let { nth = it; w.claim(supers[0].first - 1 until supers[0].first) }
            val at = supers[0].first
            limit = listOf(at + 1, at - 1, at + 2).firstNotNullOfOrNull { i ->
                w.all.getOrNull(i)?.takeIf { !w.explained[i] }?.toIntOrNull()?.takeIf { it in 1..50 }?.also { w.claim(i..i) }
            }
        }

        // Comparatives need two things to compare, or they are not understood.
        var compares = false
        var amount = false
        if (several.isNotEmpty()) {
            (HIGHER + LOWER + COMPARE).forEach { c ->
                w.take(c).forEach { at ->
                    compares = true
                    if (c in AMOUNT) amount = true
                    if (c in MONEY_COMPARATIVE) money?.let { named += it to at }
                }
            }
            w.take("than"); w.take("between"); w.take("by how much")
        }

        // "All three warehouses": a number that only says how many there are.
        w.all.indices.filter { !w.explained[it] }.forEach { i ->
            val n = w.all[i].toIntOrNull() ?: return@forEach
            val noun = groupAt.firstOrNull { it.second.first == i + 1 }?.first
                ?: spec.itemColumn.takeIf { itemAt.any { it.second.first == i + 1 } } ?: return@forEach
            if (values.getValue(noun).size == n) w.claim(i..i)
        }
        w.take("or not")
        val everywhere = w.take("everywhere").isNotEmpty() ||
            groupAt.any { (g, at) -> g.place && w.before(at.first).let { it == "every" || it == "all" } }

        val left = w.all.indices.filter { !w.explained[it] && !isPlain(w.all[it]) }.map { w.all[it] }

        // --- what kind of question ---

        val count = w.has("how many", "number of", "count of", "count")
        val howMuch = w.has("how much") && namesItems && measured.isEmpty() && !amount
        val places = groupAt.filter { it.first.place }
        fun asked(at: Int) = w.prefix(at, "which") || w.prefix(at, "what") || w.prefix(at, "whichever")
        val whichItem = itemAt.any { asked(it.second.first) } || w.has("which of")
        val where = w.has("where")
        val whichGroup = groupAt.firstOrNull { asked(it.second.first) }?.first
        val eachGroup = groupAt.firstOrNull { (_, at) ->
            listOf("each", "every", "per", "by", "of each").any { w.before(at.first) == it.substringAfterLast(' ') } ||
                w.all.getOrNull(at.last + 1) == "wise"
        }?.first
        val eachItem = itemAt.any { w.before(it.second.first) in setOf("each", "every", "per", "by") } ||
            itemAt.any { w.all.getOrNull(it.second.last + 1) == "wise" }
        val countsGroup = groupAt.firstOrNull { (_, at) ->
            listOf("how many", "how many different", "number of", "number of different").any {
                w.prefix(at.first, *it.split(' ').toTypedArray())
            }
        }?.first
        val kinds = w.has("different", "distinct", "type", "kind", "variety", "varieties", "make", "makes", "sell",
            "sells", "offer", "offers") || w.has("range")
        val countsItems = itemAt.any { (word, at) ->
            (word !in spec.item.unitWords || kinds) && w.all.subList(0, at.first).let { b ->
                b.takeLast(8).joinToString(" ").let { it.contains("how many") || it.contains("number of") } &&
                    // "How many Farm pumps": the group may stand between.
                    (maxOf(b.lastIndexOf("many"), b.lastIndexOf("of")) + 1 until at.first).all { i ->
                        said.any { i in it.at until it.end } || w.all[i] in KIND_WORDS
                    }
            }
        }

        val figure = measured.isNotEmpty() || narrowed.isNotEmpty() || compares && kept.isNotEmpty() && count
        val about = mentions.isNotEmpty() || itemAt.isNotEmpty() || groupAt.isNotEmpty()
        val codeGiven = kept.any { it.column.type == Type.CODE }
        val wantsText = ArrayList<Column>()
        if (namesItems || supers.isNotEmpty()) {
            wantsText += codeAsked.map { it.first }
            groupAt.filter { !it.first.place && it.first !in kept.map { m -> m.column } }.forEach { (g, at) ->
                if (g != eachGroup && w.before(at.first) != "by" && namesItems && supers.isEmpty()) wantsText += g
            }
        }
        val asksTable = figure || howMuch || ((count || supers.isNotEmpty()) && about) || wantsText.isNotEmpty() ||
            codeGiven || (codeAsked.isNotEmpty() && itemAt.isNotEmpty()) || (about && missing != null) ||
            (namesItems && (where || places.isNotEmpty() || kept.any { it.column.place })) ||
            (itemAt.isNotEmpty() && kept.any { it.column.place } && kept.any { !it.column.place }) ||
            (itemAt.isNotEmpty() && !namesItems && w.has(*LISTING)) ||
            (groupAt.isNotEmpty() && mentions.isEmpty() && (where || w.has(*LISTING)))
        if (!asksTable && unknownName == null) return null to left

        // The table holds what is, never why, who or how to.
        if (w.has("why", "whom", "whose") || w.has("who") && !(amount && w.has("who has", "who have", "who holds")) || w.all.indices.any { !conditionOrName(it, named, conditionAt) && w.all[it] == "when" }) return none
        if (!compares && w.has("how do", "how to", "how can", "how should", "how does", "how did", "how will")) return none

        // "How many Dhara 100 were sold in March": what is not held settles it,
        // whatever the rest says.
        val lacks = missing
        if (lacks != null && (left.isEmpty() || count && kept.any { m ->
                m.column.type != Type.GROUP && (w.prefix(m.at, "how", "many") || w.prefix(m.at, "number", "of"))
            })
        ) {
            return Reading.Refusal(
                "The ${spec.title} does not record ${lacks.label}, so it cannot answer that."
            ) to emptyList()
        }
        // "How many are in Mumbai" is a fair question with a true answer: this
        // table has no Mumbai. Only when the place is the one unknown word.
        if (left.size == 1 && place != null && left[0].none(Char::isDigit) && left[0] !in CONFUSING &&
            respell(left[0], q) == null && (itemAt.isNotEmpty() || mentions.isNotEmpty() || measured.isNotEmpty()) &&
            (w.has("in ${left[0]}", "at ${left[0]}", "from ${left[0]}") ||
                (figure && places.any { w.all.getOrNull(it.second.first - 1) == left[0] }) ||
                w.all.indexOf(left[0]).let { i ->
                    // "Nashik and Pune": listed beside a place that is here.
                    (w.all.getOrNull(i - 1) in LISTED && kept.any { it.column.place && it.end == i - 1 }) ||
                        (w.all.getOrNull(i + 1) in LISTED && kept.any { it.column.place && it.at == i + 2 })
                })
        ) {
            return Reading.Refusal(
                "The ${spec.title} has no \"${left[0]}\". Its ${place.many} are ${sentence(values.getValue(place))}."
            ) to emptyList()
        }
        if (left.isNotEmpty()) return null to left
        unknownName?.let { name ->
            if (!asksTable && !count) return none
            val close = kept.filter { it.column.type == Type.NAME }.flatMap { it.values }.distinct()
            return Reading.Refusal(
                if (close.isEmpty()) "The ${spec.title} has no \"$name\"."
                else "The ${spec.title} has no \"$name\". The closest it has: ${sentence(close)}."
            ) to emptyList()
        }

        // Said, not dropped: the documents would find something about reorder
        // levels in general, and the other half would carry it along.
        val whatOf = if (named.isEmpty() || narrowed.isNotEmpty() || scopeNamed(w)) none
        else Reading.Refusal(
            "Which ${spec.item.one} do you mean? The ${spec.title} has " +
                "${sentence(values.getValue(spec.itemColumn))}."
        ) to emptyList()

        // The biggest pump is not the one with the most in stock.
        if (measured.isEmpty() && !howMuch && supers.any { w.all[it.first] in SIZE }) return none

        // Half a question has lost what it was about: "and how many do we have
        // in Nashik" would be answered with everything in Nashik.
        val subject = namesItems || itemAt.isNotEmpty() || codeAsked.isNotEmpty()
        if (!subject) {
            val whole = w.has("total", "overall", "altogether", "all", "whole", "entire", "our", "in all", "combined") ||
                scopeNamed(w)
            val spoken = named.any { (c, at) -> at.count { w.all[it] !in HAVING } > 0 && c.addsUp }
            if (w.has("how many are", "how many do", "how many is", "how many there", "how many in", "how many at",
                    "how much is", "how much do", "how much does", "how much in") && countsGroup == null && !spoken &&
                kept.none { it.column.type == Type.GROUP && !it.column.place }) return whatOf
            if (supers.isNotEmpty() && measured.isEmpty()) return none
            if (narrowed.isEmpty() && supers.isEmpty() && measured.isNotEmpty() && groupAt.isEmpty() &&
                (mentions.isEmpty() && !whole || measured.any { !it.addsUp } && mentions.isEmpty())) return whatOf
        }
        val firstSubject = (kept.filter { !it.column.place }.map { it.at } + itemAt.map { it.second.first } +
            groupAt.map { it.second.first } + w.all.indices.filter { w.all[it] in ANYTHING }).minOrNull() ?: w.all.size
        if (w.all.indices.any { i -> w.all[i] in PRONOUNS && i < firstSubject && !w.explained[i] }) return whatOf

        // --- the plan ---

        val free = measured.filter { it !in bound }
        val ranks = supers.map { (at, high, rich) ->
            val after = named.filter { it.first !in bound && it.second.first > at }.map { it.first }
            Rank(high, rich ?: after.firstOrNull() ?: free.lastOrNull() ?: measured.firstOrNull() ?: default)
        }.distinctBy { it.high to it.measure }
        if (ranks.size > 2) return none

        // "How much stock value do we have" names one figure, not two.
        val all = named.filter { (c, at) ->
            count || c != default || at.any { w.all[it] !in HAVING } || named.none { it.first != default && it.first.addsUp }
        }.map { it.first }.distinct()
        val measures = when {
            ranks.isNotEmpty() -> ranks.map { it.measure } + free +
                listOf(default).filter { count && narrowed.isEmpty() }
            // "How many Megha 750, and what is its reorder level" is two figures.
            all.any { it !in bound } -> listOf(default).filter {
                narrowed.isEmpty() && kept.any { w.prefix(it.at, "how", "many") || w.prefix(it.at, "number", "of") }
            } + all.filter { it !in bound }
            all.isNotEmpty() && narrowed.isEmpty() -> all
            howMuch -> listOf(money ?: default)
            else -> emptyList()
        }.distinct()

        val wantsKinds = countsItems && measures.isEmpty()
        val average = w.has("average", "mean")
        val inStock = narrowed.isEmpty() && supers.isEmpty() && measures == listOf(default)
        if (everywhere && inStock && (whichItem || w.has("list", "show")) && !count) {
            narrowed += Narrowing(null, "${default.sql} > 0", "", emptyList(), "in stock")
        } else if (countsGroup != null && namesItems && narrowed.isEmpty() && (measures.isEmpty() || inStock)) {
            narrowed += Narrowing(null, "${default.sql} > 0", "", emptyList(), "in stock")
        }

        val rowNoun = { at: IntRange -> w.before(at.first).let { it == "one" || it == "single" || it == "any" } ||
            w.all.getOrNull(at.first - 1) == "a" }
        val itemAsked = whichItem || itemAt.any { (_, at) -> w.all.getOrNull(at.last + 1) in setOf("with", "has", "having") && !rowNoun(at) }
        val placeAsked = places.any { asked(it.second.first) || w.before(it.second.first) in setOf("which", "what") } || where
        val oneItem = kept.filter { it.column.type != Type.GROUP }.let { m -> m.size == 1 && m[0].values.size == 1 }
        val perRow = ranks.isNotEmpty() && ranks.all { it.measure.addsUp } && eachGroup == null && (
            pile || (itemAsked && placeAsked && !oneItem) ||
                (itemAsked && places.any { rowNoun(it.second) }) ||
                ((placeAsked || places.any { rowNoun(it.second) }) && itemAt.any { rowNoun(it.second) }))

        // A bare "the warehouse with the most" is what is being ranked; "in the
        // warehouse" and "across warehouses" only say where to look.
        val ranked = if (ranks.isEmpty()) null else groupAt.firstOrNull { (_, at) ->
            !itemAsked && w.before(at.first) !in setOf("in", "at", "across", "from", "any", "one", "single", "all", "of", "over")
        }?.first
        val by = when {
            eachGroup != null -> eachGroup
            whichGroup != null && !(whichGroup in wantsText && ranks.isEmpty()) && !(itemAsked && ranks.isNotEmpty()) -> whichGroup
            ranked != null -> ranked
            countsGroup != null -> countsGroup
            where && place != null && !(ranks.isNotEmpty() && (itemAsked || itemAt.isNotEmpty() && !namesItems)) -> place
            several.any { it.type == Type.GROUP } && !(itemAsked && ranks.isNotEmpty()) -> several.first { it.type == Type.GROUP }
            ranks.isNotEmpty() && oneItem && ranks[0].measure.addsUp -> place
            measures.isEmpty() && itemAt.isEmpty() && mentions.isEmpty() -> groupAt.firstOrNull()?.first
            else -> null
        }?.takeIf { g -> kept.none { it.column == g } || g in several }

        val shape = when {
            ranks.isNotEmpty() -> Shape.RANK
            compares && !average && narrowed.isEmpty() -> Shape.COMPARE
            average -> Shape.AVERAGE
            narrowed.isNotEmpty() -> Shape.LIST
            countsGroup != null && !namesItems && (measures.isEmpty() ||
                measures == listOf(default) && named.all { (_, at) -> at.all { w.all[it] in HAVING } }) -> Shape.COUNT_GROUPS
            measures.isEmpty() && groupAt.isNotEmpty() && itemAt.isEmpty() && mentions.isEmpty() && (where || w.has(*LISTING)) ->
                Shape.COUNT_GROUPS
            wantsKinds && !namesItems -> Shape.COUNT_ITEMS
            measures.isEmpty() && (codeGiven || wantsText.isNotEmpty()) && !count && !where && eachGroup == null &&
                places.isEmpty() -> Shape.LOOKUP
            count || w.has("total", "altogether", "in all", "how much") -> Shape.TOTAL
            else -> Shape.LIST
        }
        if (compares && shape == Shape.COMPARE && measures.isEmpty() && !count && !amount) return none
        // Averaging a rank of totals is not one of the shapes here.
        if (average && ranks.any { it.measure.addsUp }) return none

        val lists = shape == Shape.LIST && narrowed.isEmpty() && !namesItems && measures.isEmpty() &&
            codeAsked.isEmpty() && by == null && (kept.none { it.column.place } || w.has(*LISTING))
        val plan = Reading.Plan(
            shape,
            when {
                measures.isNotEmpty() -> measures
                shape in setOf(Shape.COUNT_ITEMS, Shape.COUNT_GROUPS, Shape.LOOKUP) || lists || narrowed.isNotEmpty() ||
                    codeAsked.isNotEmpty() && !namesItems -> emptyList()
                else -> listOf(default)
            },
            ranks, mentions, narrowed,
            (wantsText + codeAsked.map { it.first }).distinct(),
            by, eachItem,
            bestInEach = ranks.isNotEmpty() && eachGroup != null && itemAt.isNotEmpty() && !oneItem,
            perRow = perRow,
            rowLevel = places.any { asked(it.second.first) || rowNoun(it.second) } && countsGroup == null &&
                (by == null || !by.place || itemAt.any { rowNoun(it.second) }) || w.has("anywhere", "somewhere") || pile,
            everywhere = everywhere && narrowed.isNotEmpty(),
            kindsToo = ranks.size == 1 && measured.isEmpty() && by != null && !by.place &&
                itemAt.any { it.first !in spec.item.unitWords },
            limit = limit, nth = nth,
        )
        // Two filters that no row satisfies were not meant together.
        if (mentions.isNotEmpty() && rowCount(plan) == 0) return none
        return plan to emptyList()
    }

    private fun scopeNamed(w: Words) = w.all.any { scope.isOwn(it) } || w.has("company")

    private fun conditionOrName(i: Int, named: List<Pair<Column, IntRange>>, conditions: List<IntRange>) =
        named.any { i in it.second } || conditions.any { i in it }

    private fun rowCount(p: Reading.Plan): Int {
        val (sql, binds) = where(p.mentions, emptyList())
        return query("SELECT '', COUNT(*) FROM ${spec.table}$sql", binds).first().value.toInt()
    }

    /**
     * Finds every value of a name column, and claims its words. Returns a name
     * the question used that the table does not have.
     */
    private fun names(w: Words, c: Column, out: MutableList<Mention>): String? {
        val names = values.getValue(c)
        val parts = names.associateWith { n -> tokens(n).map(Words::stem) }
        var unknown: String? = null
        var i = 0
        while (i < w.all.size) {
            val run = longestNameAt(w, i, names)
            if (run == null) { i++; continue }
            val (length, found) = run
            val whole = found.any { parts.getValue(it).size == length }
            val hits = if (whole) found.filter { parts.getValue(it).size == length } else found
            val next = w.all.getOrNull(i + length)
            // "Dhara 900" shares a first word with three real products, and so
            // does "Khet Slurry". Counting those three would answer a different
            // question.
            if (!whole && next != null && (next.any(Char::isDigit) ||
                    names.any { n -> parts.getValue(n).drop(1).contains(Words.stem(next)) })
            ) {
                unknown = w.all.subList(i, i + length + 1).joinToString(" ")
                w.claim(i + length..i + length)
            }
            out += Mention(c, if (whole) hits[0] else hits.first().split(' ').take(length).joinToString(" "), hits, i, i + length)
            w.claim(i until i + length)
            i += length
        }
        // The rest of a name on its own: "slurry pump", "Khet 300 and 500",
        // "khet pumps 500".
        for (at in w.all.indices) {
            if (w.explained[at]) continue
            val word = Words.stem(w.all[at])
            val fits = names.filter { n -> parts.getValue(n).drop(1).contains(word) }
            if (fits.isEmpty()) continue
            val before = out.filter { it.column == c && it.end <= at }.maxByOrNull { it.end }
            val between = before?.let { w.all.subList(it.end, at) }
            val family = before?.let { b -> fits.filter { n -> parts.getValue(n)[0] == Words.stem(tokens(b.values[0])[0]) } }.orEmpty()
            val nouns = spec.item.words
            if (before != null && family.size == 1 && between!!.all { it in nouns } && before.values.size > 1) {
                out.remove(before)
                out += Mention(c, family[0], family, before.at, at + 1)
            } else if (family.size == 1 && between!!.isNotEmpty() && between.all { it in CONNECTORS || it in nouns }) {
                out += Mention(c, family[0], family, at, at + 1)
            } else if (fits.size == 1 && word.none(Char::isDigit)) {
                out += Mention(c, fits[0], fits, at, at + 1)
            } else continue
            w.claim(at..at)
        }
        return unknown
    }

    /**
     * The longest run of words at [at] that begins a value, and every value it
     * begins: "Dhara" is three products, "Dhara 100" is one.
     */
    private fun longestNameAt(w: Words, at: Int, names: List<String>): Pair<Int, List<String>>? {
        val runs = names.map { name ->
            val t = tokens(name)
            name to t.indices.takeWhile { i ->
                at + i < w.all.size && !w.explained[at + i] &&
                    Words.stem(w.all[at + i]) == Words.stem(t[i])
            }.size
        }
        val best = runs.maxOfOrNull { it.second } ?: 0
        if (best == 0) return null
        return best to runs.filter { it.second == best }.map { it.first }
    }

    /** Marks what the question left out: "except Nashik", "outside Nagpur". */
    private fun excluded(w: Words, said: List<Mention>): List<Mention> {
        val until = HashMap<Int, Boolean>()
        for (p in EXCEPT) {
            val n = tokens(p).size
            for (i in 0..w.all.size - n) {
                if ((0 until n).any { w.explained[i + it] || w.all[i + it] != tokens(p)[it] }) continue
                var next = i + n
                while (w.all.getOrNull(next).let { it in Words.ARTICLES || it == "in" || it == "at" }) next++
                if (said.none { it.at == next }) continue
                w.claim(i until next)
                until[next] = true
            }
        }
        if (until.isEmpty()) return said
        var on = false
        var end = -1
        return said.map { m ->
            on = until[m.at] == true || on && w.all.subList(end.coerceAtMost(m.at), m.at).let { b -> b.isNotEmpty() && b.all { it == "and" || it == "or" } }
            end = m.end
            if (on) Mention(m.column, m.label, m.values, m.at, m.end, excluded = true) else m
        }
    }

    /**
     * Reads "above 50,000", "between 10 and 20", "100 or more" and "cheaper
     * than Khet 300" into [out]. Returns the columns they were about, or null
     * when one of them compares something this table cannot.
     */
    private fun comparisons(
        w: Words, named: List<Pair<Column, IntRange>>, said: MutableList<Mention>, out: MutableList<Narrowing>,
    ): Set<Column>? {
        val bound = HashSet<Column>()
        val starts = ArrayList<Int>()

        fun number(i: Int): Double? =
            w.all.getOrNull(i)?.takeIf { !w.explained[i] }?.toDoubleOrNull()

        /** The figure a comparison is about: the unit written after it, the
         * column named before it, the one named after, or the one whose range
         * the number falls in. */
        fun column(at: Int, valueAt: Int, value: Double, rupees: Boolean): Column? {
            val after = w.all.getOrNull(valueAt + 1)
            val unit = named.firstOrNull { it.second.first == valueAt + 1 && it.first.prefix == null }?.first
            val since = starts.filter { it < at }.maxOrNull() ?: -1
            val near = named.lastOrNull { it.second.last in (since + 1) until at }?.first
                ?: named.firstOrNull { it.second.first > valueAt }?.first
            return when {
                rupees || after in CURRENCY -> near?.takeIf { it.prefix != null }
                    ?: named.firstOrNull { it.first.prefix != null }?.first ?: money
                unit != null -> unit
                after != null && (spec.groups.any { g -> g.words.any { Words.stem(it) == Words.stem(after) } } ||
                    (spec.item.words - spec.item.unitWords.toSet()).any { Words.stem(it) == Words.stem(after) }) -> null
                near != null && (near == named.lastOrNull { it.second.last < at }?.first || value <= largest.getValue(near)) -> near
                value <= largest.getValue(default) -> default
                else -> money?.takeIf { value <= largest.getValue(it) * 10 && value > largest.getValue(default) * 10 } ?: default
            }
        }

        fun valueAt(i: Int): Pair<Int, Boolean>? {
            val rupees = w.all.getOrNull(i) in CURRENCY
            val at = if (rupees) i + 1 else i
            return if (number(at) != null) at to rupees else null
        }

        w.find("between")?.let { b ->
            val (one, rs) = valueAt(b.last + 1) ?: return@let
            val (two, rs2) = valueAt(one + 2 + if (w.all.getOrNull(one + 1) in CURRENCY) 1 else 0) ?: return@let
            val c = column(b.first, two, number(two)!!, rs || rs2) ?: return null
            val low = number(one)!!
            val high = number(two)!!
            out += Narrowing(c, "BETWEEN ? AND ?", "", listOf(low, high), "with ${c.label} between ${figure(c, low)} and ${figure(c, high)}")
            w.claim(b.first..two)
            bound += c
            starts += two
        }
        for ((phrase, op, said1) in COMPARATORS) {
            var from = w.find(phrase)
            while (from != null) {
                val at = from
                val value = valueAt(at.last + 1)
                val named1 = said.firstOrNull { it.at == at.last + 1 && it.values.size == 1 && it.column.type != Type.GROUP }
                if (value != null) {
                    val (i, rupees) = value
                    val v = number(i)!!
                    val c = column(at.first, i, v, rupees) ?: return null
                    w.claim(at.first..i)
                    out += Narrowing(c, "$op ?", op, listOf(v), "with ${c.label} $said1 ${figure(c, v)}")
                    bound += c
                    starts += i
                } else if (named1 != null && said.none { it !== named1 && it.column == named1.column } &&
                    named.isNotEmpty() && named.none { it.first.addsUp } && op != "="
                ) {
                    // "Cheaper than Khet 300": its price is the figure.
                    val c = named.last { it.second.last < at.first || named.size == 1 }.first
                    val v = query("SELECT '', MAX(${c.sql}) FROM ${spec.table} WHERE ${named1.column.name} = ?", named1.values).first().value
                    w.claim(at)
                    said.remove(named1)
                    out += Narrowing(c, "$op ?", op, listOf(v), "with ${c.label} $said1 ${figure(c, v)}, the ${c.label} of ${named1.label}")
                    bound += c
                    starts += named1.at
                } else {
                    // A comparator with nothing to compare against is a word
                    // this class did not understand.
                    break
                }
                from = w.find(phrase)
            }
        }
        for (i in w.all.indices) {
            val v = number(i) ?: continue
            val step = if (w.all.getOrNull(i + 1) in CURRENCY || named.any { it.second.first == i + 1 }) 2 else 1
            val (op, words) = AFTER[w.all.getOrNull(i + step + 1)] ?: continue
            if (w.all.getOrNull(i + step) !in setOf("and", "or") || w.explained[i + step + 1]) continue
            val rupees = w.all.getOrNull(i - 1) in CURRENCY
            val c = column(i, i, v, rupees) ?: return null
            w.claim(i..i + step + 1)
            out += Narrowing(c, "$op ?", op, listOf(v), "with ${c.label} $words ${figure(c, v)}")
            bound += c
        }
        return bound
    }

    private fun isPlain(word: String): Boolean =
        word in PLAIN || AnswerCheck.isFiller(word) || scope.isOwn(word)

    // --- near spellings --------------------------------------------------

    /** Every word this table explains, and whether it names something in it. */
    private val vocabulary: Map<String, Boolean> by lazy {
        val out = HashMap<String, Boolean>()
        val own = spec.item.words + spec.columns.flatMap { it.words + it.rowWords + it.aliases.values.flatten() } +
            spec.conditions.flatMap { it.words } + spec.plain + HIGHEST + LOWEST + PLAIN + LISTING + "where"
        own.flatMap(::tokens).forEach { out[it] = false }
        spec.texts.filter { it.type != Type.CODE }
            .forEach { c -> values.getValue(c).flatMap(::tokens).forEach { out[it] = c.type == Type.NAME } }
        out.filterKeys { k -> k.all(Char::isLetter) }
    }

    /**
     * The one word in the table's vocabulary that [word] is a slip of: a letter
     * dropped, doubled or swapped with its neighbour. One letter typed for
     * another is only believed in a product's name, since "valve" is a word and
     * not a misspelt "value", and Nagaur is a city and not a misspelt Nagpur.
     */
    private fun respell(word: String, question: String): String? {
        if (word.length < 4 || !word.all(Char::isLetter)) return null
        val names = spec.texts.filter { it.type == Type.NAME }.flatMap { values.getValue(it) }
            .map { tokens(it).joinToString(" ") }
        // "Khat 300" and "dhara quite": the rest of the name is right there.
        names.flatMap(::tokens).distinct().filter { it.all(Char::isLetter) && slip(word, it, true) }.filter { t ->
            val fixed = question.replace(Regex("""\b$word\b"""), t)
            names.any { t in tokens(it) && Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(fixed) }
        }.singleOrNull()?.let { return it }
        return vocabulary.filter { (k, isName) -> k.length >= 5 && k[0] == word[0] && slip(word, k, isName) }
            .keys.groupBy(Words::stem).values.singleOrNull()?.first()
    }

    /** One edit apart: an extra, missing or swapped letter, or with [any] a
     * different one. */
    private fun slip(a: String, b: String, any: Boolean): Boolean {
        if (a == b || abs(a.length - b.length) > 1) return false
        val i = a.zip(b).takeWhile { it.first == it.second }.size
        if (a.length != b.length) {
            val (long, short) = if (a.length > b.length) a to b else b to a
            return long.drop(i + 1) == short.drop(i)
        }
        if (any && a.drop(i + 1) == b.drop(i + 1)) return true
        return i + 1 < a.length && a[i] == b[i + 1] && a[i + 1] == b[i] && a.drop(i + 2) == b.drop(i + 2)
    }

    // --- answering --------------------------------------------------------

    private class Row(val name: String, val value: Double)

    private fun query(sql: String, binds: List<Any>): List<Row> = db.conn.query(sql, { st ->
        binds.forEachIndexed { i, b ->
            if (b is Double) st.bindDouble(i + 1, b) else st.bindText(i + 1, b.toString())
        }
    }) { Row(it.getText(0), if (it.isNull(1)) 0.0 else it.getDouble(1)) }

    /** The WHERE clause for these, or an empty one, and what it binds. */
    private fun where(mentions: List<Mention>, narrowed: List<Narrowing>): Pair<String, List<Any>> {
        val conds = ArrayList<String>()
        val binds = ArrayList<Any>()
        // A code and a name for one item each narrow it: they are the same
        // column of facts, so "JP-202 or Khet 300" is either.
        mentions.filter { !it.excluded }.groupBy { it.column }.let { byColumn ->
            val (items, groups) = byColumn.entries.partition { it.key.type != Type.GROUP }
            if (items.isNotEmpty()) conds += items.joinToString(" OR ", "(", ")") { (c, m) -> isIn(c, m, binds) }
            groups.forEach { (c, m) -> conds += isIn(c, m, binds) }
        }
        mentions.filter { it.excluded }.forEach { conds += "NOT " + isIn(it.column, listOf(it), binds) }
        narrowed.forEach { n ->
            conds += if (n.column == null) n.sql else "${n.column.sql} ${n.sql}"
            binds.addAll(n.binds)
        }
        return (if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")) to binds
    }

    private fun isIn(c: Column, m: List<Mention>, binds: MutableList<Any>): String {
        val v = m.flatMap { it.values }.distinct()
        binds.addAll(v)
        return "${c.name} IN (${v.joinToString(",") { "?" }})"
    }

    /** " of Dhara 100 in Nashik", from what the question named. */
    private fun scopeText(mentions: List<Mention>, leaveOut: Column? = null): String = buildString {
        val on = mentions.filter { it.column != leaveOut }
        val (out, kept) = on.partition { it.excluded }
        val items = kept.filter { it.column.type != Type.GROUP }.flatMap { m ->
            if (m.column.type == Type.CODE) m.values.map { "${itemOf(m.column, it)} ($it)" } else m.values
        }.distinct()
        if (items.isNotEmpty()) append(" of ").append(sentence(items))
        kept.filter { it.column.type == Type.GROUP && !it.column.place }.groupBy { it.column }.forEach { (c, m) ->
            val v = m.flatMap { it.values }.distinct()
            append(" in the ").append(sentence(v)).append(' ').append(if (v.size == 1) c.one else c.many)
        }
        kept.filter { it.column.place }.takeIf { it.isNotEmpty() }
            ?.let { append(" in ").append(sentence(it.flatMap { m -> m.values }.distinct())) }
        if (out.isNotEmpty()) append(" excluding ").append(sentence(out.flatMap { it.values }.distinct()))
    }

    private fun itemOf(code: Column, value: String): String =
        query("SELECT ${spec.item.column}, 0 FROM ${spec.table} WHERE ${code.name} = ? LIMIT 1", listOf(value))
            .firstOrNull()?.name ?: value

    private fun run(p0: Reading.Plan, trace: MutableList<Pair<String, String>>): String {
        fun rows(sql: String, binds: List<Any>): List<Row> {
            trace += "debug_sql" to sql
            return query(sql, binds)
        }

        val item = spec.item.column
        val (sql, binds) = where(p0.mentions, if (p0.shape == Shape.LIST) emptyList() else atItemLevel(p0))
        fun per(key: String, c: Column, high: Boolean = true) = rows(
            "SELECT $key, ${agg(c, high)} FROM ${spec.table}$sql GROUP BY $key ORDER BY $key", binds,
        )
        val m = p0.measure
        val scopeText = scopeText(p0.mentions) +
            if (p0.shape == Shape.LIST || p0.narrowed.isEmpty()) ""
            else ", among ${spec.item.many} " + p0.narrowed.joinToString(" and ") { it.label }
        val source = "\n\nFrom the ${spec.title}."
        val nothing = "Nothing in the ${spec.title} matches that."

        val body: String = when (p0.shape) {
            Shape.COUNT_GROUPS -> {
                val g = p0.by ?: spec.groups.first()
                val found = rows("SELECT ${g.name}, COUNT(*) FROM ${spec.table}$sql GROUP BY ${g.name} ORDER BY ${g.name}", binds)
                "There are ${found.size} ${g.many}: ${sentence(found.map { it.name })}."
            }
            Shape.COUNT_ITEMS -> {
                val g = p0.by
                if (g != null) {
                    rows("SELECT ${g.name}, COUNT(DISTINCT $item) FROM ${spec.table}$sql GROUP BY ${g.name} ORDER BY ${g.name}", binds)
                        .joinToString("\n", "The number of ${spec.item.many} in each ${g.one}:\n") { "- ${it.name}: ${grouped(it.value)}" }
                } else {
                    val found = rows("SELECT $item, COUNT(*) FROM ${spec.table}$sql GROUP BY $item ORDER BY $item", binds)
                    "There ${if (found.size == 1) "is" else "are"} ${found.size} ${if (found.size == 1) spec.item.one else spec.item.many}$scopeText: " +
                        "${sentence(found.map { it.name })}."
                }
            }
            Shape.LOOKUP -> lookup(p0, sql, binds, trace)
            Shape.RANK -> ranking(p0, sql, binds, scopeText, trace)
            Shape.COMPARE -> p0.measures.joinToString("\n\n") { compare(p0, it, trace) }
            Shape.AVERAGE -> p0.measures.joinToString("\n\n") { average(p0, it, sql, binds, scopeText, trace) }
            Shape.TOTAL -> named(p0, sql, binds, trace) + p0.measures.joinToString("\n\n") { totals(p0, it, scopeText, ::per) }
            Shape.LIST -> when {
                p0.narrowed.isNotEmpty() -> narrowed(p0, trace)
                m == null && p0.asked.isNotEmpty() -> lookup(p0, sql, binds, trace)
                m == null -> {
                    val found = rows("SELECT $item, COUNT(*) FROM ${spec.table}$sql GROUP BY $item ORDER BY $item", binds)
                    if (found.isEmpty()) nothing
                    else "The ${spec.title} has ${found.size} ${if (found.size == 1) spec.item.one else spec.item.many}" +
                        "$scopeText: ${sentence(found.map { it.name })}."
                }
                else -> named(p0, sql, binds, trace) + p0.measures.joinToString("\n\n") { totals(p0, it, scopeText, ::per) }
            }
        }
        return body + source
    }

    private fun agg(c: Column, high: Boolean = true) =
        (if (c.addsUp) "SUM" else if (high) "MAX" else "MIN") + "(${c.sql})"

    /**
     * Conditions, with a figure that adds up judged on the item's total:
     * "the cheapest pump with more than 100 units" is about all its units.
     */
    private fun atItemLevel(p: Reading.Plan): List<Narrowing> = p.narrowed.map { n ->
        if (n.column == null || !n.column.addsUp || p.rowLevel) return@map n
        val (sql, binds) = where(p.mentions, emptyList())
        val found = query("SELECT ${spec.item.column}, ${agg(n.column)} FROM ${spec.table}$sql GROUP BY ${spec.item.column} " +
            "HAVING ${agg(n.column)} ${n.sql}", binds + n.binds).map { it.name }
        // Names come from the table itself, and are quoted all the same.
        Narrowing(null, "${spec.item.column} IN (${found.joinToString(",") { "'" + it.replace("'", "''") + "'" }})", "", emptyList(), n.label)
    }

    /** "JP-202 is Khet 500, in the Farm category." */
    private fun named(p: Reading.Plan, sql: String, binds: List<Any>, trace: MutableList<Pair<String, String>>): String =
        if (p.asked.isEmpty()) "" else lookup(p, sql, binds, trace, figures = false) + "\n\n"

    private fun lookup(
        p: Reading.Plan, sql: String, binds: List<Any>, trace: MutableList<Pair<String, String>>, figures: Boolean = true,
    ): String {
        val item = spec.item.column
        val code = p.on(spec.columns.firstOrNull { it.type == Type.CODE } ?: spec.itemColumn).isNotEmpty()
        val wanted = p.asked.ifEmpty { spec.columns.filter { it.type == Type.CODE } }
        val by = wanted.map { c ->
            val s = "SELECT $item, MIN(${c.name}) FROM ${spec.table}$sql GROUP BY $item ORDER BY $item"
            trace += "debug_sql" to s
            db.conn.query(s, { st -> binds.forEachIndexed { i, b -> if (b is Double) st.bindDouble(i + 1, b) else st.bindText(i + 1, b.toString()) } }) {
                it.getText(0) to it.getText(1)
            }.toMap()
        }
        val items = by.firstOrNull()?.keys.orEmpty()
        val lines = items.map { name ->
            if (code && p.asked.none { it.type != Type.CODE }) "${by[0][name]} is $name."
            else wanted.indices.joinToString(" ") { i ->
                val c = wanted[i]
                if (c.type == Type.CODE) "The ${c.one} of $name is ${by[i][name]}." else "$name is in the ${by[i][name]} ${c.one}."
            }
        }
        val extra = if (!figures || p.asked.isNotEmpty() || items.size != 1) "" else spec.numbers.joinToString("") { c ->
            "\n- ${c.label}: ${figure(c, query("SELECT '', ${agg(c)} FROM ${spec.table}$sql", binds).first().value)}"
        }
        return lines.joinToString("\n") + extra
    }

    private fun ranking(
        p: Reading.Plan, sql: String, binds: List<Any>, scopeText: String, trace: MutableList<Pair<String, String>>,
    ): String {
        val item = spec.item.column
        val place = spec.places.firstOrNull()?.name
        val out = ArrayList<String>()
        // "Which warehouse has the most products below the reorder level" ranks
        // how many there are, not the stock they hold.
        val counted = p.measures.size == 1 && p.measure == default && p.by != null && p.on(spec.itemColumn).isEmpty() &&
            p.narrowed.any { it.column == null }
        for (r in p.ranks) {
            val c = r.measure
            val word = (if (p.nth == 2) "second " else if (p.nth == 3) "third " else "") + if (r.high) "highest" else "lowest"
            fun ranked(key: String, s: String = sql, b: List<Any> = binds, value: String = agg(c, r.high)): List<Row> {
                val q = "SELECT $key, $value FROM ${spec.table}$s GROUP BY $key ORDER BY $key"
                trace += "debug_sql" to q
                return query(q, b).let { v -> if (r.high) v.sortedByDescending { it.value } else v.sortedBy { it.value } }
            }
            val by = p.by
            // "The most stocked product in each warehouse".
            if (by != null && p.bestInEach) {
                out += values.getValue(by).mapNotNull { v ->
                    val (s, b) = where(p.mentions + Mention(by, v, listOf(v), 0, 0), atItemLevel(p))
                    ranked(item, s, b).takeIf { it.isNotEmpty() }?.let { "- $v: ${winners(it, c)}" }
                }.joinToString("\n", "The ${spec.item.one} with the $word ${c.label} in each ${by.one}:\n")
                continue
            }
            if (counted) {
                val found = ranked(by!!.name, value = "COUNT(DISTINCT $item)")
                if (found.isEmpty()) return "Nothing in the ${spec.title} matches that."
                val top = found.takeWhile { it.value == found[0].value }
                out += "${sentence(top.map { it.name })} ${if (top.size == 1) "has" else "have"} the " +
                    "${if (r.high) "most" else "fewest"} ${spec.item.many} ${p.narrowed.joinToString(" and ") { it.label }}: ${grouped(top[0].value)}."
                continue
            }
            val key = when {
                p.perRow && place != null -> "$item || ' in ' || $place"
                by != null -> by.name
                else -> item
            }
            val found = ranked(key)
            if (found.isEmpty()) return "Nothing in the ${spec.title} matches that."
            if (p.limit != null && p.limit > 1) {
                out += "The $word ${c.label}$scopeText:\n" +
                    found.take(p.limit).joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
                continue
            }
            // A tie is reported as a tie, never settled by the alphabet.
            val wanted = found.map { it.value }.distinct().getOrNull(p.nth - 1) ?: return "Nothing in the ${spec.title} matches that."
            val top = found.filter { it.value == wanted }
            val total = found.sumOf { it.value }
            out += "${sentence(top.map { it.name })} ${if (top.size == 1) "has" else "have"} the $word " +
                (if (p.perRow) "single ${c.label}" else c.label) + "$scopeText: ${figure(c, top[0].value)}" +
                (if (c.addsUp && found.size > 1 && !p.perRow) ", of ${figure(c, total)} in all" else "") + "."
            if (by == null && !p.perRow) {
                // The rest of the question is about the winner.
                val won = Mention(spec.itemColumn, top[0].name, top.map { it.name }, 0, 0)
                val on = p.mentions.filter { it.column.place } + won
                val (s, b) = where(on, emptyList())
                p.measures.filter { m -> p.ranks.none { it.measure == m } }.forEach { m ->
                    out += totals(p, m, scopeText(on)) { k, n -> query("SELECT $k, ${agg(n)} FROM ${spec.table}$s GROUP BY $k ORDER BY $k", b) }
                }
                if (p.asked.isNotEmpty()) out += lookup(p, s, b, trace, figures = false)
            } else if (by != null && by != spec.itemColumn && !p.perRow && p.measures.any { m -> p.ranks.none { it.measure == m } }) {
                p.measures.filter { m -> p.ranks.none { it.measure == m } }.forEach { m ->
                    val on = p.mentions.filter { it.column != by } + Mention(by, top[0].name, top.map { it.name }, 0, 0)
                    val (s, b) = where(on, emptyList())
                    out += totals(p, m, scopeText(on)) { k, n -> query("SELECT $k, ${agg(n)} FROM ${spec.table}$s GROUP BY $k ORDER BY $k", b) }
                }
            }
        }
        if (p.kindsToo && !counted) {
            val g = p.by!!
            val found = query("SELECT ${g.name}, COUNT(DISTINCT ${spec.item.column}) FROM ${spec.table}$sql GROUP BY ${g.name} ORDER BY ${g.name}", binds)
                .let { v -> if (p.ranks[0].high) v.sortedByDescending { it.value } else v.sortedBy { it.value } }
            val top = found.takeWhile { it.value == found[0].value }
            out += "By number of ${spec.item.many}, ${sentence(top.map { it.name })} ${if (top.size == 1) "has" else "have"} the " +
                "${if (p.ranks[0].high) "most" else "fewest"}: ${grouped(top[0].value)}."
        }
        return out.joinToString("\n\n")
    }

    private fun winners(found: List<Row>, c: Column): String {
        val top = found.takeWhile { it.value == found[0].value }
        return "${sentence(top.map { it.name })}, ${figure(c, top[0].value)}"
    }

    /** Two or more things side by side, and which one is ahead. */
    private fun compare(p: Reading.Plan, c: Column, trace: MutableList<Pair<String, String>>): String {
        val column = p.filters.groupBy { it.column }.filterValues { m -> m.map { it.label }.distinct().size > 1 }.keys.first()
        val sides = p.on(column).distinctBy { it.label }
        val others = p.mentions.filter { it.column != column }
        val scopeText = scopeText(others)
        // A family has one price per product, not one price.
        if (!c.addsUp && (column.type == Type.GROUP && !column.place || sides.any { it.values.size > 1 })) {
            val (sql, binds) = where(p.mentions, emptyList())
            return totals(p, c, scopeText) { k, n -> query("SELECT $k, ${agg(n)} FROM ${spec.table}$sql GROUP BY $k ORDER BY $k", binds) }
        }
        val found = sides.map { side ->
            val (sql, binds) = where(others + side, emptyList())
            val s = "SELECT '', ${agg(c)} FROM ${spec.table}$sql"
            trace += "debug_sql" to s
            Row(side.label, query(s, binds).first().value)
        }.sortedByDescending { it.value }
        val head = "The ${c.label}$scopeText:\n" + found.joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
        val top = found.takeWhile { it.value == found[0].value }
        return head + "\n" + when {
            top.size == found.size -> "They are the same."
            found.size == 2 -> "${top[0].name} has the higher ${c.label}, by ${figure(c, found[0].value - found[1].value)}."
            else -> "${sentence(top.map { it.name })} ${if (top.size == 1) "has" else "have"} the highest ${c.label}."
        }
    }

    private fun average(
        p: Reading.Plan, c: Column, sql: String, binds: List<Any>, scopeText: String, trace: MutableList<Pair<String, String>>,
    ): String {
        val item = spec.item.column
        val by = p.by
        fun rows(s: String): List<Row> { trace += "debug_sql" to s; return query(s, binds) }
        // Each item counts once, however many places keep it.
        if (by != null && (!c.addsUp || p.eachItem)) {
            return rows("SELECT ${by.name}, AVG(v) FROM (SELECT ${by.name}, $item, ${agg(c)} AS v FROM ${spec.table}$sql " +
                "GROUP BY ${by.name}, $item) GROUP BY ${by.name} ORDER BY ${by.name}")
                .joinToString("\n", "The average ${c.label} per ${spec.item.one}$scopeText, by ${by.one}:\n") { "- ${it.name}: ${figure(c, it.value)}" }
        }
        val one = p.filters.filter { it.column.type != Type.GROUP }.flatMap { it.values }.distinct().size == 1
        val over = by ?: spec.places.firstOrNull()?.takeIf { one && c.addsUp && p.on(it).isEmpty() } ?: spec.itemColumn
        val found = rows("SELECT ${over.name}, ${agg(c)} FROM ${spec.table}$sql GROUP BY ${over.name} ORDER BY ${over.name}")
        if (found.isEmpty()) return "Nothing in the ${spec.title} matches that."
        val (noun, many) = if (over == spec.itemColumn) spec.item.one to spec.item.many else over.one to over.many
        return "The average ${c.label} per $noun$scopeText is ${figure(c, found.sumOf { it.value } / found.size)}, " +
            "over ${found.size} ${if (found.size == 1) noun else many}."
    }

    /** One figure, or one figure per thing with the total under it. */
    private fun totals(
        p: Reading.Plan, c: Column, scopeText: String, per: (String, Column) -> List<Row>,
    ): String {
        val items = per(spec.item.column, c)
        if (items.isEmpty()) return "Nothing in the ${spec.title} matches that."
        if (!c.addsUp) {
            // Prices and reorder levels: each product has its own, and adding
            // them together would be a number that means nothing.
            return if (items.size == 1) {
                "The ${c.label} of ${items[0].name} is ${figure(c, items[0].value)}."
            } else {
                "The ${c.label} of each ${spec.item.one}:\n" +
                    items.joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
            }
        }
        val total = items.sumOf { it.value }
        val head = "The total ${c.label}$scopeText is ${figure(c, total)}"
        val place = spec.places.firstOrNull { pl -> p.on(pl).isEmpty() }
        val by = p.by ?: place.takeIf { items.size == 1 && (p.namesItems || p.shape == Shape.RANK) }
        val places = spec.places.firstOrNull()
        val parts = when {
            // Several of each: one line for every pair.
            by != null && by.place && items.size > 1 && (p.eachItem || p.namesItems && p.on(by).size > 1) && places != null ->
                per("${spec.item.column} || ', ' || ${by.name}", c)
            by != null -> per(by.name, c)
            p.eachItem || items.size > 1 && (p.shape == Shape.LIST || p.namesItems) -> items
            else -> emptyList()
        }
        return when {
            parts.size > 1 -> head + ":\n" + parts.joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
            items.size > 1 -> "$head, across ${items.size} ${spec.item.many}."
            else -> "$head."
        }
    }

    /** What meets a condition, each with the figures that show it does. */
    private fun narrowed(p: Reading.Plan, trace: MutableList<Pair<String, String>>): String {
        val sums = p.narrowed.filter { it.column?.addsUp == true }
        val state = p.narrowed.any { it.column == null }
        val placed = p.filters.any { it.column.place && p.on(it.column).size == 1 }
        val row = state || p.rowLevel || placed && sums.isNotEmpty()
        val group = p.by?.takeIf { sums.isNotEmpty() && !row }
        val first = matching(p, if (row) listOf(spec.itemColumn) + spec.places else listOf(group ?: spec.itemColumn), trace)
        if (row || group != null || p.namesItems || sums.all { it.op.startsWith(">") }) return first
        // "Less than 20 units" of a product may mean in all or in one place.
        val rows = matching(p, listOf(spec.itemColumn) + spec.places, trace)
        if (rows.lines().size > MOST_LINES) return first
        return "Counting every ${spec.places.firstOrNull()?.one ?: "place"} together: $first\n\nIn a single " +
            "${spec.places.firstOrNull()?.one ?: "place"}: $rows"
    }

    private fun matching(p: Reading.Plan, keys: List<Column>, trace: MutableList<Pair<String, String>>): String {
        val shown = LinkedHashSet<Column>()
        p.narrowed.forEach { n ->
            if (n.column != null) shown += n.column
            else spec.numbers.filter { Regex("\\b${it.name}\\b").containsMatchIn(n.sql) }.forEach { shown += it }
        }
        shown += p.measures
        val single = keys.size > 1
        val said = p.narrowed.joinToString(" and ") { it.label }
        val (sums, plain) = p.narrowed.partition { it.column?.addsUp == true }
        val (where, binds) = where(p.mentions, plain)
        val names = keys.joinToString(", ") { it.name }
        val having = if (sums.isEmpty()) "" else " HAVING " + sums.joinToString(" AND ") { "${agg(it.column!!)} ${it.sql}" }

        fun rows(where: String, having: String, binds: List<Any>): List<Pair<List<String>, String>> {
            val sql = "SELECT $names, ${shown.joinToString(", ") { agg(it) }} FROM ${spec.table}$where GROUP BY $names$having ORDER BY $names"
            trace += "debug_sql" to sql
            return db.conn.query(sql, { st ->
                binds.forEachIndexed { i, b -> if (b is Double) st.bindDouble(i + 1, b) else st.bindText(i + 1, b.toString()) }
            }) { st ->
                keys.indices.map { st.getText(it) } to
                    shown.mapIndexed { i, c -> "${c.label} ${figure(c, st.getDouble(keys.size + i))}" }.joinToString(", ")
            }
        }
        fun lines(r: List<Pair<List<String>, String>>) = r.joinToString("\n") { (n, f) -> "- ${n.joinToString(", ")}: $f" }

        val everyPlace = spec.places.firstOrNull()?.let { values.getValue(it).size } ?: 1
        var found = rows(where, having, binds + sums.flatMap { it.binds })
        if (p.everywhere && single) {
            val count = found.groupingBy { it.first[0] }.eachCount()
            found = found.filter { count[it.first[0]] == everyPlace }
        }
        val inEvery = if (p.everywhere) " in every ${spec.places.firstOrNull()?.one ?: "place"}" else ""
        val scope = scopeText(p.mentions.filter { it.column.type == Type.GROUP || it.excluded })
        val isItem = keys[0] == spec.itemColumn
        if (found.isEmpty()) {
            val asked = p.filters.filter { it.column.type != Type.GROUP }.flatMap { it.values }.distinct()
            if (asked.isEmpty()) return "There is no ${if (isItem) spec.item.one else keys[0].one} $said$scope$inEvery."
            // About one product, so say how it does stand.
            val (all, b) = where(p.mentions, emptyList())
            val names1 = asked.map { a -> p.filters.firstOrNull { it.column.type == Type.CODE && a in it.values }?.let { itemOf(it.column, a) } ?: a }
            val state = if (p.narrowed.any { it.column != null }) "listed $said" else said
            return "${sentence(names1)} ${if (names1.size == 1) "is" else "are"} not $state$scope$inEvery:\n" +
                lines(rows(all, "", b))
        }
        val distinct = found.map { it.first[0] }.distinct().size
        val noun = if (isItem) (if (distinct == 1) spec.item.one else spec.item.many) else if (distinct == 1) keys[0].one else keys[0].many
        val spots = if (single) found.map { it.first[1] }.distinct() else emptyList()
        val lead = if (p.by?.place == true && single) "${spots.size} ${if (spots.size == 1) p.by.one else p.by.many}: ${sentence(spots.sorted())}.\n" else ""
        // Asked for how much stock these hold, and not only which they are.
        val total = p.measures.filter { it.addsUp && found.size > 1 }.joinToString("") { c ->
            val inner = "SELECT '', ${agg(c)} AS v FROM ${spec.table}$where GROUP BY $names$having"
            "\nThe total ${c.label} of these is ${figure(c, query("SELECT '', SUM(v) FROM ($inner)", binds + sums.flatMap { it.binds }).first().value)}."
        }
        return lead + "$distinct $noun $said$scope$inEvery" +
            (if (found.size > distinct && !p.everywhere) ", in ${found.size} places" else "") +
            ":\n" + lines(found) + total
    }

    private companion object {
        /** Letters this class cannot read. A word it cannot see is a word it
         * did not understand. */
        val FOREIGN_LETTER = Regex("""[^\p{ASCII}\p{Punct}\s₹\u2010-\u2027\u00a0]""")
        val GLUED = Regex("""([a-z]+)[\s\-]*(\d+)""")

        val SHORTHAND = mapOf(
            "hw" to "how", "mny" to "many", "mch" to "much", "wat" to "what", "wht" to "what", "whats" to "what",
            "wich" to "which", "whch" to "which", "wher" to "where", "hv" to "have", "r" to "are", "u" to "you",
            "n" to "and", "v" to "vs", "pls" to "please", "plz" to "please", "nos" to "units", "pcs" to "pieces",
            "pc" to "piece", "avg" to "average", "ttl" to "total", "whr" to "where", "stk" to "stock",
        )
        val SCALE = mapOf(
            "k" to 1e3, "thousand" to 1e3, "lakh" to 1e5, "lakhs" to 1e5, "lac" to 1e5, "lacs" to 1e5,
            "crore" to 1e7, "crores" to 1e7,
        )
        val DIGITS = listOf("two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")

        val HIGHEST = listOf(
            "most", "highest", "largest", "biggest", "maximum", "max", "greatest", "top", "costliest", "priciest",
            "dearest",
        )
        val LOWEST = listOf("least", "lowest", "smallest", "minimum", "min", "fewest", "cheapest", "bottom")
        val SIZE = setOf("largest", "biggest", "smallest", "greatest")
        val MONEY_SUPERLATIVE = setOf("costliest", "priciest", "dearest", "cheapest")
        val MONEY_ADJECTIVE = setOf("expensive", "costly", "cheap", "pricey")

        val HIGHER = listOf("more", "higher", "greater", "bigger", "larger", "costlier", "pricier", "dearer")
        val LOWER = listOf("less", "lower", "fewer", "smaller", "cheaper")
        val MONEY_COMPARATIVE = setOf("costlier", "pricier", "dearer", "cheaper")
        val COMPARE = listOf(
            "vs", "versus", "compare", "compared", "compares", "comparing", "comparison", "difference", "differ",
            "gap",
        )
        val EXCEPT = listOf(
            "except for", "except", "excluding", "other than", "apart from", "besides", "leaving out",
            "not counting", "not including", "outside", "without",
        )
        /** Rows listed beside totals before they stop helping. */
        const val MOST_LINES = 12
        val ORDINALS = mapOf("second" to 2, "2nd" to 2, "third" to 3, "3rd" to 3)
        val AMOUNT = setOf("more", "less", "fewer")
        val KIND_WORDS = setOf("different", "distinct", "type", "types", "kind", "kinds", "variety", "varieties", "of")
        val HAVING = setOf("do", "we", "have", "got", "available", "left", "in", "stock", "on", "hand")

        /** "In bulk" is not a place. */
        val CONFUSING = setOf("bulk", "advance", "transit", "general", "demand", "short", "detail", "details")
        val ANYTHING = setOf("anything", "everything", "something")
        val PRONOUNS = setOf("it", "its", "them", "they", "their", "those", "these", "that", "this")
        val LISTED = setOf("and", "or", "vs", "versus")
        val CONNECTORS = setOf("and", "or", "vs", "versus", "than", "with", "to", "from", "between", "nor")

        val LISTING = arrayOf("which", "what", "list", "show", "name all", "give me")
        val CURRENCY = setOf("rs", "rupees", "rupee", "inr")

        /** Phrase, SQL operator, and how the answer says it. Longest first
         * where one begins another. */
        val COMPARATORS = listOf(
            Triple("not more than", "<=", "at most"),
            Triple("no more than", "<=", "at most"),
            Triple("not less than", ">=", "at least"),
            Triple("no less than", ">=", "at least"),
            Triple("greater than", ">", "more than"),
            Triple("higher than", ">", "more than"),
            Triple("more than", ">", "more than"),
            Triple("above", ">", "above"),
            Triple("over", ">", "over"),
            Triple("exceeding", ">", "more than"),
            Triple("at least", ">=", "at least"),
            Triple("minimum of", ">=", "at least"),
            Triple("fewer than", "<", "fewer than"),
            Triple("less than", "<", "less than"),
            Triple("lower than", "<", "less than"),
            Triple("below", "<", "below"),
            Triple("under", "<", "under"),
            Triple("at most", "<=", "at most"),
            Triple("maximum of", "<=", "at most"),
            Triple("up to", "<=", "up to"),
            Triple("upto", "<=", "up to"),
            Triple("within", "<=", "up to"),
            Triple("exactly", "=", "exactly"),
            Triple("equal to", "=", "exactly"),
        )

        /** The same, said after the figure: "50,000 and above". */
        val AFTER = mapOf(
            "more" to (">=" to "at least"), "above" to (">=" to "at least"), "over" to (">=" to "at least"),
            "less" to ("<=" to "at most"), "below" to ("<=" to "at most"), "under" to ("<=" to "at most"),
        )

        /**
         * Words that shape a sentence and narrow nothing. A word belongs here
         * only if dropping it could never change which rows are meant.
         */
        val PLAIN = setOf(
            "average", "mean", "total", "altogether", "sum", "number", "count", "each", "every", "per",
            "by", "wise", "different", "distinct", "currently", "current", "now", "right", "today", "present",
            "all", "only", "just", "both", "rs", "rupee", "rupees", "inr", "piece", "one", "single", "us",
            "hold", "holds", "keep", "kept", "carry", "amount", "how", "much", "many",
            "make", "makes", "sell", "sells", "still", "whole", "entire", "across", "if", "so",
            // Contractions, once the apostrophe is gone: "what's", "we've".
            "s", "re", "ve", "ll", "d", "m",
            "am", "they", "its", "as", "too", "hi", "hello", "hey", "sir", "madam", "kindly", "ok",
            "check", "see", "say", "quick", "quickly", "figure", "figures", "numbers", "exact", "overall",
            "combined", "together", "lying", "sitting", "stored", "stores", "storing", "carrying", "holding", "having",
            "keeping", "kind", "variety", "varieties", "completely", "totally", "fully", "somewhere", "anywhere",
            "anything", "everything", "something", "moment", "ones", "belong", "belongs", "belonging", "find", "located", "being", "come", "comes", "going",
        )

        fun sentence(items: List<String>): String = when (items.size) {
            0 -> ""
            1 -> items[0]
            else -> items.dropLast(1).joinToString(", ") + " and " + items.last()
        }

        fun figure(c: Column, v: Double): String =
            listOfNotNull(c.prefix, grouped(v), if (c.unit != null && v == 1.0) c.unit.removeSuffix("s") else c.unit)
                .joinToString(" ")

        /** 1234567 as 12,34,567, the way the documents write money. */
        fun grouped(v: Double): String {
            val rounded = Math.round(v * 100) / 100.0
            val whole = rounded.toLong()
            val digits = whole.toString()
            val head = digits.dropLast(3)
            val text = if (head.isEmpty()) digits
            else head.reversed().chunked(2).joinToString(",").reversed() + "," + digits.takeLast(3)
            val cents = Math.round((rounded - whole) * 100)
            return if (cents == 0L) text else text + "." + cents.toString().padStart(2, '0').trimEnd('0')
        }
    }
}

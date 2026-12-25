package com.campusbrain.app.retrieval

import com.campusbrain.app.answer.AnswerCheck
import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.Route
import com.campusbrain.app.data.query
import com.campusbrain.app.pack.TableSpec
import com.campusbrain.app.pack.TableSpec.Column
import com.campusbrain.app.pack.TableSpec.Type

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
            val measure: Column?,
            val filters: List<Filter>,
            /** True when a filter names particular items, not a group of them. */
            val namesItems: Boolean,
            val narrowed: List<Narrowing>,
            val groupBy: Column?,
            val limit: Int?,
        ) : Reading
    }

    private enum class Shape { COUNT_ITEMS, COUNT_GROUPS, TOTAL, LIST, AVERAGE, HIGHEST, LOWEST }

    private class Filter(val column: Column, val values: List<String>)

    /** A condition from the pack, or a comparison the question wrote out. */
    private class Narrowing(val column: Column?, val sql: String, val bind: Double?, val label: String)

    /** The distinct values of every text column, read once. */
    private val values: Map<Column, List<String>> by lazy {
        spec.texts.associateWith { c ->
            db.conn.query("SELECT DISTINCT ${c.name} FROM ${spec.table} ORDER BY ${c.name}") { it.getText(0) }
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
    private class Words(query: String) {
        val all: List<String> = TOKEN.findAll(DIGIT_COMMA.replace(query.lowercase(), ""))
            .map { it.value }.toList()
        private val stems = all.map(::stem)
        val explained = BooleanArray(all.size)

        /** First place [phrase] occurs in words nothing has claimed, or -1. */
        fun find(phrase: String, free: Boolean = true): Int {
            val p = TOKEN.findAll(phrase.lowercase()).map { stem(it.value) }.toList()
            if (p.isEmpty()) return -1
            for (i in 0..all.size - p.size) {
                if (p.indices.all { stems[i + it] == p[it] && !(free && explained[i + it]) }) return i
            }
            return -1
        }

        fun claim(at: Int, count: Int) {
            for (i in at until at + count) explained[i] = true
        }

        /** Claims every occurrence of [phrase]. Returns the first, or -1. */
        fun take(phrase: String): Int {
            val n = TOKEN.findAll(phrase.lowercase()).count()
            val first = find(phrase)
            var at = first
            while (at >= 0) {
                claim(at, n)
                at = find(phrase)
            }
            return first
        }

        fun has(vararg phrases: String): Boolean = phrases.any { find(it, free = false) >= 0 }

        /** [has], but only where nothing has claimed it: the "most" of "at most
         * five" is not a superlative. */
        fun hasFree(vararg phrases: String): Boolean = phrases.any { find(it) >= 0 }

        companion object {
            val TOKEN = Regex("""[a-z0-9]+(?:[.\-][a-z0-9]+)*""")
            val DIGIT_COMMA = Regex("""(?<=\d),(?=\d)""")

            /** "pumps" and "pump" are one word. "3s" and "is" are left alone. */
            fun stem(w: String): String =
                if (w.length > 3 && w.endsWith("s") && !w.endsWith("ss")) w.dropLast(1) else w
        }
    }

    private fun longestFirst(phrases: List<String>) = phrases.sortedByDescending { it.length }

    private fun read(query: String): Reading? {
        val w = Words(query)
        if (w.all.isEmpty()) return null

        // Values first. A product called "Dhara 100" must not leave a stray 100
        // for the comparison step to pick up.
        val filters = ArrayList<Filter>()
        var unknownName: String? = null
        for (c in spec.texts) {
            val hits = LinkedHashSet<String>()
            if (c.type == Type.NAME) {
                var i = 0
                while (i < w.all.size) {
                    val run = longestNameAt(w, i, values.getValue(c))
                    if (run == null) { i++; continue }
                    val (length, names) = run
                    val next = w.all.getOrNull(i + length)
                    // "Dhara 900" shares a first word with three real products.
                    // Counting those three would answer a different question.
                    if (names.none { tokens(it).size == length } && next != null && next.any(Char::isDigit)) {
                        unknownName = w.all.subList(i, i + length + 1).joinToString(" ")
                        w.claim(i + length, 1)
                    }
                    hits += names
                    w.claim(i, length)
                    i += length
                }
            } else {
                longestFirst(values.getValue(c)).forEach { v -> if (w.take(v) >= 0) hits += v }
            }
            if (hits.isNotEmpty()) filters += Filter(c, hits.toList())
        }
        val namesItems = filters.any { it.column.type != Type.GROUP }

        val narrowed = ArrayList<Narrowing>()
        spec.conditions.flatMap { c -> c.words.map { it to c } }
            .sortedByDescending { it.first.length }
            .forEach { (phrase, c) ->
                if (w.take(phrase) >= 0 && narrowed.none { it.label == c.label }) {
                    narrowed += Narrowing(null, c.sql, null, c.label)
                }
            }

        // Which figures the question names, longest phrase first so that
        // "stock value" is not read as "stock".
        val named = ArrayList<Column>()
        spec.numbers.flatMap { c -> c.words.map { it to c } }
            .sortedByDescending { it.first.length }
            .forEach { (phrase, c) -> if (w.take(phrase) >= 0 && c !in named) named += c }
        val default = spec.numbers.first { it.default }
        val money = spec.numbers.firstOrNull { it.prefix != null && !it.addsUp }

        // Every one of them is claimed, not only the first: "sold last month"
        // is two things this table does not have.
        val missing = spec.notHeld.filter { n ->
            longestFirst(n.words).map { w.take(it) }.any { it >= 0 }
        }.firstOrNull()

        comparisons(w, named, default, money).forEach { narrowed += it }

        val count = w.has("how many", "number of", "count of")
        val superlative = when {
            w.hasFree(*HIGHEST) -> Shape.HIGHEST
            w.hasFree(*LOWEST) -> Shape.LOWEST
            else -> null
        }
        val limit = TOP_N.find(query.lowercase())?.groupValues?.get(1)?.toIntOrNull()
        if (limit != null) w.take(limit.toString())

        val groupNouns = spec.groups.filter { g -> g.words.any { w.find(it) >= 0 } }
        val countsGroup = groupNouns.firstOrNull { g ->
            g.words.any { w.has("how many $it", "how many different $it", "number of $it") }
        }
        val groupBy = groupNouns.firstOrNull { g ->
            g.words.any { w.has("which $it", "what $it", "each $it", "every $it", "per $it", "by $it", "$it wise") }
        }
        groupNouns.forEach { g -> longestFirst(g.words).forEach { w.take(it) } }
        val countsItems = spec.item.words.any { w.has("how many $it", "how many different $it", "number of $it") }
        val item = longestFirst(spec.item.words).map { w.take(it) }.any { it >= 0 }

        // Everything has to be accounted for now.
        val left = w.all.indices.filter { !w.explained[it] && !isPlain(w.all[it]) }.map { w.all[it] }

        val figure = named.isNotEmpty() || narrowed.isNotEmpty()
        val about = filters.isNotEmpty() || item || groupNouns.isNotEmpty()
        val howMuch = w.has("how much") && namesItems
        val asksTable = figure || howMuch || ((count || superlative != null) && about) ||
            (about && missing != null) || ((item || groupNouns.isNotEmpty()) && !namesItems && w.has(*LISTING))

        if (!asksTable) return null
        // "How many are in Mumbai" is a fair question with a true answer: this
        // table has no Mumbai. Only when the place is the one unknown word.
        if (left.size == 1 && spec.places.isNotEmpty() && (item || filters.isNotEmpty()) &&
            w.has("in ${left[0]}", "at ${left[0]}", "from ${left[0]}")
        ) {
            val place = spec.places.first()
            return Reading.Refusal(
                "The ${spec.title} has no \"${left[0]}\". Its ${place.many} are ${sentence(values.getValue(place))}."
            )
        }
        if (left.isNotEmpty()) return null
        unknownName?.let { name ->
            val close = filters.first { it.column.type == Type.NAME }.values
            return Reading.Refusal(
                "The ${spec.title} has no \"$name\". The closest it has: ${sentence(close)}."
            )
        }
        if (missing != null) {
            return Reading.Refusal(
                "The ${spec.title} does not record ${missing.label}, so it cannot answer that."
            )
        }

        val measure = when {
            named.isNotEmpty() && superlative != null && w.has(*MONEY_SUPERLATIVE) && money != null -> money
            // "Which products under Rs. 10,000 are in stock" names the price in
            // the comparison and the stock as the thing wanted.
            named.size > 1 -> named.firstOrNull { n -> narrowed.none { it.column == n } } ?: named[0]
            named.size == 1 -> named[0]
            howMuch || w.has(*MONEY_SUPERLATIVE) -> money ?: default
            narrowed.any { it.column != null } -> narrowed.first { it.column != null }.column
            else -> null
        }

        val shape = when {
            countsGroup != null && measure == null && narrowed.isEmpty() -> Shape.COUNT_GROUPS
            superlative != null -> superlative
            w.has("average", "mean") -> Shape.AVERAGE
            narrowed.isNotEmpty() -> Shape.LIST
            countsItems && measure == null && !namesItems -> Shape.COUNT_ITEMS
            count || w.has("total", "altogether", "in all", "how much") -> Shape.TOTAL
            else -> Shape.LIST
        }
        return Reading.Plan(
            shape,
            measure ?: if (shape == Shape.COUNT_ITEMS || shape == Shape.COUNT_GROUPS) null
            else if (shape == Shape.LIST && narrowed.isEmpty() && !namesItems) null else default,
            filters, namesItems, narrowed,
            if (shape == Shape.COUNT_GROUPS) countsGroup
            else groupBy?.takeIf { g -> filters.none { it.column == g } },
            limit,
        )
    }

    private fun tokens(s: String) = Words.TOKEN.findAll(s.lowercase()).map { it.value }.toList()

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

    private fun comparisons(
        w: Words, named: List<Column>, default: Column, money: Column?,
    ): List<Narrowing> {
        val out = ArrayList<Narrowing>()
        for ((phrase, op, said) in COMPARATORS) {
            var at = w.find(phrase)
            while (at >= 0) {
                val n = tokens(phrase).size
                val rupees = w.all.getOrNull(at + n)?.trimEnd('.') in CURRENCY
                val valueAt = at + n + if (rupees) 1 else 0
                val value = w.all.getOrNull(valueAt)?.toDoubleOrNull()
                w.claim(at, n)
                if (value != null && !w.explained[valueAt]) {
                    val after = w.all.getOrNull(valueAt + 1)
                    val isMoney = rupees || after in CURRENCY
                    w.claim(at, valueAt - at + 1)
                    val c = when {
                        isMoney && money != null -> named.firstOrNull { it.prefix != null } ?: money
                        named.isNotEmpty() -> named[0]
                        else -> default
                    }
                    out += Narrowing(c, "${c.sql} $op ?", value, "with ${c.label} $said ${figure(c, value)}")
                } else {
                    // A comparator with nothing to compare against is a word
                    // this class did not understand.
                    for (i in at until at + n) w.explained[i] = false
                    break
                }
                at = w.find(phrase)
            }
        }
        return out
    }

    private fun isPlain(word: String): Boolean =
        word in PLAIN || AnswerCheck.isFiller(word) || scope.isOwn(word)

    // --- answering --------------------------------------------------------

    private class Row(val name: String, val value: Double, val detail: String = "")

    private fun run(p: Reading.Plan, trace: MutableList<Pair<String, String>>): String {
        val conds = ArrayList<String>()
        val binds = ArrayList<Any>()
        p.filters.forEach { f ->
            conds += "${f.column.name} IN (${f.values.joinToString(",") { "?" }})"
            binds.addAll(f.values)
        }
        p.narrowed.forEach { n ->
            conds += n.sql
            n.bind?.let { binds.add(it) }
        }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        val item = spec.item.column

        fun rows(sql: String): List<Row> {
            trace += "debug_sql" to sql
            return db.conn.query(sql, { st ->
                binds.forEachIndexed { i, b ->
                    if (b is Double) st.bindDouble(i + 1, b) else st.bindText(i + 1, b.toString())
                }
            }) { Row(it.getText(0), if (it.isNull(1)) 0.0 else it.getDouble(1)) }
        }

        fun per(column: String, c: Column) = rows(
            "SELECT $column, ${if (c.addsUp) "SUM" else "MAX"}(${c.sql}) FROM ${spec.table}$where " +
                "GROUP BY $column ORDER BY $column"
        )

        /** " of Dhara 100 in Nashik", from the filters alone. */
        val scopeText = buildString {
            p.filters.filter { it.column.type != Type.GROUP }.forEach { append(" of ").append(sentence(it.values)) }
            p.filters.filter { it.column.type == Type.GROUP && !it.column.place }
                .forEach { append(" in the ").append(sentence(it.values)).append(' ').append(it.column.one) }
            p.filters.filter { it.column.place }.forEach { append(" in ").append(sentence(it.values)) }
        }
        val source = "\n\nFrom the ${spec.title}."
        val m = p.measure

        val body: String = when (p.shape) {
            Shape.COUNT_GROUPS -> {
                val g = p.groupBy!!
                val found = rows("SELECT ${g.name}, COUNT(*) FROM ${spec.table}$where GROUP BY ${g.name} ORDER BY ${g.name}")
                "There are ${found.size} ${g.many}: ${sentence(found.map { it.name })}."
            }
            Shape.COUNT_ITEMS -> {
                val found = rows("SELECT $item, COUNT(*) FROM ${spec.table}$where GROUP BY $item ORDER BY $item")
                "There are ${found.size} ${if (found.size == 1) spec.item.one else spec.item.many}$scopeText: " +
                    "${sentence(found.map { it.name })}."
            }
            Shape.HIGHEST, Shape.LOWEST -> {
                val c = m!!
                val by = p.groupBy
                val high = p.shape == Shape.HIGHEST
                val ranked = per(by?.name ?: item, c)
                    .let { r -> if (high) r.sortedByDescending { it.value } else r.sortedBy { it.value } }
                if (ranked.isEmpty()) return "Nothing in the ${spec.title} matches that.$source"
                val word = if (high) "highest" else "lowest"
                if (p.limit != null && p.limit > 1) {
                    "The $word ${c.label}$scopeText:\n" +
                        ranked.take(p.limit).joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
                } else {
                    // A tie is reported as a tie, never settled by the alphabet.
                    val top = ranked.takeWhile { it.value == ranked[0].value }
                    "${sentence(top.map { it.name })} ${if (top.size == 1) "has" else "have"} the $word " +
                        "${c.label}$scopeText: ${figure(c, top[0].value)}."
                }
            }
            Shape.AVERAGE -> {
                val c = m!!
                val found = per(p.groupBy?.name ?: item, c)
                if (found.isEmpty()) return "Nothing in the ${spec.title} matches that.$source"
                val noun = p.groupBy?.one ?: spec.item.one
                "The average ${c.label} per $noun$scopeText is ${figure(c, found.sumOf { it.value } / found.size)}, " +
                    "over ${found.size} ${p.groupBy?.many ?: spec.item.many}."
            }
            Shape.TOTAL -> totals(p, m!!, scopeText, ::per)
            Shape.LIST -> when {
                p.narrowed.isNotEmpty() -> narrowed(p, where, scopeText, binds, trace)
                m == null -> {
                    val found = rows("SELECT $item, COUNT(*) FROM ${spec.table}$where GROUP BY $item ORDER BY $item")
                    "The ${spec.title} has ${found.size} ${if (found.size == 1) spec.item.one else spec.item.many}" +
                        "$scopeText: ${sentence(found.map { it.name })}."
                }
                else -> totals(p, m, scopeText, ::per)
            }
        }
        return body + source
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
        val places = spec.places.firstOrNull { pl -> p.filters.none { it.column == pl } }
        val by = p.groupBy ?: places.takeIf { p.namesItems && items.size == 1 }
        val parts = when {
            by != null -> per(by.name, c)
            items.size > 1 && p.shape == Shape.LIST || items.size > 1 && p.namesItems -> items
            else -> emptyList()
        }
        return when {
            parts.size > 1 -> head + ":\n" + parts.joinToString("\n") { "- ${it.name}: ${figure(c, it.value)}" }
            items.size > 1 -> "$head, across ${items.size} ${spec.item.many}."
            else -> "$head."
        }
    }

    /** The rows that meet a condition, each with the figures that show it does. */
    private fun narrowed(
        p: Reading.Plan, where: String, scopeText: String, binds: List<Any>,
        trace: MutableList<Pair<String, String>>,
    ): String {
        val said = p.narrowed.joinToString(" and ") { it.label }
        val byItem = p.narrowed.all { it.column != null && !it.column.addsUp }
        val shown = LinkedHashSet<Column>()
        p.narrowed.forEach { n ->
            if (n.column != null) shown += n.column
            else spec.numbers.filter { Regex("\\b${it.name}\\b").containsMatchIn(n.sql) }.forEach { shown += it }
        }
        p.measure?.let { shown += it }
        val labels = listOf(spec.item.column) + if (byItem) emptyList() else spec.places.map { it.name }
        val figures = shown.map { if (byItem) (if (it.addsUp) "SUM" else "MAX") + "(${it.sql})" else it.sql }
        val sql = "SELECT ${(labels + figures).joinToString(", ")} FROM ${spec.table}$where" +
            (if (byItem) " GROUP BY ${spec.item.column}" else "") + " ORDER BY ${labels.joinToString(", ")}"
        trace += "debug_sql" to sql
        val found = db.conn.query(sql, { st ->
            binds.forEachIndexed { i, b ->
                if (b is Double) st.bindDouble(i + 1, b) else st.bindText(i + 1, b.toString())
            }
        }) { st ->
            val name = labels.indices.map { st.getText(it) }
            val parts = shown.mapIndexed { i, c -> "${c.label} ${figure(c, st.getDouble(labels.size + i))}" }
            name to parts.joinToString(", ")
        }
        if (found.isEmpty()) return "There is no ${spec.item.one} $said$scopeText."
        val distinct = found.map { it.first[0] }.distinct().size
        val noun = if (distinct == 1) spec.item.one else spec.item.many
        val head = "$distinct $noun $said" +
            p.filters.filter { it.column.place }.joinToString("") { " in " + sentence(it.values) } +
            if (found.size > distinct) ", in ${found.size} places" else ""
        return head + ":\n" + found.joinToString("\n") { (name, parts) -> "- ${name.joinToString(", ")}: $parts" }
    }

    private companion object {
        val HIGHEST = arrayOf(
            "most", "highest", "largest", "biggest", "maximum", "max", "greatest", "top", "costliest", "priciest",
        )
        val LOWEST = arrayOf("least", "lowest", "smallest", "minimum", "min", "fewest", "cheapest")
        val MONEY_SUPERLATIVE = arrayOf(
            "costliest", "priciest", "cheapest", "most expensive", "least expensive", "most costly",
        )
        val LISTING = arrayOf("which", "what", "list", "show", "name all", "give me")
        val TOP_N = Regex("""\b(?:top|highest|lowest|bottom|cheapest|costliest)\s+(\d{1,2})\b""")
        val CURRENCY = setOf("rs", "rupees", "rupee", "inr")

        /** Phrase, SQL operator, and how the answer says it. */
        val COMPARATORS = listOf(
            Triple("greater than", ">", "more than"),
            Triple("more than", ">", "more than"),
            Triple("above", ">", "above"),
            Triple("over", ">", "over"),
            Triple("at least", ">=", "at least"),
            Triple("fewer than", "<", "fewer than"),
            Triple("less than", "<", "less than"),
            Triple("below", "<", "below"),
            Triple("under", "<", "under"),
            Triple("at most", "<=", "at most"),
            Triple("up to", "<=", "up to"),
        )

        /**
         * Words that shape a sentence and narrow nothing. A word belongs here
         * only if dropping it could never change which rows are meant.
         */
        val PLAIN = setOf(
            "average", "mean", "total", "altogether", "sum", "number", "count", "each", "every", "per",
            "by", "wise", "top", "bottom", "most", "highest", "largest", "biggest", "maximum", "max",
            "greatest", "least", "lowest", "smallest", "minimum", "min", "fewest", "cheapest", "costliest",
            "priciest", "different", "distinct", "currently", "current", "now", "right", "today", "present",
            "all", "only", "just", "both", "rs", "rupee", "rupees", "inr", "piece", "one", "single", "us",
            "hold", "holds", "keep", "kept", "carry", "amount", "how", "much", "many",
            "make", "makes", "sell", "sells", "still", "exactly", "whole", "entire", "across", "if", "so",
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

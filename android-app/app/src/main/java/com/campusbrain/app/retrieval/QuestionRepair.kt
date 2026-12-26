package com.campusbrain.app.retrieval

import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.query
import com.campusbrain.app.pack.OrgPack
import java.text.Normalizer

/**
 * Turns a question typed in Hindi, Marathi, Hinglish or Minglish, or with
 * spelling mistakes, into a plain English one, because the documents and the
 * search model are English only.
 *
 * Tables and rules, no model and no network. The English is telegraphic: the
 * content words and the kind of question ("how many", "when") have to be
 * right, the grammar does not. A question with nothing to repair comes back
 * as the very same string.
 *
 * [vocabulary] is every word of the organization's documents, lower case. It
 * is what a misspelled word may be corrected TO. [names] are words from the
 * tables, people above all: known, so never "corrected", and never offered as
 * a correction either, because turning one surname into another would answer
 * about the wrong person. [phrases] are multi-word item names ("dhara quiet").
 */
class QuestionRepair(
    private val vocabulary: Set<String>,
    private val names: Set<String> = emptySet(),
    private val phrases: Set<String> = emptySet(),
) {
    data class Repaired(val text: String, val notes: List<String>)

    private enum class Role { QUESTION, PREPOSITION, VERB, WORD, BREAK, SILENT }

    private class Token(val text: String, val start: Int, val end: Int) {
        val lower = text.lowercase()
        val key = if (isDevanagari(text)) normal(text) else lower
        val indic = isDevanagari(text)
    }

    private class Item(val text: String, val role: Role, val translated: Boolean, val source: String)

    private class Phrase(val english: String, val ending: String, val tokens: Int)

    fun repair(raw: String): Repaired {
        val notes = ArrayList<String>()
        val out = StringBuilder()
        clauses(raw).forEachIndexed { i, clause -> out.append(repairClause(clause, i == 0, notes)) }
        val text = dropGreeting(out.toString(), notes)
        // Never trade a question for nothing.
        if (notes.isEmpty() || text.isBlank()) return Repaired(raw, emptyList())
        return Repaired(text, notes)
    }

    // --- clauses and tokens ----------------------------------------------

    /** Pieces that join back into [raw] exactly. */
    private fun clauses(raw: String): List<String> {
        if (!CLAUSE_END.containsMatchIn(raw)) return listOf(raw)
        val out = ArrayList<String>()
        var from = 0
        for (m in CLAUSE_END.findAll(raw)) {
            out += raw.substring(from, m.range.last + 1)
            from = m.range.last + 1
        }
        if (from < raw.length) out += raw.substring(from)
        return out
    }

    private fun tokens(s: String): List<Token> =
        TOKEN.findAll(s).map { Token(it.value, it.range.first, it.range.last + 1) }.toList()

    private fun repairClause(clause: String, opening: Boolean, notes: MutableList<String>): String {
        val tokens = tokens(clause)
        if (tokens.isEmpty()) return clause
        val markers = tokens.count { it.indic || isMarker(it) }
        val loose = tokens.count { !it.indic && it.lower in LOOSE_MARKERS && it.lower !in english.common }
        val foreign = tokens.count { it.lower !in LOOSE_MARKERS && it.text[0].isLowerCase() && !known(it.lower) && glossary.isIndianLatin(it.lower) }
        return if (markers > 0 || loose + foreign >= 2) translate(clause, tokens, notes)
        else spell(clause, tokens, opening, notes)
    }

    /** A Latin-letter word that only an Indian-language sentence would hold. */
    private fun isMarker(t: Token): Boolean =
        t.lower in FUNCTION_WORDS && t.lower !in LOOSE_MARKERS && t.lower !in english.common &&
            t.lower !in names && (t.lower !in vocabulary || t.lower in SURE_MARKERS)

    // --- translation -----------------------------------------------------

    private fun translate(clause: String, tokens: List<Token>, notes: MutableList<String>): String {
        val marathi = tokens.count { it.key in glossary.onlyMarathi } >= tokens.count { it.key in glossary.onlyHindi }
        val items = ArrayList<Item>()
        var i = 0
        while (i < tokens.size) {
            // "खेत 300" is the product, though "खेत" alone is a field.
            val item = tokens[i].takeIf { it.indic && i + 1 < tokens.size }?.let { romanised(it.key) }
            if (item != null && "$item ${tokens[i + 1].key}" in phrases) {
                items += Item(item, Role.WORD, true, tokens[i++].text)
                continue
            }
            val phrase = longestPhrase(tokens, i, marathi)
            if (phrase != null) {
                val source = tokens.subList(i, i + phrase.tokens).joinToString(" ") { it.text }
                items += if (phrase.ending.isEmpty()) parts(phrase.english, source) else ending(phrase.english, phrase.ending, source)
                i += phrase.tokens
                continue
            }
            items += word(tokens, i, marathi)
            i++
        }
        val folded = inContext(holidays(items))
        val english = arrange(folded)
        val changed = folded.filter { it.translated && it.text != it.source }
        if (changed.isEmpty()) return clause
        notes += "translated: " + changed.joinToString(", ") { "${it.source} -> ${it.text.ifEmpty { "-" }}" }
        val tail = clause.substring(tokens.last().end)
        val head = clause.substring(0, tokens.first().start)
        return head + english + tail.replace('\u0964', '?')
    }

    /** The longest run of two or more tokens the glossary knows as one phrase. */
    private fun longestPhrase(tokens: List<Token>, at: Int, marathi: Boolean): Phrase? {
        for (n in minOf(glossary.longest, tokens.size - at) downTo 2) {
            val key = (at until at + n).joinToString(" ") { tokens[it].key }
            glossary.lookup(key, marathi)?.let { return Phrase(it, "", n) }
            // "gudi padwyachi": the case ending hangs on the last word only.
            val last = tokens[at + n - 1]
            val start = key.dropLast(last.key.length)
            val endings = if (last.indic) DEVANAGARI_ENDINGS else LATIN_ENDINGS
            if (last.indic || !known(last.key)) stripped(last.key, endings) { stem ->
                glossary.lookup(start + stem, marathi) ?: glossary.lookup(start + oblique(stem), marathi)
            }?.let { return Phrase(it.first, it.second, n) }
        }
        return null
    }

    private fun word(tokens: List<Token>, at: Int, marathi: Boolean): List<Item> {
        val t = tokens[at]
        if (t.indic) return devanagari(t, marathi)
        val w = t.lower
        // English and the organization's own words win, apart from the small
        // words ("me", "do", "to") that mean something else in this sentence.
        if (w in LOOSE_MARKERS) loose(tokens, at, marathi)?.let { return parts(it, t.text) }
        val capital = t.text[0].isUpperCase() && t.text != t.text.uppercase()
        val marker = isMarker(t)
        if (!marker && (known(w) || w.any { it.isDigit() })) return listOf(plain(t.text))
        glossary.lookup(w, marathi)?.let { if (!capital || marker || at == 0) return parts(it, t.text) }
        if (!capital) {
            stripped(w, LATIN_ENDINGS) { stem -> glossary.lookup(stem, marathi) ?: glossary.lookup(oblique(stem), marathi) ?:
                stem.takeIf { known(it) && it.length > 2 } ?: stem.takeIf { it.length >= 4 }?.let { glossary.bySound(it) } }
                ?.let { (stem, end) -> return ending(stem, end, t.text) }
            if (w.length >= 4) glossary.bySound(w)?.let { return parts(it, t.text) }
        }
        corrected(t)?.let { return listOf(Item(it, Role.WORD, true, t.text)) }
        return listOf(plain(t.text))
    }

    private fun loose(tokens: List<Token>, at: Int, marathi: Boolean): String? {
        val next = tokens.getOrNull(at + 1)?.lower
        return when (tokens[at].lower) {
            // "do din" is two days; "apply do" and "what do i" are not.
            "do", "don", "das", "tin", "nau", "char" ->
                if (next != null && glossary.lookup(next, marathi)?.let { it in UNITS } == true || next in UNITS)
                    glossary.lookup(tokens[at].lower, marathi) else null
            "me", "main" -> if (at == 0) "I" else "in"
            "to", "hi", "na", "la", "ho", "se", "pe", "par", "ka", "ki", "ke", "ko", "ne", "var", "ya", "ye", "tr" ->
                // An English "to" or "hi" next to English words stays what it is.
                if (tokens[at].lower == "to" && next != null && next in english.common) null
                else glossary.lookup(tokens[at].lower, marathi) ?: "-"
            else -> glossary.lookup(tokens[at].lower, marathi)
        }
    }

    private fun devanagari(t: Token, marathi: Boolean): List<Item> {
        val w = t.key
        if (w.all { it.isDigit() }) return listOf(Item(w, Role.WORD, true, t.text))
        glossary.lookup(w, marathi)?.let { return parts(it, t.text) }
        stripped(w, DEVANAGARI_ENDINGS) { stem -> stemLookup(stem, marathi) }
            ?.let { (stem, end) -> return ending(stem, end, t.text) }
        stemLookup(w, marathi)?.let { return parts(it, t.text) }
        // An English word or a name written in Devanagari: match it by sound.
        val latin = romanised(w)
        soundsLike(latin)?.let { return listOf(Item(it, Role.WORD, true, t.text)) }
        stripped(w, DEVANAGARI_ENDINGS) { stem -> soundsLike(romanised(oblique(stem))) }
            ?.let { (stem, end) -> return ending(stem, end, t.text) }
        // Latin letters even when nothing matched, so the checks further on
        // see a subject the documents do not hold and refuse.
        return listOf(Item(latin, Role.WORD, true, t.text))
    }

    private fun stemLookup(w: String, marathi: Boolean): String? =
        glossary.lookup(w, marathi) ?: glossary.lookup(oblique(w), marathi) ?: glossary.byStem(w)

    /** Case endings, longest first; [find] says whether what is left is a word. */
    private fun stripped(w: String, endings: List<Pair<String, String>>, find: (String) -> String?): Pair<String, String>? {
        for ((ending, english) in endings) {
            if (w.length < ending.length + 2 || !w.endsWith(ending)) continue
            find(w.dropLast(ending.length))?.let { return it to english }
        }
        return null
    }

    private fun ending(stem: String, end: String, source: String): List<Item> {
        val first = item(stem, true, source)
        return if (end.isEmpty()) listOf(first) else listOf(first, Item(end, Role.PREPOSITION, true, ""))
    }

    /** "after end" is a verb and the word that belongs in front of its clause. */
    private fun parts(english: String, source: String): List<Item> {
        val cut = english.substringBefore(' ')
        val verb = english.substringAfter(' ', "")
        if ((cut == "after" || cut == "before") && verb in glossary.verbs)
            return listOf(item(verb, true, source), Item(cut, Role.PREPOSITION, true, ""))
        return listOf(item(english, true, source))
    }

    private fun plain(text: String): Item {
        val w = text.lowercase()
        val role = if (w in ENGLISH_BREAKS) Role.BREAK else Role.WORD
        return Item(text, role, false, text)
    }

    private fun item(english: String, translated: Boolean, source: String): Item {
        val role = when {
            english == "-" -> Role.SILENT
            english in QUESTIONS -> Role.QUESTION
            english in PREPOSITIONS -> Role.PREPOSITION
            english in glossary.verbs || english.endsWith(" required") -> Role.VERB
            else -> Role.WORD
        }
        return Item(if (role == Role.SILENT) "" else english, role, translated, source)
    }

    /** One Hindi word covers both a holiday and leave from work. */
    private fun holidays(items: List<Item>): List<Item> {
        if (items.none { it.text in HOLIDAY_CUES }) return items
        return items.map { if (it.text == "leave" && it.translated) Item("holiday", it.role, true, it.source) else it }
    }

    /** "lagta" is what a thing costs, needs or takes; "bharna" pays a fee and
     *  fills in a form. The noun beside it decides. */
    private fun inContext(items: List<Item>): List<Item> {
        val money = items.any { it.role != Role.VERB && it.text.lowercase() in MONEY_WORDS }
        val time = items.any { it.text in TIME_QUESTIONS }
        val form = items.any { it.text.lowercase() in FORM_WORDS } && !money
        val rupees = items.any { it.text == "how many rupees" }
        return items.map {
            when {
                !it.translated -> it
                // "kiti rupayanchya order var": an amount is gone above, not on.
                it.text == "on" && rupees -> Item("above", it.role, true, it.source)
                it.text == "cost" && it.role == Role.VERB && !money -> Item(if (time) "take" else "required", it.role, true, it.source)
                it.text == "pay" && form -> Item("submit", it.role, true, it.source)
                else -> it
            }
        }
    }

    /**
     * English order, roughly: the question first with the thing it counts,
     * and a postposition moved in front of its noun.
     */
    private fun arrange(all: List<Item>): String {
        val items = all.filter { it.role != Role.SILENT }.toMutableList()
        // "kya" opening a sentence asks for yes or no. Before a noun like
        // "documents", or as the only question word, it means "what".
        val first = items.firstOrNull()
        if (first?.text == "what" && first.translated) {
            val other = items.drop(1).any { it.role == Role.QUESTION }
            val can = items.any { it.text == "can" }
            val asksNoun = items.getOrNull(1)?.text in WHAT_NOUNS
            if (other || !asksNoun && items.size > 2) {
                items.removeAt(0)
                if (!other) {
                    items.removeAll { it.text == "can" && it.translated }
                    items.add(0, Item(if (can) "can" else "is", Role.BREAK, true, ""))
                }
            }
        }
        // "..., hai kya" closing a sentence asks for yes or no as well.
        if (items.size > 3 && items.last().let { it.text == "what" && it.translated } && items.dropLast(1).none { it.role == Role.QUESTION }) {
            items.removeAt(items.lastIndex)
            if (items.removeAll { it.text == "can" && it.translated }) items.add(0, Item("can", Role.BREAK, true, ""))
        }
        val q = items.indexOfFirst { it.role == Role.QUESTION && it.translated }
        // A second question word belongs to a second question: keep its order.
        val lead = ArrayList<String>()
        val rest: List<Item>
        if (q >= 0 && items.take(q).none { it.text.lowercase() in ENGLISH_QUESTIONS }) {
            var end = q + 1
            val noun = ArrayList<Item>()
            if (items[q].text in TAKES_NOUN) {
                while (end < items.size && noun.size < 3 && items[end].role == Role.WORD &&
                    items[end].text !in NOT_COUNTED) noun += items[end++]
            }
            var from = q
            val bound = ArrayList<Item>()
            if (q > 0 && items[q - 1].text in BOUNDS) { bound += items[q - 1]; from = q - 1 }
            else if (end < items.size && noun.isEmpty() && items[end].text in BOUNDS) bound += items[end++]
            val prep = items.getOrNull(end)?.takeIf { it.role == Role.PREPOSITION && it.translated }
            if (prep != null) end++
            val after = prep?.text in AFTER_QUESTION
            if (prep != null && !after) lead += when {
                "rupees" !in items[q].text -> prep.text
                prep.text == "until" -> "up to"
                else -> prep.text
            }
            // "notice period kitna hai": what is counted stands just before.
            val adjacent = noun.isNotEmpty()
            if (!adjacent && items[q].text in TAKES_NOUN) {
                while (from > 0 && noun.size < 5 && items[from - 1].role == Role.WORD &&
                    items.take(from).none { it.role == Role.BREAK }) noun.add(0, items[--from])
            }
            rest = items.subList(0, from) + items.subList(end, items.size)
            lead += amount(items[q].text, noun, adjacent)
            if (!adjacent && prep == null && items[q].text in TAKES_IS && rest.none { it.role == Role.VERB }) lead += "is"
            lead += bound.map { it.text }
            lead += noun.mapIndexed { i, it -> if (i == noun.lastIndex && lead.any { l -> l == "how many" }) plural(it.text) else it.text }
            if (prep != null && after) lead += prep.text
        } else rest = items
        return (lead + prepositionsFirst(rest)).filter { it.isNotEmpty() }
            .let { words -> words.filterIndexed { i, w -> i == 0 || !w.equals(words[i - 1], ignoreCase = true) } }
            .joinToString(" ")
    }

    private fun prepositionsFirst(items: List<Item>): List<String> {
        val out = ArrayList<String>()
        val group = ArrayList<Item>()
        var clauseStart = 0
        fun flush() { clauseStart = out.size; out += group.map { it.text }; group.clear() }
        for ((i, it) in items.withIndex()) {
            when {
                it.role == Role.PREPOSITION && it.translated -> {
                    val last = group.lastOrNull()?.text
                    val verb = items.getOrNull(i - 1)?.takeIf { p -> p.role == Role.VERB }
                    when {
                        // "two days before", but "after two days".
                        last in UNITS && it.text == "before" -> { flush(); out += it.text }
                        group.isEmpty() && verb != null && it.text in AFTER_QUESTION -> out.add(clauseStart, it.text)
                        group.isEmpty() && verb != null && out.lastOrNull() == verb.text ->
                            out.add(out.lastIndex, if (it.text == "for") "to" else it.text)
                        group.isEmpty() -> out += it.text
                        else -> {
                            // "hostel gate / on weekend / at night": a time
                            // word is a phrase of its own.
                            val keep = if (last in TIME_WORDS) {
                                val n = group.asReversed().takeWhile { g -> g.text in TIME_WORDS || g.text in NUMBERS || g.text.all { c -> c.isDigit() } }.size
                                group.subList(group.size - n, group.size).toList()
                            } else group.toList()
                            repeat(keep.size) { group.removeAt(group.lastIndex) }
                            flush()
                            out += it.text
                            out += keep.map { k -> k.text }
                        }
                    }
                }
                it.role == Role.WORD -> group += it
                else -> { flush(); out += it.text }
            }
        }
        flush()
        return out
    }

    /** Hindi and Marathi do not mark "many" against "much"; the noun does. */
    private fun amount(question: String, noun: List<Item>, adjacent: Boolean): String {
        if (question != "how much" && question != "how many") return question
        val head = noun.lastOrNull()?.text?.lowercase()?.substringAfterLast(' ') ?: return if (question == "how many") "how much" else question
        return when {
            head in COUNTED || plural(head) in COUNTED -> "how many"
            question == "how many" && adjacent && head !in UNCOUNTED -> "how many"
            else -> "how much"
        }
    }

    private fun plural(word: String): String = if ("${word.lowercase().substringAfterLast(' ')}s" in COUNTED) word + "s" else word

    // --- spelling --------------------------------------------------------

    private fun spell(clause: String, tokens: List<Token>, opening: Boolean, notes: MutableList<String>): String {
        val out = StringBuilder()
        var from = 0
        val shouting = clause == clause.uppercase()
        for ((i, t) in tokens.withIndex()) {
            val fixed = shorthand(tokens, i) ?: itemName(tokens, i) ?: borrowed(t) ?: corrected(t, shouting, opening) ?: continue
            if (fixed == t.text) continue
            out.append(clause, from, t.start).append(fixed)
            from = t.end
            notes += "spelling: ${t.text} -> $fixed"
        }
        return if (from == 0) clause else out.append(clause, from, clause.length).toString()
    }

    /** One Hindi or Marathi noun in an English sentence: "sutti policy". */
    private fun borrowed(t: Token): String? =
        if (t.lower.length < 5 || t.text[0].isUpperCase() || known(t.lower)) null
        else glossary.lookup(t.lower, true)?.takeIf { item(it, true, "").role == Role.WORD }

    /** Digits and letters standing in for a word, only where that is plain. */
    private fun shorthand(tokens: List<Token>, i: Int): String? {
        val prev = tokens.getOrNull(i - 1)?.lower?.let { glossary.short(it) ?: it }
        val next = tokens.getOrNull(i + 1)?.lower
        return when (tokens[i].lower) {
            "4" -> "for".takeIf { next != null && (prev in BEFORE_FOR && next in AFTER_FOR ||
                // "need 4 copies" counts something; "apply 4 bonafide" does not.
                prev in setOf("apply", "register", "eligible") && next.last().isLetter() && !next.endsWith("s")) }
            "2" -> "to".takeIf { prev in BEFORE_TO && next != null && next in AFTER_TO }
            "no" -> "number".takeIf { next == null && prev in NUMBERED }
            else -> null
        }
    }

    /**
     * "dhara quite" for "Dhara Quiet": both are good English words, and only
     * the item's own name says which was meant.
     */
    private fun itemName(tokens: List<Token>, i: Int): String? {
        val prev = tokens.getOrNull(i - 1)?.lower ?: return null
        val w = tokens[i].lower
        val seconds = itemWords[prev] ?: return null
        if (w.length < 4 || w in seconds || w.any { !it.isLetter() } || w !in SWAPPED && known(w) && w in vocabulary) return null
        return seconds.filter { it.length >= 4 && it[0] == w[0] && it.toSortedSet() == w.toSortedSet() && distance(it, w, 2) <= 2 }
            .singleOrNull()
    }

    private val itemWords: Map<String, Set<String>> by lazy {
        phrases.map { it.lowercase().split(' ') }.filter { it.size == 2 }
            .groupBy({ it[0] }, { it[1] }).mapValues { it.value.toSet() }
    }

    private fun corrected(t: Token, shouting: Boolean = false, opening: Boolean = false): String? {
        val w = t.lower
        if (t.indic || w in names) return null
        if (w in vocabulary) return null
        val shout = shouting && t.text.length > 1
        // "CITA" among small letters is somebody's abbreviation.
        if (!shout && t.text.length > 1 && t.text == t.text.uppercase() && t.text.any { it.isLetter() }) return null
        val capital = t.text[0].isUpperCase() && !shout
        // A real word that is the wrong word: only when the documents never
        // use it and do use its twin.
        MIXED_UP[w]?.let { if (it in vocabulary) return it }
        glossary.short(w)?.let { if (!capital || t.start == 0) return it }
        if (!shout && !capital) unglued(w)?.let { return it }
        if (w.length < 4 || !w.all { it in 'a'..'z' }) return null
        if (w in english.common || w in english.rare && !soundsExactly(w)) return null
        if (derived(w)) return null
        // A capital is a name unless the documents hold one said the same way.
        if (capital && (w.length < 6 || !opening || t.start > 0)) return if (w.length < 6) null else nearest(w, exactSound = true)?.takeIf { it in vocabulary }
        return nearest(w, exactSound = false)
    }

    private fun known(w: String) = w in vocabulary || w in names || w in english.common || w in english.rare

    /** "reapplied", "lockers": a good word whose base is known. */
    private fun derived(w: String): Boolean {
        val bases = ArrayList<String>()
        // British spellings of words the list holds in American.
        if (known(w.replace("is", "iz")) || known(w.replace("our", "or")) || known(w.replace("ys", "yz"))) return true
        for (p in listOf("non", "un", "re", "pre", "dis", "over", "under", "out", "mis", "inter", "co")) if (w.startsWith(p)) bases += w.removePrefix(p)
        for (b in bases + w) {
            if (b != w && b.length > 3 && known(b)) return true
            if ((b.endsWith("ies") || b.endsWith("ied")) && b.length > 5 && known(b.dropLast(3) + "y")) return true
            for (s in listOf("s", "ed", "d", "ing", "er", "r", "ly", "ness", "able", "ers", "y", "al")) {
                if (!b.endsWith(s)) continue
                val base = b.dropLast(s.length)
                if (base.length < 3 || s == "s" && base.last() == 's') continue
                if ((s == "d" || s == "r") && base.last() != 'e') continue
                if (known(base)) return true
                if (s in VOWEL_ENDINGS && (known(base + "e") && base.length > 3 || base.length > 4 && base.last() == base[base.length - 2] && known(base.dropLast(1)))) return true
            }
        }
        return false
    }

    private fun soundsExactly(w: String) = soundIndex[spokenKey(w)]?.any { it in vocabulary && it != w } == true

    private val soundIndex: Map<String, List<String>> by lazy { targets.groupBy { spokenKey(it) } }

    /** What a misspelling may become. Never a person's name from the tables. */
    private val targets: List<String> by lazy {
        (vocabulary.filter { it.length >= 3 && it !in names && it.all { c -> c in 'a'..'z' } } + english.common.filter { it.length >= 4 })
            .distinct()
    }

    private val targetsByLength: Map<Int, List<String>> by lazy { targets.groupBy { it.length } }

    /**
     * The one word [w] must have been, or null when two would do. One slip for
     * a short word, two from eight letters up; a word that sounds the same
     * ("pasword") beats one that is merely as near.
     */
    private fun nearest(w: String, exactSound: Boolean): String? {
        val limit = if (w.length >= 8) 2 else 1
        val spoken = spokenKey(w)
        val bones = consonants(w)
        val scored = ArrayList<Pair<String, Double>>()
        for (n in w.length - limit..w.length + limit) for (c in targetsByLength[n].orEmpty()) {
            if (c[0] != w[0] && !(c.length == w.length && c[0] == w[1] && c[1] == w[0])) continue
            val d = distance(w, c, limit)
            if (d > limit) continue
            var score = d.toDouble()
            val sameBones = consonants(c) == bones
            if (spokenKey(c) == spoken) score -= 0.6 else if (sameBones) score -= 0.3
            else if (d == 1 && c.length == w.length && c.toList().sorted() == w.toList().sorted()) score -= 0.3
            // A changed consonant in a short word is a different word:
            // "tata" is not "data", "coep" is not "cope".
            if (w.length < 6 && !sameBones && score >= 1.0) continue
            if (d == 2 && !sameBones && w.length < 9) continue
            if (c in vocabulary) score -= 0.25
            if (c in english.common) score -= 0.1
            scored += c to score
        }
        if (exactSound) scored.removeAll { spokenKey(it.first) != spoken }
        scored.sortBy { it.second }
        val best = scored.firstOrNull() ?: return null
        val rival = scored.getOrNull(1) ?: return best.first
        if (rival.second - best.second >= 0.2) return best.first
        // "scholarship" and "scholarships" are one answer, not two.
        val near = scored.filter { it.second - best.second < 0.2 }.map { it.first }
        val short = near.minByOrNull { it.length }!!
        return best.first.takeIf { near.all { n -> n == short || n == short + "s" || n == short + "es" } }
    }

    /** "lastdate", "khet500": two known words with the space left out. */
    private fun unglued(w: String): String? {
        val number = LETTERS_THEN_DIGITS.matchEntire(w)
        if (number != null) {
            val (letters, digits) = number.destructured
            val item = "$letters $digits" in phrases
            return "$letters $digits".takeIf { item || letters in SPACED_NUMBERS && digits.length <= 2 }
        }
        if (w.length < 6 || !w.all { it in 'a'..'z' } || w in english.common || w in english.rare || derived(w)) return null
        val cuts = (3..w.length - 3).filter { cut ->
            val a = w.substring(0, cut); val b = w.substring(cut)
            a in vocabulary && b in vocabulary && a in english.common && b in english.common
        }
        val cut = cuts.singleOrNull() ?: return null
        // One wrong letter explains it just as well: leave that to spelling.
        if (targetsByLength[w.length].orEmpty().any { distance(w, it, 1) <= 1 }) return null
        return w.substring(0, cut) + " " + w.substring(cut)
    }

    private fun soundsLike(latin: String): String? {
        val key = consonants(latin)
        if (key.length < 3 && latin.length < 5 || key.length < 2) return null
        return bones[key]?.let { pick(latin, it.filter { w -> w in vocabulary }, maxOf(1, latin.length / 3)) ?: pick(latin, it, 1) }
    }

    /** Vowels are written loosely across scripts, so consonants choose the
     *  candidates and the vowels only choose between them. */
    private fun pick(latin: String, candidates: List<String>, limit: Int): String? {
        val scored = candidates.map { it to distance(vowelled(latin), vowelled(it), 6) }.sortedBy { it.second }
        val best = scored.firstOrNull() ?: return null
        if (best.second > limit) return null
        if (scored.size > 1 && scored[1].second == best.second) return null
        return best.first
    }

    private val bones: Map<String, List<String>> by lazy {
        (vocabulary.filter { w -> w.all { it in 'a'..'z' } } + english.common).distinct()
            .filter { it.length >= 3 }.groupBy { consonants(it) }
    }

    private fun dropGreeting(text: String, notes: MutableList<String>): String {
        val m = GREETING.find(text) ?: return text
        val rest = text.substring(m.range.last + 1)
        if (rest.trim().split(' ').size < 4) return text
        notes += "greeting dropped"
        return rest.replace(TRAILING_FILLER, "")
    }

    // --- tables ----------------------------------------------------------

    internal class English(lines: List<String>) {
        private val cut = lines.indexOf("#").let { if (it < 0) lines.size else it }
        /** Most frequent first. */
        val common: Set<String> = lines.subList(0, cut).filterTo(LinkedHashSet()) { it.isNotEmpty() }
        /** Real words that an office notice is unlikely to use. */
        val rare: Set<String> = lines.drop(cut + 1).filterTo(HashSet()) { it.isNotEmpty() }
    }

    internal class Glossary(lines: Sequence<String>) {
        private val hindi = HashMap<String, String>()
        private val marathi = HashMap<String, String>()
        private val loan = HashMap<String, String>()
        private val short = HashMap<String, String>()
        val size: Int
        var longest = 1
            private set

        init {
            var n = 0
            for (line in lines) {
                if (line.startsWith("#")) continue
                val c = line.split('\t')
                if (c.size != 3) continue
                val key = if (isDevanagari(c[0])) normal(c[0]) else c[0].lowercase()
                when (c[1]) {
                    "hi" -> hindi; "mr" -> marathi; "loan" -> loan; else -> short
                }.putIfAbsent(key, c[2])
                longest = maxOf(longest, key.count { it == ' ' } + 1)
                n++
            }
            size = n
        }

        val onlyHindi: Set<String> = hindi.keys - marathi.keys
        val onlyMarathi: Set<String> = marathi.keys - hindi.keys

        /** English that came from a verb, so not a thing to be counted. */
        val verbs: Set<String> = setOf(
            "get", "pay", "do", "give", "take", "cost", "come", "go", "sit", "stay", "keep", "say", "tell", "see",
            "eat", "buy", "sell", "return", "send", "bring", "write", "read", "call", "use", "quit", "repair", "break",
            "lose", "hold", "allowed", "join", "start", "end", "open", "close", "pass", "fail", "cancel", "fall",
            "lift", "wear", "resign", "deduct", "operate", "gather", "ask", "meet", "inform", "apply", "submit", "required", "can", "caught", "change", "failed", "passed",
        )

        fun lookup(key: String, preferMarathi: Boolean): String? =
            (if (preferMarathi) marathi[key] ?: hindi[key] else hindi[key] ?: marathi[key]) ?: loan[key]

        fun isIndianLatin(word: String): Boolean = word in hindi || word in marathi

        fun short(word: String): String? = short[word]

        /** Two spellings of one sound ("chhutti", "chuti") share a key. A key
         *  that two meanings share answers nothing. */
        private val sounds: Map<String, String> by lazy {
            unambiguous((hindi.entries + marathi.entries + loan.entries).filter { ' ' !in it.key }.map { (k, v) ->
                looseKey(if (isDevanagari(k)) romanised(k) else k) to v
            }.filter { it.first.length >= 3 })
        }

        fun bySound(word: String): String? = sounds[looseKey(word)]

        private val stems: Map<String, String> by lazy {
            unambiguous((hindi.entries + marathi.entries + loan.entries)
                .filter { ' ' !in it.key && isDevanagari(it.key) }.map { (k, v) -> bareStem(k) to v }
                .filter { it.first.length >= 3 })
        }

        fun byStem(word: String): String? = stems[bareStem(word)]

        private fun unambiguous(pairs: List<Pair<String, String>>): Map<String, String> =
            pairs.groupBy({ it.first }, { it.second }).filter { it.value.distinct().size == 1 }.mapValues { it.value[0] }
    }

    companion object {
        /** Read once, on the first question that needs it. */
        internal val glossary: Glossary by lazy { Glossary(resource("lang/glossary.tsv").lineSequence()) }
        internal val english: English by lazy { English(resource("lang/english.txt").lines()) }

        private fun resource(path: String): String =
            (QuestionRepair::class.java.classLoader?.getResourceAsStream(path) ?: error("$path is not in this build"))
                .bufferedReader().use { it.readText() }

        private val WORD_OR_CODE = Regex("[a-z0-9]+")

        /** The words of a text, for building a vocabulary. */
        fun wordsOf(text: String): Sequence<String> = WORD_OR_CODE.findAll(text.lowercase()).map { it.value }

        private val TOKEN = Regex("""[\u0900-\u0963\u0966-\u097F]+(?:[-:][\u0900-\u0963\u0966-\u097F]+)*|[A-Za-z0-9]+(?:['’./\-&][A-Za-z0-9]+)*[%+]?""")
        private val CLAUSE_END = Regex("""[?!;\u0964\n]+\s*|(?<!\d),\s*|,\s+|\.\s+|\s+(?=(?:aur|ani|aani|और|आणि)\s+(?:kab|kitna|kitni|kitne|kya|kahan|kaise|kiti|kadhi|kay|kuthe|कब|कितना|कितनी|कितने|क्या|कहां|कैसे|किती|कधी|काय|कुठे)(?!\S))""")
        private val LETTERS_THEN_DIGITS = Regex("([a-z]{3,})([0-9]{1,4})")
        private val GREETING = Regex(
            """^\s*(?:(?:hello|hi|hey|good (?:morning|afternoon|evening)|namaste|namaskar|respected|dear|sir|madam|maam|ma'am|sorry to (?:disturb|bother) you|excuse me)\b[\s,.!]*)+(?:actually\b[\s,]*)?""",
            RegexOption.IGNORE_CASE)
        private val TRAILING_FILLER = Regex("""\s+for that only(?=[\s?.!]*$)""", RegexOption.IGNORE_CASE)

        private fun String.set(): Set<String> = split(Regex("[,\n]")).map { it.trim() }.filterTo(HashSet()) { it.isNotEmpty() }

        /** Mean something in an Indian-language sentence and something else in
         *  an English one. One of these alone proves nothing. */
        private val LOOSE_MARKERS =
            "me,main,do,don,das,tin,nau,char,to,hi,na,la,ho,se,pe,par,ka,ki,ke,ko,ne,var,ya,ye,tr,bhi,wala,mat,sab,log,din,cha,chi,che,band,le,de,aat,tar,ta,ti,te".set()

        /** Sure even if some name in the documents is spelled the same. */
        private val SURE_MARKERS = "hai,ahe,aahe,kab,kya,kitna,kitni,kitne,kiti,kadhi,madhe,sathi,liye,chahiye".set()

        private val FUNCTION_WORDS: Set<String> by lazy {
            """hai,hain,hoga,hogi,hota,hoti,hote,ahe,aahe,ahet,aahet,asto,aste,asta,asel,hoto,kab,kabhi,kitna,kitni,kitne,kitnaa,kitnee,ktna,
            kiti,kitee,kitichi,kitila,kadhi,kadhee,kevha,kevhaa,kya,kyaa,kay,kaay,kahan,kaha,kidhar,kuthe,kothe,kaun,kaunsa,kaunsi,kaunse,konsa,konsi,
            kon,koni,konala,kunala,konakade,konta,konti,konte,kontya,kaise,kese,kaisa,kaisi,kasa,kashi,kase,kyon,kyu,kyun,kis,kisko,kise,kiska,kiski,
            madhe,madhye,madhil,mein,mei,sathi,saathi,saati,liye,ke,pasun,paryant,parynt,nantar,baad,pehle,pahle,aadhi,adhi,purvi,shivay,bina,sobat,
            milega,milegi,milta,milti,milte,milega,milel,milte,milto,milnar,milali,lagta,lagti,lagega,lagegi,lagte,lagto,lagtat,lagel,lagnar,lagat,
            chahiye,chaiye,chahie,pahije,pahijet,sakta,sakti,sakte,shakto,shakte,shakta,nahi,nahin,nhi,naahi,nako,karna,karne,karaycha,karaychi,karava,karaycha,karaychay,
            batao,bataiye,sanga,mera,meri,mere,mujhe,maza,mazi,maze,mazya,majha,majhi,aamcha,amchya,kahi,kuch,koi,aani,ani,aur,kinva,agar,jar,peksha,pekshi,jyada,zyada,
            zala,zali,zale,jhala,gela,geli,gele,gaya,gayi,gaye,deto,dete,dena,dene,dete,dyava,dyavi,bharaycha,bharaychi,bharava,bharavi,bharna,bharni,kaam,divas,chutti,sutti,tak""".set()
        }

        private val QUESTIONS = """how many,how much,how many people,how much money,how many rupees,how many days,how long,how many times,what percentage,
            what time,when,until when,from when,last date by when,what date,which day,where,who,whom,whose,which,what,what is,what happens,what to do,how,why""".set()
        private val PREPOSITIONS =
            "in,within,on,above,for,from,until,after,before,without,with,about,more than,less than,than,under,between,inside,outside,near".set()
        private val ENGLISH_QUESTIONS = "how,what,when,where,who,which,why,whose".set()
        private val ENGLISH_BREAKS = """how,what,when,where,who,which,why,is,are,was,were,the,a,an,of,for,in,on,at,to,from,by,with,and,or,if,
            before,after,can,do,does,will,should,i,my,we,you,apply,submit,pay,get""".set()
        private val TAKES_NOUN = "how many,how much,which,what percentage,what,whose".set()
        private val TAKES_IS = "how much,when,where,who,what,which,how long,what percentage,what time,what date,which day".set()
        private val AFTER_QUESTION = "before,after".set()
        private val BOUNDS = "minimum,maximum,total".set()
        private val NOT_COUNTED = "not,if,and,or,but,now,required,free,late,necessary,available,every,per day,per month,per week,per year,per night,per hour,per person".set()
        private val WHAT_NOUNS = """documents,document,papers,time,rule,rules,process,reason,name,number,price,cost,fee,date,condition,conditions,benefits,
            subject,address,punishment,fine,penalty,eligibility,limit,required,do,happens,charge,charges,timing,rate,information,difference""".set()
        private val COUNTED = """days,months,weeks,years,hours,minutes,times,acres,units,characters,letters,students,employees,workers,rooms,books,people,persons,
            pumps,vehicles,guests,documents,lectures,subjects,quotations,quotes,copies,pets,cats,dogs,dealers,suppliers,customers,litres,metres,kilometres,floors,
            courses,credits,companies,members,warehouses,products,rupees,passed,failed,holidays,leaves,boys,girls,children,chairs,seats,buses,labs,teachers,departments,scholarships,exams,shifts""".set()
        private val UNCOUNTED = "fee,fees,fine,price,salary,rent,charge,cost,deposit,money,attendance,time,loan,discount,margin,interest,bonus,allowance,limit,amount,refund,maintenance,warranty,stock,cgpa".set()
        private val MONEY_WORDS = "fine,charge,charges,fee,fees,money,rupees,price,cost,rent,deposit,how much money,how many rupees,rate,penalty,amount".set()
        private val TIME_QUESTIONS = "how long,how many days".set()
        private val FORM_WORDS = "form,application,application form,online form".set()
        private val UNITS = "day,days,month,months,year,years,week,hour,hours,minutes,rupees,thousand,hundred,lakh,din,mahine,saal,divas,mahine,ghante,times,percent,acres,people,books".set()
        private val TIME_WORDS = "night,morning,afternoon,evening,weekend,weekends,weekdays,today,tomorrow,day,days,week,month,months,year,years,hour,hours,Sunday,Saturday,Friday,sunday,saturday,friday,monday,tuesday,wednesday,thursday,holiday,lunch".set()
        private val NUMBERS = "one,two,three,four,five,six,seven,eight,nine,ten,fifteen,twenty,thirty,hundred,thousand,half".set()
        private val HOLIDAY_CUES = """Holi,Diwali,Dussehra,Ganesh Chaturthi,Gudi Padwa,Christmas,Republic Day,Independence Day,Maharashtra Day,Eid,Good Friday,
            Makar Sankranti,Constitution Day,Shivaji Jayanti,Ambedkar Jayanti,Gandhi Jayanti,Mahavir Jayanti,Buddha Purnima,Ram Navami,
            Raksha Bandhan,Muharram,Anant Chaturdashi,Janmashtami,holi,diwali,christmas,eid,festival,college,school""".set()

        private val NUMBERED = "phone,helpline,contact,mobile,telephone,whatsapp,emergency,extension".set()
        private val BEFORE_FOR = "last date,date,fine,fee,fees,apply,pay,rate,price,need,needed,required,valid,eligible,charges,charge,deadline,documents,form,room,hostel,register,wait,ask,time,limit,cost".set()
        private val AFTER_FOR = "the,a,an,my,this,late,exam,exams,admission,hostel,scholarship,leave,registration,placement,bus,library,wedding,dealer,dealers,warranty,passing,getting,appearing,all,new,everyone,me,us".set()
        private val BEFORE_TO = "how,want,need,have,date,when,where,able,eligible,allowed,like,time,going".set()
        private val AFTER_TO = "apply,pay,get,register,submit,go,do,claim,renew,return,join,take,cancel,buy,book,start,contact,ask,reach,enter,use,make,see,report,check,collect".set()

        private val SPACED_NUMBERS = "sem,semester,div,year,unit,block,flat,class,level,room".set()
        /** Words people type for one another. */
        private val MIXED_UP = mapOf("collage" to "college", "collages" to "colleges", "stationary" to "stationery",
            "loosing" to "losing", "advise" to "advice", "sallary" to "salary", "raging" to "ragging", "ruff" to "rough")
        private val SWAPPED = "quite".set()
        private val VOWEL_ENDINGS = "ed,ing,er,ers,able".set()

        private val LATIN_ENDINGS: List<Pair<String, String>> = listOf(
            "chyasathi" to "for", "chyamadhe" to "in", "nantar" to "after", "paryant" to "until", "parynt" to "until", "madhil" to "in", "madhye" to "in",
            "saathi" to "for", "sathi" to "for", "madhe" to "in", "pasun" to "from", "kadun" to "from", "kade" to "with", "shivay" to "without", "peksha" to "than",
            "anchya" to "", "ancha" to "", "anchi" to "", "anche" to "", "anna" to "", "anni" to "", "chya" to "", "cha" to "", "chi" to "", "che" to "", "var" to "on", "la" to "", "na" to "", "ne" to "", "t" to "in",
        )
        private val DEVANAGARI_ENDINGS: List<Pair<String, String>> = listOf(
            "च्यासाठी" to "for", "ांसाठी" to "for", "साठी" to "for", "ानंतर" to "after", "नंतर" to "after", "ांपर्यंत" to "until", "ापर्यंत" to "until", "पर्यंत" to "until",
            "ांमध्ये" to "in", "ामध्ये" to "in", "मध्ये" to "in", "मधील" to "in", "मधे" to "in", "मधून" to "from", "ापासून" to "from", "पासून" to "from", "ाकडून" to "from", "कडून" to "from", "ाकडे" to "with", "कडे" to "with",
            "ाशिवाय" to "without", "शिवाय" to "without", "ापेक्षा" to "than", "पेक्षा" to "than", "ाआधी" to "before", "आधी" to "before", "ापूर्वी" to "before", "पूर्वी" to "before", "ाबद्दल" to "about", "बद्दल" to "about", "ाबाहेर" to "outside", "बाहेर" to "outside", "ाजवळ" to "near",
            "ांच्या" to "", "ाच्या" to "", "च्या" to "", "ांचा" to "", "ांची" to "", "ांचे" to "", "ांचं" to "", "ाचा" to "", "ाची" to "", "ाचे" to "", "ाचं" to "", "चा" to "", "ची" to "", "चे" to "", "चं" to "",
            "ांना" to "", "ांनी" to "", "ाला" to "", "ला" to "", "ाने" to "", "ने" to "", "नी" to "", "ावर" to "on", "वर" to "on", "ांत" to "in", "ात" to "in", "त" to "in", "हून" to "from",
        ).map { (a, b) -> normal(a) to b }.sortedByDescending { it.first.length }

        // --- script and sound --------------------------------------------

        private fun isDevanagari(s: String) = s.any { it in '\u0900'..'\u097F' }

        /** One spelling for the many ways the same Devanagari word is typed. */
        internal fun normal(s: String): String = buildString {
            for (c in Normalizer.normalize(s, Normalizer.Form.NFD)) when (c) {
                '\u093C', '\u200C', '\u200D', '\u0903' -> Unit
                // A loose "ॅ" typed after "ा" is the one letter "ॉ".
                '\u0945' -> if (endsWith("ा")) { setLength(length - 1); append('\u094B') } else append('\u0947')
                '\u0901' -> append('\u0902')
                '\u0949' -> append('\u094B')
                '\u0972' -> append('\u090F')
                '\u090D' -> append('\u090F')
                '\u0911' -> append('\u0913')
                '\u0940' -> append('\u093F')
                '\u0942' -> append('\u0941')
                '\u0908' -> append('\u0907')
                '\u090A' -> append('\u0909')
                in '\u0966'..'\u096F' -> append('0' + (c - '\u0966'))
                else -> append(c)
            }
        }

        /** "विद्यार्थ्या" -> "विद्यार्थी": the form a case ending hangs on. */
        private fun oblique(w: String): String = when {
            w.endsWith("्या") -> w.dropLast(3) + "ि"
            w.length > 4 && w.endsWith("ya") -> w.dropLast(2) + "a"
            w.endsWith("ा") || w.endsWith("े") || w.endsWith("ं") -> w.dropLast(1)
            else -> w
        }

        private const val SIGNS = "ािुृेैोौं्"

        private fun bareStem(w: String): String {
            var s = w
            for (e in listOf("ियों", "ियां", "्यां", "्या", "ओं", "एं")) if (s.length > e.length + 2 && s.endsWith(e)) return s.dropLast(e.length)
            while (s.length > 3 && s.last() in SIGNS) s = s.dropLast(1)
            return s
        }

        private val CONSONANTS = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n", 'च' to "ch", 'छ' to "ch", 'ज' to "j", 'झ' to "z", 'ञ' to "n",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n", 'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "f", 'ब' to "b", 'भ' to "bh", 'म' to "m", 'य' to "y", 'र' to "r", 'ल' to "l", 'ळ' to "l", 'व' to "v",
            'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h", 'ऱ' to "r",
        )
        private val VOWELS = mapOf('अ' to "a", 'आ' to "a", 'इ' to "i", 'उ' to "u", 'ऋ' to "ru", 'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au")
        private val VOWEL_SIGNS = mapOf('ा' to "a", 'ि' to "i", 'ु' to "u", 'ृ' to "ru", 'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au")

        internal fun romanised(word: String): String {
            val w = normal(word)
            val out = StringBuilder()
            for ((i, c) in w.withIndex()) {
                val k = CONSONANTS[c]
                val next = w.getOrNull(i + 1)
                when {
                    k != null -> {
                        out.append(k)
                        // The unwritten "a", silent at the end of a word.
                        if (next != null && next !in VOWEL_SIGNS && next != '्') out.append('a')
                    }
                    c in VOWELS -> out.append(VOWELS[c])
                    c in VOWEL_SIGNS -> out.append(VOWEL_SIGNS[c])
                    c == '\u0902' -> out.append('n')
                    c.isDigit() || c == '-' -> out.append(c)
                }
            }
            return out.toString()
        }

        private fun folded(w: String): String {
            val s = StringBuilder()
            var i = 0
            while (i < w.length) {
                val c = w[i]
                val n = w.getOrNull(i + 1)
                when {
                    c == 'c' && n == 'h' -> { s.append('c'); i++ }
                    c == 'p' && n == 'h' -> { s.append('f'); i++ }
                    c == 's' && n == 'h' -> { s.append('s'); i++ }
                    c in "gkbdtj" && n == 'h' -> { s.append(if (c == 'g') 'g' else c); i++ }
                    c == 'c' && n == 'k' -> { s.append('k'); i++ }
                    c == 'c' -> s.append(if (n == 'e' || n == 'i' || n == 'y') 's' else 'k')
                    c == 'q' -> s.append('k')
                    c == 'x' -> s.append("ks")
                    c == 'z' -> s.append('s')
                    c == 'w' -> s.append('v')
                    else -> s.append(c)
                }
                i++
            }
            return s.toString().replace("tion", "sn").replace("sion", "sn")
        }

        private fun undoubled(s: String) = s.filterIndexed { i, c -> i == 0 || c != s[i - 1] }

        /** Doubled letters and silent h only: two spellings said alike. */
        internal fun spokenKey(w: String): String = undoubled(folded(w))

        /** For Hindi and Marathi in Latin letters. */
        private fun looseKey(w: String): String =
            undoubled(folded(w.replace("aa", "a").replace("ee", "i").replace("oo", "u").replace("chh", "ch")).replace("y", "i"))
                .let { it.take(1) + it.drop(1).dropLast(1).replace("a", "") + it.drop(1).takeLast(1) }

        internal fun consonants(w: String): String {
            val f = folded(w)
            val tail = f.drop(1).filter { it !in "aeiouyvh" }
            val head = f.take(1).let { if (it in "aeiou") "a" else it }
            return undoubled(head + tail)
        }

        private fun vowelled(w: String) = undoubled(folded(w).replace("y", "i").replace("ee", "i").replace("oo", "u"))

        /** Damerau-Levenshtein, giving up once past [limit]. */
        internal fun distance(a: String, b: String, limit: Int): Int {
            if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
            var before = IntArray(b.length + 1)
            var last = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val row = IntArray(b.length + 1)
                row[0] = i
                var least = i
                for (j in 1..b.length) {
                    val change = if (a[i - 1] == b[j - 1]) 0 else 1
                    var d = minOf(row[j - 1] + 1, last[j] + 1, last[j - 1] + change)
                    if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d = minOf(d, before[j - 2] + 1)
                    row[j] = d
                    least = minOf(least, d)
                }
                if (least > limit) return limit + 1
                before = last
                last = row
            }
            return last[b.length]
        }
    }
}

/** Collects the words one organization uses, for [QuestionRepair]. */
internal object RepairWords {

    fun build(db: BrainDb, hybrid: HybridSearch, pack: OrgPack): QuestionRepair {
        val words = HashSet<String>()
        db.conn.query("SELECT content FROM chunks") { it.getText(0) }
            .forEach { words += QuestionRepair.wordsOf(it) }
        hybrid.userTexts().forEach { words += QuestionRepair.wordsOf(it) }

        // Vendors and people the relation graph knows by name.
        (column(db, "graph_edges", "src") + column(db, "graph_edges", "dst")).forEach { words += QuestionRepair.wordsOf(it) }

        val names = HashSet<String>()
        val phrases = HashSet<String>()
        when (val records = pack.records) {
            is OrgPack.Records.Table -> {
                val spec = records.spec
                for (column in spec.texts) {
                    column(db, spec.table, column.sql).forEach {
                        phrases += it.lowercase()
                        words += QuestionRepair.wordsOf(it)
                    }
                }
            }
            is OrgPack.Records.StudentResults -> {
                column(db, "students", "name").forEach { names += QuestionRepair.wordsOf(it) }
                column(db, "student_subjects", "subject_code").forEach { words += QuestionRepair.wordsOf(it) }
            }
            OrgPack.Records.None -> Unit
        }
        // A surname that is also in a notice stays a surname.
        return QuestionRepair(words, names - QuestionRepair.english.common, phrases)
    }

    private fun column(db: BrainDb, table: String, sql: String): List<String> = runCatching {
        db.conn.query("SELECT DISTINCT $sql FROM $table WHERE $sql IS NOT NULL") { it.getText(0) }
    }.getOrElse { emptyList() }
}

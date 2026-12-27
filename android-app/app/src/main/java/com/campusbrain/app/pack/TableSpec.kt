package com.campusbrain.app.pack

import org.json.JSONObject

/**
 * One table, described well enough to answer questions about it.
 *
 * The words are the pack author's: what people in that organization call the
 * column. The SQL fragments are the pack author's too and are trusted, since a
 * pack ships inside the app. Nothing a user types ever becomes SQL.
 */
class TableSpec(
    val table: String,
    /** "stock list": what an answer calls this table. */
    val title: String,
    val item: Item,
    val columns: List<Column>,
    val conditions: List<Condition>,
    val notHeld: List<NotHeld>,
    /** Words that say nothing in a question here: "range", "catalogue". */
    val plain: List<String> = emptyList(),
) {
    /** What one row is about. */
    class Item(
        val column: String,
        val one: String,
        val many: String,
        val words: List<String>,
        /** Those of [words] that mean the things themselves and not the kinds
         * of them: "how many pumps" is units, "how many products" is not. */
        val unitWords: List<String> = emptyList(),
    )

    enum class Type { NAME, CODE, GROUP, NUMBER }

    class Column(
        val name: String,
        val type: Type,
        val one: String,
        val many: String,
        val words: List<String>,
        /** Printed before or after a figure: "Rs." or "units". */
        val prefix: String?,
        val unit: String?,
        val label: String,
        /** True when a total over rows means something. Prices do not add up. */
        val addsUp: Boolean,
        /** The figure meant by "how many" when the question names none. */
        val default: Boolean,
        /** Where things are, so "in Mumbai" can be told there is no Mumbai. */
        val place: Boolean,
        /** The column itself, or an expression over other columns. */
        val sql: String,
        /** What else people call a value: "Home" is also "domestic". */
        val aliases: Map<String, List<String>> = emptyMap(),
        /** Words for the figure in one row, not a total: "pile". */
        val rowWords: List<String> = emptyList(),
    )

    /** A named state of a row: "out of stock" is `quantity = 0`. */
    class Condition(val words: List<String>, val sql: String, val label: String)

    /** Something people will ask that this table does not record. */
    class NotHeld(val words: List<String>, val label: String)

    val texts: List<Column> get() = columns.filter { it.type != Type.NUMBER }
    val groups: List<Column> get() = columns.filter { it.type == Type.GROUP }
    val places: List<Column> get() = columns.filter { it.place }
    val itemColumn: Column get() = columns.first { it.name == item.column }
    val numbers: List<Column> get() = columns.filter { it.type == Type.NUMBER }

    companion object {
        fun parse(o: JSONObject): TableSpec {
            val item = o.getJSONObject("item")
            val columns = o.getJSONArray("columns").objects().map { c ->
                val name = c.getString("name")
                val label = c.text("label") ?: name.replace('_', ' ')
                Column(
                    name = name,
                    type = Type.valueOf(c.getString("type").uppercase()),
                    one = c.text("one") ?: label,
                    many = c.text("many") ?: label,
                    words = if (c.has("words")) c.getJSONArray("words").strings() else emptyList(),
                    prefix = c.text("prefix"),
                    unit = c.text("unit"),
                    label = label,
                    addsUp = c.optBoolean("adds_up", false),
                    default = c.optBoolean("default", false),
                    place = c.optBoolean("place", false),
                    sql = c.text("sql") ?: name,
                    aliases = c.optJSONObject("aliases")?.let { a ->
                        a.keys().asSequence().associateWith { a.getJSONArray(it).strings() }
                    } ?: emptyMap(),
                    rowWords = c.optJSONArray("row_words")?.strings() ?: emptyList(),
                )
            }
            val spec = TableSpec(
                table = o.getString("table"),
                title = o.getString("title"),
                item = Item(item.getString("column"), item.getString("one"), item.getString("many"),
                    item.getJSONArray("words").strings(),
                    item.optJSONArray("unit_words")?.strings() ?: emptyList()),
                columns = columns,
                conditions = o.getJSONArray("conditions").objects().map {
                    Condition(it.getJSONArray("words").strings(), it.getString("sql"), it.getString("label"))
                },
                notHeld = o.getJSONArray("not_held").objects().map {
                    NotHeld(it.getJSONArray("words").strings(), it.getString("label"))
                },
                plain = o.optJSONArray("plain")?.strings() ?: emptyList(),
            )
            require(spec.columns.any { it.name == spec.item.column }) { "item column is not a column" }
            require(spec.numbers.count { it.default } == 1) { "exactly one number column must be the default" }
            return spec
        }
    }
}

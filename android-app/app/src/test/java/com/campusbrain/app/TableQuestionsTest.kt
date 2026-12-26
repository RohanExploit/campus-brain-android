package com.campusbrain.app

import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.Route
import com.campusbrain.app.jvm.JdbcSQLiteDriver
import com.campusbrain.app.jvm.JvmPack
import com.campusbrain.app.pack.OrgPack
import com.campusbrain.app.pack.TableSpec
import com.campusbrain.app.retrieval.TableRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.DriverManager

/**
 * Questions about an organization's table, asked the way people ask them.
 *
 * Every figure here was worked out from the rows, not copied from an answer.
 */
class TableQuestionsTest {

    /** Each `&` part must be in the answer, and no `!` part may be. */
    private fun check(vararg asked: Pair<String, String>) {
        val bad = asked.mapNotNull { (q, want) ->
            val r = router.answer(q)
            val (no, yes) = want.split("&").partition { it.startsWith("!") }
            val ok = !r.abstained && r.route == Route.TABULAR && yes.all { r.answer.contains(it, ignoreCase = true) } &&
                no.none { r.answer.contains(it.drop(1), ignoreCase = true) }
            if (ok) null else "$q\n  want: $want\n  got (${r.route}): ${r.answer}"
        }
        assertTrue(bad.joinToString("\n\n"), bad.isEmpty())
    }

    private fun notFromTable(vararg asked: String) = asked.forEach { q ->
        val r = router.answer(q)
        assertTrue("$q -> ${r.answer}", r.abstained || r.route != Route.TABULAR)
    }

    @Test fun `totals and counts`() = check(
        "total units lying in Nagpur right now" to "220 units",
        "how many pumps are there in Nagpur" to "220 units",
        "total stock by category" to "Home: 618&Farm: 219&Borewell: 88&Industrial: 15",
        "domestic pumps in Nashik" to "354 units&!618",
        "how many types of pumps are there" to "9 products",
        "how many categories do we have" to "4 categories",
        "what are the three warehouses" to "3 warehouses",
        "how many pumps outside Nashik" to "460 units",
        "average number of Dhara 100 per warehouse" to "85 units",
        "average price by category" to "Borewell: Rs. 49,500&Home: Rs. 6,800",
    )

    @Test fun `two things side by side`() = check(
        "Kolhapur vs Nagpur - total pump count at each?" to "240 units&220 units",
        "Nashik or Kolhapur, who has more Khet 300" to "Kolhapur has the higher&52&46",
        "Which warehouse has more Dhara 50, Nagpur or Kolhapur, and by how much?" to "31 units&!Rs.",
        "is Megha 1000 dearer than Khet Solar" to "Khet Solar has the higher price&Rs. 10,700",
        "dhara vs khet total stock" to "Dhara: 618&Khet: 219",
        "Compare Farm and Home stock in Nagpur" to "Home: 134&Farm: 53",
    )

    @Test fun `most and least`() = check(
        "Where do we have the most Khet 500 pumps, and how many there?" to "Kolhapur has the highest&33 units",
        "which product do we have the most of" to "Dhara 50&297 units",
        "What's the single biggest pile of one product at one site?" to "Dhara 50 in Nashik&184 units",
        "most stocked product in each warehouse" to "Nagpur: Dhara 100, 64&Kolhapur: Dhara 50, 72",
        "which warehouse has the most products below the reorder level" to "Kolhapur&: 4.",
        "second most expensive pump" to "Khet Solar&68,500",
        "three most expensive pumps" to "Megha Slurry&Khet Solar&Megha 1000&!Megha 750",
        "which pump is cheapest and which is dearest" to "Dhara 50&4,200&Megha Slurry&73,500",
    )

    @Test fun `stock against the reorder level`() = check(
        "Is any item sitting exactly at its reorder level? Which one and where?" to "Megha 750, Nagpur&!Khet",
        "Which pumps are completely sold out somewhere, and at which site?" to
            "Dhara Quiet, Kolhapur&Megha Slurry, Kolhapur&!Dhara 50",
        "is anything out of stock in Nagpur" to "no product out of stock in Nagpur",
        "does Dhara 100 need reordering" to "Dhara 100 is not below the reorder level",
        "which products are at or below reorder level" to "7 products&Megha 750",
        "At what quantity should we reorder Dhara 50?" to "60 units&!297",
        "which warehouses have no Dhara Quiet" to "Kolhapur&!Nashik",
    )

    @Test fun `prices and value`() = check(
        "cheapest pump in the range and its rate" to "Dhara 50&4,200",
        "pumps costing 50k or more" to "Khet Solar&Megha 1000&Megha Slurry&!Megha 750",
        "products between 5000 and 20000 rupees" to "Dhara 100&Dhara Quiet&Khet 300&!Dhara 50",
        "pumps cheaper than Khet 300" to "3 products&Dhara Quiet",
        "highest priced pump under 50000" to "Megha 750&41,200",
        "What is the total value of all the stock we are carrying?" to "1,42,35,800",
        "stock value by warehouse" to "Kolhapur: Rs. 35,29,800&Nagpur: Rs. 42,97,700&Nashik: Rs. 64,08,300",
    )

    @Test fun `codes and two part questions`() = check(
        "JP-202 is which pump and how many do we have in all?" to "Khet 500&78 units",
        "what is jp 103" to "Dhara Quiet",
        "code of Khet Solar" to "JP-203",
        "which category does Megha 750 belong to" to "Borewell",
        "how much does Dhara 50 cost and how many are left in Nagpur" to "4,200&41 units&!297",
        "what is the price of Dhara 100 and how many are in stock" to "6,800&255 units&!940",
        "what is the most expensive pump and how many do we have in Nashik" to "Megha Slurry&7 units&!480",
    )

    @Test fun `half a question asks which product`() {
        check(
            "how many Megha 750 at Nagpur and what is its reorder level" to "Megha 750&12 units&reorder level&!supervisor",
            "cheapest farm pump and how many are there in Nashik" to "Khet 300&15,600&46 units",
        )
        listOf("what is its price", "how many do we have in Nashik").forEach { q ->
            assertTrue(router.answer(q).answer, router.answer(q).let { it.abstained && it.answer.startsWith("Which product") })
        }
    }

    @Test fun `short and misspelt`() = check(
        "SLURRY PUMP RATE" to "73,500",
        "dhara quite stock nagpur" to "Dhara Quiet&29 units",
        "khat 300 stock kolapur" to "52 units",
        "stok of megha slury" to "15 units",
        "megha750 price pls" to "41,200",
        "Khet 300 and 500 price" to "15,600&22,900",
    )

    @Test fun `what the table does not hold is refused, not approximated`() {
        listOf(
            "how many Dhara 100 were sold in March" to "sales",
            "how many pumps in Pune" to "pune",
            "stock of Dhara 50 in Nashik, Kolhapur and Pune" to "pune",
            "price of Khet Slurry" to "khet slurry",
            "stock of JP-999" to "JP999",
        ).forEach { (q, said) ->
            val r = router.answer(q)
            assertTrue("$q -> ${r.answer}", r.abstained && r.route == Route.TABULAR && r.answer.contains(said, true))
        }
    }

    @Test fun `one unknown word is enough to leave the table alone`() = notFromTable(
        "how many valves are in stock",
        "stock in Nagaur",
        "flow rate of Khet 500",
        "dealer price of Khet 500",
        "price of Dhara 100 after discount",
        "installation cost of Megha 750",
        "Kirloskar Dhara 100 price",
        "how do I reorder Dhara 100",
        "when is the stock count done",
        "what is the hotel rate in Nagpur",
        "stock price of Jalvetra",
        "what is the biggest pump",
        "what is the difference between Dhara 50 and Dhara 100",
        "नाशिक stock",
    )

    /** The engine has not been told what a pump is. A shelf of books, in a
     * table laid out differently, is read from its description alone. */
    @Test fun `another table needs only a description`() {
        val pack = OrgPack.byId("jalvetra")
        val file = File.createTempFile("books", ".db").apply { deleteOnExit() }
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use {
                it.execute("CREATE TABLE books (title TEXT, shelf TEXT, copies INTEGER)")
                it.execute("INSERT INTO books VALUES ('Red River', 'East', 4), ('Red River', 'West', 9), ('Blue Hill', 'East', 7)")
            }
        }
        val db = BrainDb.openWith(JdbcSQLiteDriver(), file.absolutePath, "books")
        fun column(name: String, type: TableSpec.Type, words: List<String>, number: Boolean = false, place: Boolean = false) =
            TableSpec.Column(name, type, name, name + "s", words, null, null, name, number, number, place, name)
        val spec = TableSpec(
            "books", "book list", TableSpec.Item("title", "book", "books", listOf("book", "books")),
            listOf(
                column("title", TableSpec.Type.NAME, emptyList()),
                column("shelf", TableSpec.Type.GROUP, listOf("shelf", "shelves"), place = true),
                column("copies", TableSpec.Type.NUMBER, listOf("copies"), number = true),
            ),
            emptyList(), emptyList(),
        )
        val table = TableRecords(db, spec, pack.scope)
        fun ask(q: String) = table.answer(q, mutableListOf()).text
        assertTrue(ask("how many copies of Red River"), ask("how many copies of Red River").contains("13"))
        assertTrue(ask("which shelf has the most copies"), ask("which shelf has the most copies").startsWith("East has"))
        assertTrue(ask("which shelf has the most Red River"), ask("which shelf has the most Red River").startsWith("West has"))
        assertEquals("", ask("how many pumps are out of stock"))
        assertFalse(ask("which book has the fewest copies"), ask("which book has the fewest copies").contains("Red River has"))
    }

    private companion object {
        val router by lazy { JvmPack.router(OrgPack.byId("jalvetra")) }
    }
}

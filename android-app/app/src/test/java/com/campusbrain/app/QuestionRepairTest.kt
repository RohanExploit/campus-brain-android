package com.campusbrain.app

import com.campusbrain.app.jvm.JvmCorpus
import com.campusbrain.app.jvm.JvmPack
import com.campusbrain.app.pack.OrgPack
import com.campusbrain.app.retrieval.QuestionRepair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.campusbrain.app.retrieval.RepairWords
import org.junit.Test

/**
 * [QuestionRepair] on its own, over a small vocabulary, and wired into the
 * router over both bundled corpora.
 *
 * Translations are checked by the words they must hold, not by their exact
 * text: the English is allowed to be clumsy, and not allowed to lose what was
 * asked.
 */
class QuestionRepairTest {

    private val vocabulary = QuestionRepair.wordsOf(
        """minimum attendance final exam hostel fee fees last date bus pass renew alumni merit grant ragging sports meet registration
        charges college start after winter vacation leave holiday notice period confirmation salary delivery time Maharashtra dealer
        margin Megha Dhara Khet pump pumps acres forklift speed limit warehouse stock Nagpur Nashik price rate password characters
        certificate bonafide library book return fine warranty technician visit charge probation months casual CO301 JP-201 security deposit"""
    ).toSet()

    private val repair = QuestionRepair(vocabulary, names = setOf("patil", "rohit"), phrases = setOf("dhara quiet", "dhara 50", "khet 500", "megha 750"))

    private fun text(q: String) = repair.repair(q).text

    private fun assertHolds(q: String, vararg words: String) {
        val got = text(q).lowercase()
        for (w in words) assertTrue("\"$q\" became \"$got\", without \"$w\"", w in got)
    }

    @Test fun `a question with nothing to repair is returned as typed`() {
        listOf(
            "how many students  failed", "What is the minimum attendance?", "stock of JP-201 in each warehouse", "syllabus of CO301",
            "what is the SGPA of Rohit Patel", "marks of rohit patil", "I woke up with fever, by what time does my boss need to know?",
            "What do I need to have with me to get a faulty pump looked at?", "Is Van Gend en Loos a dealer?", "is it free, yes or no",
            "hotel limit for tata motors staff", "warranty on a Crompton pump", "need 4 copies", "A+ grade", "  ",
            "summarise the organisational risks", "last date to sign up in sept", "price of BTCOC502", "",
        ).forEach {
            assertEquals(it, text(it))
            assertTrue(repair.repair(it).notes.isEmpty())
        }
    }

    @Test fun `spelling goes to the word the documents use`() {
        mapOf(
            "minimun attendence to sit in final exam" to "minimum attendance to sit in final exam",
            "whn does collage strt aftr winter vaccation" to "when does college start after winter vacation",
            "alumini merit grant" to "alumni merit grant", "raging helpline no" to "ragging helpline number",
            "sprots meet regstration charges" to "sports meet registration charges", "bus pass fess" to "bus pass fees",
            "how many acers" to "how many acres", "margin on mega pumps" to "margin on megha pumps",
            "forklift speed limt" to "forklift speed limit", "dhara quite stock nagpur" to "dhara quiet stock nagpur",
            "FACTORY SHIFT TIMMING" to "FACTORY SHIFT timing", "delivry time outside maharastra" to "delivery time outside maharashtra",
        ).forEach { (typed, want) -> assertEquals(want, text(typed)) }
    }

    @Test fun `glued words and shorthand are opened up`() {
        assertEquals("bus pass renew last date", text("buspass renew lastdate"))
        assertEquals("khet 500 how many acres", text("khet500 how many acres"))
        assertEquals("fine for late fee", text("fine 4 late fee"))
        assertEquals("how to apply for bonafide certificate", text("hw 2 apply 4 bonafide certificate"))
    }

    @Test fun `a person in the tables is never what a spelling is corrected to`() {
        assertEquals("marks of patel", text("marks of patel"))
        assertEquals("marks of rohitt", text("marks of rohitt"))
    }

    @Test fun `Hindi`() {
        assertHolds("एग्जाम में बैठने के लिए कम से कम कितनी अटेंडेंस चाहिए?", "how much", "minimum", "attendance", "exam")
        assertHolds("बोनाफाइड सर्टिफिकेट कितने दिन में मिल जाता है?", "how many days", "bonafide certificate")
        assertHolds("हॉस्टल का गेट वीकेंड पर रात को कितने बजे बंद होता है?", "what time", "hostel gate", "weekend", "close")
        assertHolds("पासवर्ड कम से कम कितने अक्षर का होना चाहिए?", "how many", "minimum", "characters", "password")
        assertHolds("नौकरी पक्की होने के बाद इस्तीफा दें तो नोटिस पीरियड कितना है?", "how much notice period", "after confirmation", "resignation")
        assertHolds("probation kitne mahine ka hota hai", "how many months", "probation")
        assertHolds("exam me phone ke sath pakde gaye to kitna fine lagega", "how much fine", "exam", "phone")
        assertHolds("hall ticket kab milega, what do i need?", "when", "hall ticket", ", what do i need?")
    }

    @Test fun `Marathi`() {
        assertHolds("होळीची सुट्टी कधी आहे?", "when", "holi holiday")
        assertHolds("लायब्ररीचं पुस्तक उशिरा परत केलं तर दिवसाला किती दंड लागतो?", "how much fine", "library book", "late", "return", "per day")
        assertHolds("ट्रिपचं बिल किती दिवसांत सबमिट करायचं?", "how many days", "trip bill", "submit")
        assertHolds("वॉरंटी संपल्यावर टेक्निशियन घरी आला तर किती चार्ज लागतो?", "how much charge", "after warranty", "technician", "home")
        assertHolds("personal sutti sathi kiti divas aadhi arja dyava lagto", "how many days before", "personal leave", "application")
        assertHolds("godown madhe forklift cha speed limit kiti ahe", "how much", "warehouse", "forklift speed limit")
        assertHolds("gudi padwyachi sutti kadhi ahe", "when", "gudi padwa holiday")
    }

    @Test fun `Devanagari digits and names written by sound`() {
        assertHolds("नागपूर गोदामात धारा ५० चे किती पंप आहेत?", "how many pumps", "nagpur warehouse", "dhara 50")
        assertHolds("फोर्कलिफ्ट स्पीड", "forklift speed")
    }

    @Test fun `an unknown Devanagari word stays visible in Latin letters`() {
        assertTrue(text("झुंबरवाला किती आहे").any { it in 'a'..'z' })
        assertTrue(text("झुंबरवाला किती आहे").none { it in '\u0900'..'\u097F' })
    }

    @Test fun `the glossary is as large as it says and loads clean`() {
        assertTrue(QuestionRepair.glossary.size >= 1200)
    }

    @Test fun `the router answers from the repaired question and says so`() {
        val r = JvmPack.router(OrgPack.byId("jalvetra")).answer("SLURRY stok nagpur")
        assertEquals("SLURRY stock nagpur", r.trace.single { it.first == "question_repair" }.second)
    }

    @Test fun `a place written in Devanagari is read from the table`() {
        val r = JvmPack.router(OrgPack.byId("jalvetra")).answer("नाशिक stock")
        assertTrue(r.answer, "Nashik" in r.answer && r.answer.any(Char::isDigit))
    }

    /** The pinned college questions that do change, all of them misspelled or Hinglish. */
    @Test fun `pinned college questions pass through`() {
        val questions = javaClass.classLoader!!.getResourceAsStream("college/questions.txt")!!
            .bufferedReader().use { it.readLines() }.filter { it.isNotEmpty() }
        val repair = RepairWords.build(JvmCorpus.db, JvmCorpus.hybrid, OrgPack.byId(OrgPack.COLLEGE_ID))
        val changed = questions.filter { q -> repair.repair(q).text != q }
        assertEquals(
            setOf("how many students failedm", "how many studnets failed", "kitni attendance chahiye", "attendance kitni honi chahiye"),
            changed.toSet(),
        )
    }
}

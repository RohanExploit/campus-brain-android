package com.campusbrain.app.pack

import com.campusbrain.app.answer.Topics
import com.campusbrain.app.retrieval.Scope
import org.json.JSONArray
import org.json.JSONObject

/**
 * Everything special to one organization, read from a `pack.json`.
 *
 * The engine never asks whether it is serving a college or a company. It asks
 * the pack: which corpus to open, whose name is "ours", which words say
 * nothing about the topic, what the records look like, what to suggest on the
 * Ask screen. Adding an organization is a new folder under
 * `src/main/resources/packs/`, its database under `assets/packs/`, and one
 * line in `packs/index.json`. No Kotlin changes. `docs/packs.md` describes
 * every field.
 *
 * Packs live in Java resources rather than in `assets/` for one reason: they
 * can be read without a Context, so a JVM test and a phone read the same file
 * through the same code.
 */
class OrgPack(
    val id: String,
    val name: String,
    val languages: List<String>,
    /** The corpus asset, relative to `assets/`. */
    val corpusAsset: String,
    /** The file in `filesDir` that holds what this organization's user imports. */
    val userCorpusFile: String,
    val scope: Scope,
    val topics: Topics,
    val messages: Messages,
    /** May an abstention be handed to the optional cloud model? */
    val cloudAnswers: Boolean,
    /** Use the route prototypes? They were averaged from campus questions. */
    val meaningRoutes: Boolean,
    val records: Records,
    val ui: Ui,
) {
    class Messages(val blank: String, val cloudGrounded: String, val cloudGeneral: String)

    /** What the organization's tables are, and so which engine reads them. */
    sealed interface Records {
        /** `students` and `student_subjects`, read by the fixed templates. */
        class StudentResults(val scale: Scale) : Records

        /** Any one table, described column by column. */
        class Table(val spec: TableSpec) : Records

        /** Documents only. */
        object None : Records
    }

    /**
     * A grade scale. [points] keeps the order of the file, best first, because
     * the correction for a grade that does not exist reads the scale out.
     */
    class Scale(val points: Map<String, Double>, val fail: Set<String>, val audit: Set<String>)

    class Suggestion(val label: String, val question: String)

    class Ui(
        val recordsTab: Boolean,
        /** Null keeps the app's own string. */
        val askTitle: String?,
        val askHint: String?,
        val inputHint: String?,
        val suggestions: List<Suggestion>,
        private val words: Map<String, String>,
    ) {
        /** App copy with this organization's own word for itself. */
        fun say(text: String): String =
            words.entries.fold(text) { t, (from, to) -> t.replace(from, to) }
    }

    companion object {
        const val FORMAT = 1
        const val COLLEGE_ID = "college"

        /** The pack every call site means when it names none. */
        val college: OrgPack by lazy { load(COLLEGE_ID) }

        /** Every pack in this build, in the order of `packs/index.json`. */
        val all: List<OrgPack> by lazy {
            JSONObject(read("packs/index.json")).getJSONArray("packs").strings()
                .map { if (it == COLLEGE_ID) college else load(it) }
        }

        fun byId(id: String?): OrgPack = all.firstOrNull { it.id == id } ?: college

        private fun load(id: String): OrgPack = parse(read("packs/$id/pack.json"))

        private fun read(path: String): String {
            val stream = OrgPack::class.java.classLoader?.getResourceAsStream(path)
                ?: error("$path is not in this build")
            return stream.bufferedReader().use { it.readText() }
        }

        /**
         * Strict on purpose. A pack with a missing field stops here, in a unit
         * test, and not as a wrong answer on somebody's phone.
         */
        fun parse(json: String): OrgPack {
            val o = JSONObject(json)
            val format = o.getInt("format")
            require(format == FORMAT) { "pack format $format, this app reads $FORMAT" }
            val id = o.getString("id")
            val corpus = o.getJSONObject("corpus")
            val scope = o.getJSONObject("scope")
            val topics = o.getJSONObject("topics")
            val messages = o.getJSONObject("messages")
            val answering = o.getJSONObject("answering")
            val ui = o.getJSONObject("ui")
            return OrgPack(
                id = id,
                name = o.getString("name"),
                languages = o.getJSONArray("languages").strings(),
                corpusAsset = corpus.getString("asset"),
                userCorpusFile = corpus.getString("user_corpus"),
                scope = Scope(
                    own = scope.getJSONArray("own").strings(),
                    otherNames = scope.getJSONArray("other_names").strings(),
                    otherKinds = scope.getJSONArray("other_kinds").strings(),
                    refusalText = scope.getString("refusal"),
                ),
                topics = Topics(
                    terms = topics.getJSONArray("terms").strings(),
                    offTopic = topics.getJSONArray("off_topic").strings(),
                    offTopicReply = topics.getString("off_topic_reply"),
                    minCoverage = topics.getDouble("min_coverage"),
                ),
                messages = Messages(
                    blank = messages.getString("blank"),
                    cloudGrounded = messages.getString("cloud_grounded"),
                    cloudGeneral = messages.getString("cloud_general"),
                ),
                cloudAnswers = answering.getBoolean("cloud"),
                meaningRoutes = answering.getBoolean("meaning_routes"),
                records = records(o.getJSONObject("records")),
                ui = Ui(
                    recordsTab = ui.getBoolean("records_tab"),
                    askTitle = ui.text("ask_title"),
                    askHint = ui.text("ask_hint"),
                    inputHint = ui.text("input_hint"),
                    suggestions = ui.getJSONArray("suggestions").objects()
                        .map { Suggestion(it.getString("label"), it.getString("question")) },
                    words = ui.getJSONObject("words").let { w ->
                        w.keys().asSequence().associateWith { w.getString(it) }
                    },
                ),
            )
        }

        private fun records(o: JSONObject): Records = when (val kind = o.getString("kind")) {
            "student_results" -> {
                val s = o.getJSONObject("scale")
                // An array of pairs, not an object: JSON objects have no order
                // and the scale's order is part of the answer.
                val points = LinkedHashMap<String, Double>()
                s.getJSONArray("grades").objects()
                    .forEach { points[it.getString("grade")] = it.getDouble("points") }
                Records.StudentResults(
                    Scale(points, s.getJSONArray("fail").strings().toSet(),
                        s.getJSONArray("audit").strings().toSet())
                )
            }
            "table" -> Records.Table(TableSpec.parse(o))
            "none" -> Records.None
            else -> error("unknown records kind \"$kind\"")
        }
    }
}

internal fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
internal fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }

/** A string, or null when the field is absent or JSON null. */
internal fun JSONObject.text(key: String): String? = if (isNull(key)) null else getString(key)

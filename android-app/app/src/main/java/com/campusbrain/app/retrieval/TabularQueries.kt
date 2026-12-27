package com.campusbrain.app.retrieval

import com.campusbrain.app.Grades
import com.campusbrain.app.data.BrainDb
import com.campusbrain.app.data.StudentRow
import com.campusbrain.app.data.SubjectRow
import com.campusbrain.app.data.query

/**
 * The deterministic half of the TABULAR route.
 *
 * Ported from retrieval/sql_templates.py, but re-expressed against the mobile
 * bundle's `students` / `student_subjects` tables. The backend queries an
 * `exam_results` view (students JOIN student_subjects, one row per subject),
 * so anything it writes as `SELECT DISTINCT roll_no, ... FROM exam_results`
 * is simply `FROM students` here -- students already holds one row per roll.
 * `is_fail` becomes `grade IN ('FF')`, sourced from [Grades] rather than
 * re-hardcoded.
 *
 * Never generated, never approximated: these are the answers the app is allowed
 * to state as fact.
 */
class TabularQueries(private val db: BrainDb) {

    private val failList = Grades.FAIL_GRADES.joinToString(",") { "'$it'" }
    private val auditList = Grades.AUDIT_GRADES.joinToString(",") { "'$it'" }

    data class TemplateResult(val answer: String, val debugSql: String, val template: String)

    // --- single-student lookup -------------------------------------------

    fun studentByRoll(roll: String): StudentRow? = db.conn.query(
        "SELECT roll_no, name, sgpa, estimated_sgpa, total_marks, result, " +
            "is_supply, seat_cancelled FROM students WHERE roll_no = ?",
        bind = { it.bindText(1, roll) },
    ) {
        StudentRow(
            rollNo = it.getText(0),
            name = if (it.isNull(1)) null else it.getText(1),
            sgpa = if (it.isNull(2)) null else it.getDouble(2),
            estimatedSgpa = if (it.isNull(3)) null else it.getDouble(3),
            totalMarks = if (it.isNull(4)) null else it.getLong(4),
            result = it.getText(5),
            isSupply = !it.isNull(6) && it.getLong(6) != 0L,
            seatCancelled = !it.isNull(7) && it.getLong(7) != 0L,
        )
    }.firstOrNull()

    fun subjectsFor(roll: String): List<SubjectRow> = db.conn.query(
        "SELECT subject_code, credit, grade, grade_point, raw_grade_string " +
            "FROM student_subjects WHERE roll_no = ? ORDER BY subject_code",
        bind = { it.bindText(1, roll) },
    ) {
        SubjectRow(
            subjectCode = it.getText(0),
            credit = if (it.isNull(1)) 0 else it.getLong(1).toInt(),
            grade = if (it.isNull(2)) null else it.getText(2),
            gradePoint = if (it.isNull(3)) 0.0 else it.getDouble(3),
            rawGradeString = if (it.isNull(4)) null else it.getText(4),
        )
    }

    /**
     * Name search. LIKE-matches each token independently so word order and case
     * do not matter -- the DB stores names upper-case and often surname-first,
     * which is exactly why the backend refuses to let text-to-SQL handle this
     * with an equality match.
     */
    fun studentsByName(queryText: String, limit: Int = 50): List<StudentRow> {
        val tokens = queryText.uppercase()
            .split(Regex("[^A-Z0-9]+"))
            .filter { it.length > 1 && it !in NAME_STOPWORDS }
        if (tokens.isEmpty()) return emptyList()
        val where = tokens.joinToString(" AND ") { "UPPER(name) LIKE ?" }
        return db.conn.query(
            "SELECT roll_no, name, sgpa, estimated_sgpa, total_marks, result, " +
                "is_supply, seat_cancelled FROM students WHERE $where ORDER BY name LIMIT $limit",
            bind = { st -> tokens.forEachIndexed { i, t -> st.bindText(i + 1, "%$t%") } },
        ) {
            StudentRow(
                it.getText(0),
                if (it.isNull(1)) null else it.getText(1),
                if (it.isNull(2)) null else it.getDouble(2),
                if (it.isNull(3)) null else it.getDouble(3),
                if (it.isNull(4)) null else it.getLong(4),
                it.getText(5),
                !it.isNull(6) && it.getLong(6) != 0L,
                !it.isNull(7) && it.getLong(7) != 0L,
            )
        }
    }

    fun renderStudent(s: StudentRow, subjects: List<SubjectRow>): String = buildString {
        append("**").append(s.name ?: s.rollNo).append("** (").append(s.rollNo).append(")\n")
        append("Result: ").append(s.result)
        s.sgpa?.let { append("   SGPA: ").append("%.2f".format(it)) }
        s.totalMarks?.let { append("   Total: ").append(it) }
        append('\n')
        if (s.isSupply) append("Appeared for supplementary examination.\n")
        if (s.seatCancelled) append("Seat cancelled.\n")
        val backlogs = subjects.count { Grades.isFail(it.grade) }
        append(if (backlogs == 0) "No backlogs.\n" else "$backlogs backlog(s).\n")
        if (subjects.isNotEmpty()) {
            append("\nSubjects:\n")
            subjects.forEach {
                val tag = when {
                    Grades.isAudit(it.grade) -> " (audit)"
                    Grades.isFail(it.grade) -> " (fail)"
                    else -> ""
                }
                append("- ").append(it.subjectCode).append(": ").append(it.grade ?: "-")
                append(tag).append("  [").append(it.credit).append(" cr]\n")
            }
        }
    }

    // --- analytical templates --------------------------------------------

    fun studentsFailedAtLeast(n: Int): TemplateResult {
        val sql = "SELECT ss.roll_no, s.name, COUNT(DISTINCT ss.subject_code) AS failed_subjects " +
            "FROM student_subjects ss LEFT JOIN students s ON s.roll_no = ss.roll_no " +
            "WHERE ss.grade IN ($failList) GROUP BY ss.roll_no, s.name " +
            "HAVING COUNT(DISTINCT ss.subject_code) >= ? ORDER BY failed_subjects DESC, ss.roll_no"
        val rows = db.conn.query(sql, { it.bindLong(1, n.toLong()) }) {
            Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getLong(2))
        }
        if (rows.isEmpty()) {
            return TemplateResult("No students failed at least $n subjects.", sql, "students_failed_at_least")
        }
        val body = buildString {
            append("Found ${rows.size} students who failed at least $n subjects:\n")
            rows.forEach { (roll, name, fails) -> append("- ${label(name, roll)}: $fails subjects\n") }
        }
        return TemplateResult(body.trimEnd(), sql, "students_failed_at_least")
    }

    fun studentsFailedMost(limit: Int = 10): TemplateResult {
        val sql = "SELECT ss.roll_no, s.name, COUNT(DISTINCT ss.subject_code) AS failed_subjects " +
            "FROM student_subjects ss LEFT JOIN students s ON s.roll_no = ss.roll_no " +
            "WHERE ss.grade IN ($failList) GROUP BY ss.roll_no, s.name " +
            "ORDER BY failed_subjects DESC, ss.roll_no LIMIT ?"
        val rows = db.conn.query(sql, { it.bindLong(1, limit.toLong()) }) {
            Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getLong(2))
        }
        if (rows.isEmpty()) return TemplateResult("No failing students found.", sql, "students_failed_most")
        val body = buildString {
            append("Students who failed the most subjects (max = ${rows[0].third}):\n")
            rows.forEach { (roll, name, fails) -> append("- ${label(name, roll)}: $fails subjects\n") }
        }
        return TemplateResult(body.trimEnd(), sql, "students_failed_most")
    }

    /**
     * Two FILTER clauses over ONE shared denominator.
     *
     * The backend's docstring records why this is a template and not generated
     * SQL: text-to-SQL wrote `COUNT(*) FROM students WHERE result='FAIL'`, which
     * filters before aggregating, making the denominator equal the numerator and
     * the answer always exactly 100%.
     */
    private fun resultPercentage(status: String, template: String): TemplateResult {
        val sql = "SELECT 100.0 * COUNT(*) FILTER (WHERE result = ?) / NULLIF(COUNT(*), 0), " +
            "COUNT(*) FILTER (WHERE result = ?), COUNT(*) FROM students"
        val row = db.conn.query(sql, { it.bindText(1, status); it.bindText(2, status) }) {
            Triple(if (it.isNull(0)) null else it.getDouble(0), it.getLong(1), it.getLong(2))
        }.first()
        val (pct, n, total) = row
            ?: return TemplateResult("No result data available.", sql, template)
        if (pct == null) return TemplateResult("No result data available.", sql, template)
        val word = if (status == "FAIL") "Fail" else "Pass"
        val verb = if (status == "FAIL") "failed" else "passed"
        return TemplateResult(
            "$word percentage: ${"%.1f".format(pct)}% ($n of $total students $verb).", sql, template
        )
    }

    fun passPercentage() = resultPercentage("PASS", "pass_percentage")
    fun failPercentage() = resultPercentage("FAIL", "fail_percentage")

    fun toppersBySgpa(limit: Int = 10) = sgpaRanking(limit, desc = true)
    fun bottomBySgpa(limit: Int = 10) = sgpaRanking(limit, desc = false)

    private fun sgpaRanking(limit: Int, desc: Boolean): TemplateResult {
        val template = if (desc) "toppers_by_sgpa" else "bottom_by_sgpa"
        val sql = "SELECT roll_no, name, sgpa FROM students WHERE sgpa IS NOT NULL " +
            "ORDER BY sgpa ${if (desc) "DESC" else "ASC"}, roll_no LIMIT ?"
        val rows = db.conn.query(sql, { it.bindLong(1, limit.toLong()) }) {
            Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getDouble(2))
        }
        if (rows.isEmpty()) return TemplateResult("No SGPA data available.", sql, template)
        val head = if (desc) "Top ${rows.size} students by SGPA:" else "Lowest ${rows.size} students by SGPA:"
        val body = buildString {
            append(head).append('\n')
            rows.forEachIndexed { i, (roll, name, sgpa) ->
                append("${i + 1}. ${label(name, roll)}: SGPA ${"%.2f".format(sgpa)}\n")
            }
        }
        return TemplateResult(body.trimEnd(), sql, template)
    }

    fun subjectFailureCounts(limit: Int = 50): TemplateResult {
        val sql = "SELECT subject_code, COUNT(*) AS fails FROM student_subjects " +
            "WHERE grade IN ($failList) GROUP BY subject_code HAVING fails > 0 " +
            "ORDER BY fails DESC, subject_code LIMIT ?"
        val rows = db.conn.query(sql, { it.bindLong(1, limit.toLong()) }) {
            it.getText(0) to it.getLong(1)
        }
        if (rows.isEmpty()) return TemplateResult("No subject failures found.", sql, "subject_failure_counts")
        val body = buildString {
            append("Failures per subject:\n")
            rows.forEach { (code, fails) -> append("- $code: $fails failures\n") }
        }
        return TemplateResult(body.trimEnd(), sql, "subject_failure_counts")
    }

    fun studentCount(): TemplateResult {
        val sql = "SELECT COUNT(*) FROM students"
        val n = db.conn.query(sql) { it.getLong(0) }.first()
        return TemplateResult("There are $n students in the database.", sql, "student_count")
    }

    fun resultCount(status: String): TemplateResult {
        val s = if (status.uppercase().startsWith("FAIL")) "FAIL" else "PASS"
        val sql = "SELECT COUNT(*) FROM students WHERE result = ?"
        val n = db.conn.query(sql, { it.bindText(1, s) }) { it.getLong(0) }.first()
        val verb = if (s == "FAIL") "failed" else "passed"
        return TemplateResult("$n students $verb their semester examination.", sql, "result_count")
    }

    fun countSgpaAtLeast(threshold: Double): TemplateResult {
        val sql = "SELECT COUNT(*) FROM students WHERE sgpa IS NOT NULL AND sgpa >= ?"
        val n = db.conn.query(sql, { it.bindDouble(1, threshold) }) { it.getLong(0) }.first()
        val t = trimNum(threshold)
        return TemplateResult(
            if (n == 0L) "No students have an SGPA of $t or above."
            else "$n students have an SGPA of $t or above.",
            sql, "count_sgpa_at_least"
        )
    }

    fun listBelowSgpa(threshold: Double): TemplateResult {
        val sql = "SELECT roll_no, name, sgpa FROM students WHERE sgpa IS NOT NULL AND sgpa < ? " +
            "ORDER BY sgpa ASC, roll_no LIMIT 100"
        val rows = db.conn.query(sql, { it.bindDouble(1, threshold) }) {
            Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getDouble(2))
        }
        val t = trimNum(threshold)
        if (rows.isEmpty()) return TemplateResult("No students have an SGPA below $t.", sql, "below_sgpa")
        val body = buildString {
            append("${rows.size} students with SGPA below $t:\n")
            rows.forEach { (roll, name, sgpa) -> append("- ${label(name, roll)}: SGPA ${"%.2f".format(sgpa)}\n") }
        }
        return TemplateResult(body.trimEnd(), sql, "below_sgpa")
    }

    /**
     * The average, over the rows that HAVE one.
     *
     * [TabularIntent] has carried an `average_sgpa` intent since the port, but
     * nothing in [SqlTemplates] ever matched it, so "what is the average SGPA"
     * fell through TABULAR to FACT and surfaced a paper about the 2010 Flash
     * Crash. Measured over the shipped bundle: 7.34 across 334 of 369 students.
     *
     * The null branch is not defensive padding. `AVG(sgpa)` over the 35 FAIL
     * rows is NULL, not 0.0, because not one of them carries a grade point --
     * and a null coerced through "%.2f" prints "0.00", which is a fabricated
     * measurement in the one place this app is meant to be exact.
     */
    fun averageSgpa(result: String? = null): TemplateResult {
        val filter = when {
            result == null -> null
            result.uppercase().startsWith("FAIL") -> "FAIL"
            else -> "PASS"
        }
        val sql = "SELECT AVG(sgpa), COUNT(sgpa), COUNT(*) FROM students" +
            (if (filter == null) "" else " WHERE result = ?")
        val row = db.conn.query(sql, { st -> filter?.let { st.bindText(1, it) } }) {
            Triple(if (it.isNull(0)) null else it.getDouble(0), it.getLong(1), it.getLong(2))
        }.firstOrNull() ?: return TemplateResult("No SGPA data available.", sql, "average_sgpa")
        val (avg, counted, total) = row
        val who = when (filter) {
            "FAIL" -> "students who failed"
            "PASS" -> "students who passed"
            else -> "students"
        }
        if (avg == null || counted == 0L) {
            return TemplateResult(
                "No SGPA is recorded for $who — all $total of those records leave it blank, " +
                    "so there is no average to report.",
                sql, "average_sgpa"
            )
        }
        val body = StringBuilder("The average SGPA is ${"%.2f".format(avg)}")
        if (counted == total) {
            body.append(", across all $total $who.")
        } else {
            body.append(", across the $counted of $total $who who have one ")
            body.append("(the other ${total - counted} have no SGPA recorded).")
        }
        return TemplateResult(body.toString(), sql, "average_sgpa")
    }

    /**
     * Pass RATE per subject, which is a different question from pass COUNT per
     * subject and has a different answer in this bundle: BTCOC502 has the most
     * failures (16) but BTAIHM503B has the worst rate (90.9%), because only 66
     * students take it against BTCOC502's 303. "Which subject has the lowest
     * pass rate" used to match the college-wide pass_percentage template and
     * answer "90.5%" -- a real figure, to a question nobody asked.
     *
     * Audit rows are excluded from the denominator, the same rule
     * [Grades.recomputeSgpa] applies. BTCOF408 and BTAIP408 are graded AU for
     * every student who takes them; a subject nobody can fail sits at 100% and
     * is noise at both ends of the ranking.
     */
    fun subjectPassRates(worstFirst: Boolean = true, limit: Int = 10): TemplateResult {
        val order = if (worstFirst) "ASC" else "DESC"
        val sql = "SELECT subject_code, COUNT(*) FILTER (WHERE grade NOT IN ($failList)) AS passed, " +
            "COUNT(*) AS took, " +
            "100.0 * COUNT(*) FILTER (WHERE grade NOT IN ($failList)) / COUNT(*) AS rate " +
            "FROM student_subjects WHERE grade IS NOT NULL AND grade NOT IN ($auditList) " +
            "GROUP BY subject_code ORDER BY rate $order, subject_code LIMIT ?"
        val rows = db.conn.query(sql, { it.bindLong(1, limit.toLong()) }) {
            SubjectRate(it.getText(0), it.getLong(1), it.getLong(2), it.getDouble(3))
        }
        if (rows.isEmpty()) {
            return TemplateResult("No subject grade data available.", sql, "subject_pass_rates")
        }
        val head = if (worstFirst) "Lowest pass rate by subject:" else "Highest pass rate by subject:"
        val body = buildString {
            append(head).append('\n')
            rows.forEach {
                append("- ${it.code}: ${"%.1f".format(it.rate)}% (${it.passed} of ${it.took} passed)\n")
            }
        }
        return TemplateResult(body.trimEnd(), sql, "subject_pass_rates")
    }

    private data class SubjectRate(val code: String, val passed: Long, val took: Long, val rate: Double)

    /**
     * How the cohort did, in four figures.
     *
     * This exists because "how is the college doing overall this semester" was
     * answered "I don't have enough information to answer that" while the
     * records held 334 passes out of 369. The GLOBAL route was doing what it is
     * built to do -- retrieve widely across documents -- and there is no
     * document to retrieve: no circular in this bundle summarises the semester.
     * The summary is a query, not a passage.
     *
     * Assembled from the existing templates rather than from new SQL, so the
     * numbers here cannot drift away from the numbers the same app gives when
     * the questions are asked one at a time. That is the whole point of the
     * deterministic badge: "the pass rate is 90.5%" and "overall, 90.5%" must
     * be the same 90.5%, computed once.
     *
     * The weakest subject is included because it is the only part of "how are
     * we doing" the headline rate hides -- and it is the RATE, not the count.
     * BTCOC502 has the most failures (16) and a 94.7% pass rate; BTAIHM503B has
     * 6 and 90.9%. Reporting the count here would name the wrong subject as the
     * cohort's weak spot.
     */
    fun semesterOverview(): TemplateResult {
        val pass = passPercentage()
        val avg = averageSgpa()
        val worst = db.conn.query(
            "SELECT subject_code, COUNT(*) FILTER (WHERE grade NOT IN ($failList)) AS passed, " +
                "COUNT(*) AS took, " +
                "100.0 * COUNT(*) FILTER (WHERE grade NOT IN ($failList)) / COUNT(*) AS rate " +
                "FROM student_subjects WHERE grade IS NOT NULL AND grade NOT IN ($auditList) " +
                "GROUP BY subject_code ORDER BY rate ASC, subject_code LIMIT 1"
        ) { SubjectRate(it.getText(0), it.getLong(1), it.getLong(2), it.getDouble(3)) }
            .firstOrNull()

        val body = StringBuilder()
        body.append(pass.answer)
        body.append(' ').append(avg.answer)
        worst?.let {
            body.append(" The weakest subject by pass rate is ").append(it.code)
                .append(" at ").append("%.1f".format(it.rate)).append("% (")
                .append(it.took - it.passed).append(" of ").append(it.took)
                .append(" failed it).")
        }
        return TemplateResult(
            body.toString(),
            pass.debugSql + " ; " + avg.debugSql + " ; subjectPassRates(worstFirst=true, limit=1)",
            "semester_overview",
        )
    }

    /**
     * One counter with optional predicates, rather than a new template per
     * combination of them. Every constraint the caller passes is applied --
     * which is the entire point: the failure this replaces was a template
     * answering the half of the question it happened to recognise.
     *
     * The zero case gets an explanation because in this bundle zero is
     * structural rather than incidental. No student with a FAIL result carries
     * an SGPA (0 of 35), so any question intersecting a failure with an SGPA
     * threshold is empty by construction. A bare "0" is arithmetically right
     * and leaves the student believing the cohort is clean.
     */
    fun countStudentsMatching(
        sgpaBelow: Double? = null,
        sgpaAtLeast: Double? = null,
        minFailedSubjects: Int? = null,
        result: String? = null,
    ): TemplateResult {
        val conds = ArrayList<String>()
        val described = ArrayList<String>()
        sgpaBelow?.let {
            conds += "s.sgpa IS NOT NULL AND s.sgpa < ?"
            described += "an SGPA below ${trimNum(it)}"
        }
        sgpaAtLeast?.let {
            conds += "s.sgpa IS NOT NULL AND s.sgpa >= ?"
            described += "an SGPA of ${trimNum(it)} or above"
        }
        val status = result?.let { if (it.uppercase().startsWith("FAIL")) "FAIL" else "PASS" }
        status?.let {
            conds += "s.result = '$it'"
            described += if (it == "FAIL") "a FAIL result" else "a PASS result"
        }
        minFailedSubjects?.let { n ->
            // Interpolated, not bound: n is an Int this object parsed itself
            // out of a digit run, never user text reaching SQL.
            conds += "(SELECT COUNT(DISTINCT ss.subject_code) FROM student_subjects ss " +
                "WHERE ss.roll_no = s.roll_no AND ss.grade IN ($failList)) >= $n"
            described += "at least $n failed subject" + (if (n == 1) "" else "s")
        }
        if (conds.isEmpty()) return studentCount()

        val sql = "SELECT COUNT(*) FROM students s WHERE " + conds.joinToString(" AND ")
        val n = db.conn.query(sql, { st ->
            var i = 1
            sgpaBelow?.let { st.bindDouble(i++, it) }
            sgpaAtLeast?.let { st.bindDouble(i++, it) }
        }) { it.getLong(0) }.first()

        val phrase = described.joinToString(" and ")
        if (n > 0) return TemplateResult("$n students have $phrase.", sql, "students_matching")

        val note = emptyIntersectionNote(
            usedSgpa = sgpaBelow != null || sgpaAtLeast != null,
            failSide = status == "FAIL" || minFailedSubjects != null,
        )
        return TemplateResult(
            "No students have $phrase." + (note?.let { " $it" } ?: ""), sql, "students_matching"
        )
    }

    /**
     * Why an intersection came back empty, when the reason is a hole in the
     * records rather than a fact about the cohort. Queried, not assumed: if a
     * future bundle does record SGPA for failing students, this note stops
     * appearing on its own instead of becoming a lie in a string constant.
     */
    private fun emptyIntersectionNote(usedSgpa: Boolean, failSide: Boolean): String? {
        if (!usedSgpa || !failSide) return null
        val row = db.conn.query(
            "SELECT COUNT(*), COUNT(sgpa) FROM students WHERE result = 'FAIL'"
        ) { it.getLong(0) to it.getLong(1) }.firstOrNull() ?: return null
        val (fails, withSgpa) = row
        if (fails == 0L || withSgpa > 0L) return null
        return "That is a gap in the records rather than a clean cohort: not one of the $fails " +
            "students with a FAIL result has an SGPA recorded, so no student can satisfy both " +
            "conditions at once."
    }

    /**
     * The clean sheets, counted both ways the records allow.
     *
     * "How many students have no backlogs" has two defensible readings -- no FF
     * in any subject, and an overall result of PASS -- and the honest answer
     * names which one produced the number rather than picking one silently.
     * Both are computed here, in one statement, so the sentence can say whether
     * they agree instead of asserting that they do. Measured on the shipped
     * bundle they do agree, at 334 of 369; that is a fact about this export and
     * not a guarantee, which is exactly why it is queried and not assumed.
     *
     * NOT EXISTS, not `COUNT(FF) = 0` through a join: a student with no
     * `student_subjects` rows at all would vanish from a join and be counted as
     * neither clean nor failing.
     */
    fun studentsWithoutBacklogs(): TemplateResult {
        val sql = "SELECT (SELECT COUNT(*) FROM students s WHERE NOT EXISTS (" +
            "SELECT 1 FROM student_subjects ss WHERE ss.roll_no = s.roll_no " +
            "AND ss.grade IN ($failList))), " +
            "(SELECT COUNT(*) FROM students WHERE result = 'PASS'), " +
            "(SELECT COUNT(*) FROM students)"
        val row = db.conn.query(sql) { Triple(it.getLong(0), it.getLong(1), it.getLong(2)) }
            .firstOrNull()
            ?: return TemplateResult("No result data available.", sql, "no_backlogs")
        val (noFf, passed, total) = row
        val body = if (noFf == passed) {
            "$noFf of $total students have no backlogs — no FF grade in any subject. " +
                "That is also the number whose overall result is PASS, so both readings of " +
                "the question give the same $noFf. The other ${total - noFf} each carry at " +
                "least one FF."
        } else {
            "Counted as no FF grade in any subject: $noFf of $total students. Counted instead " +
                "as an overall result of PASS: $passed of $total. The two readings do not " +
                "agree in these records, so both are given rather than one being chosen for you."
        }
        return TemplateResult(body, sql, "no_backlogs")
    }

    /**
     * Whether anyone missed the examination.
     *
     * Asked on hardware as "which students did not appear for the exam", this
     * matched no template, fell through to document retrieval, and answered with
     * the placement cell's registration rule -- confidently, and about an
     * entirely different kind of registering. The records answer it: three
     * columns are the only trace they keep of a student not sitting a paper, and
     * all three are empty.
     *
     * Phrased as a negative existential ("no student is marked as...") rather
     * than as the affirmative universal ("all 369 appeared"). Attendance at the
     * examination is not a field in this schema, so the affirmative would be an
     * inference wearing the deterministic badge; what the tables can actually
     * support is that nothing in them records an absence. The columns checked
     * are named in the answer for the same reason -- a student who knows the
     * basis can tell when it is the wrong basis.
     */
    fun examAttendance(): TemplateResult {
        val sql = "SELECT COUNT(*), COUNT(*) FILTER (WHERE seat_cancelled = 1), " +
            "COUNT(*) FILTER (WHERE is_supply = 1), " +
            "COUNT(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM student_subjects ss " +
            "WHERE ss.roll_no = students.roll_no AND ss.grade IS NOT NULL)) FROM students"
        val row = db.conn.query(sql) {
            listOf(it.getLong(0), it.getLong(1), it.getLong(2), it.getLong(3))
        }.firstOrNull()
            ?: return TemplateResult("No result data available.", sql, "exam_attendance")
        val (total, cancelled, supply, ungraded) = row
        val basis = "Seat cancellations, supplementary candidature and a missing grade are the " +
            "only trace these records keep of a student not sitting the regular examination — " +
            "attendance at the exam itself is not a column here."
        if (cancelled == 0L && supply == 0L && ungraded == 0L) {
            return TemplateResult(
                "No student in these records is marked as having missed the examination. " +
                    "All $total have a result recorded, none has a cancelled seat, none is " +
                    "marked as a supplementary candidate, and every one of them carries a " +
                    "grade in at least one subject. $basis",
                sql, "exam_attendance"
            )
        }
        val parts = ArrayList<String>()
        if (cancelled > 0L) parts += "$cancelled had a cancelled seat"
        if (supply > 0L) parts += "$supply are marked as supplementary candidates"
        if (ungraded > 0L) parts += "$ungraded carry no grade in any subject"
        return TemplateResult(
            "Of $total students, ${parts.joinToString("; ")}. $basis",
            sql, "exam_attendance"
        )
    }

    /**
     * The students at one exact SGPA.
     *
     * "List students who scored 10 SGPA" abstained, while "how many students
     * scored above 9.0 SGPA" answered the same true zero exactly. The
     * difference was a comparator, not a fact.
     *
     * The empty answer branches on the maximum because one sentence cannot
     * serve both misses. Above the top of the scale, naming the real maximum
     * IS the answer -- nobody reached 10, the best is 8.82. Inside the range,
     * quoting a maximum that is higher than the number asked about reads as a
     * contradiction, so the miss is reported as what it is: no row holds that
     * exact value, to the two decimals these records keep.
     */
    fun studentsWithSgpa(value: Double): TemplateResult {
        val sql = "SELECT roll_no, name, sgpa FROM students " +
            "WHERE sgpa IS NOT NULL AND ROUND(sgpa, 2) = ROUND(?, 2) ORDER BY sgpa DESC, roll_no LIMIT 100"
        val rows = db.conn.query(sql, { it.bindDouble(1, value) }) {
            Triple(it.getText(0), if (it.isNull(1)) null else it.getText(1), it.getDouble(2))
        }
        val t = trimNum(value)
        if (rows.isNotEmpty()) {
            val body = buildString {
                append("${rows.size} student${if (rows.size == 1) "" else "s"} scored exactly $t SGPA:\n")
                rows.forEach { (roll, name, sgpa) ->
                    append("- ${label(name, roll)}: SGPA ${"%.2f".format(sgpa)}\n")
                }
            }
            return TemplateResult(body.trimEnd(), sql, "students_with_sgpa")
        }
        val max = db.conn.query("SELECT MAX(sgpa) FROM students") {
            if (it.isNull(0)) null else it.getDouble(0)
        }.firstOrNull()
        val body = when {
            max == null -> "No SGPA is recorded for any student, so nobody can be listed at $t."
            value > max -> "No student has an SGPA of $t. The highest SGPA in these records is " +
                "${"%.2f".format(max)}."
            else -> "No student has an SGPA of exactly $t. SGPA is recorded here to two decimal " +
                "places, so an exact value often matches nobody — ask for above or below $t if " +
                "you meant a range."
        }
        return TemplateResult(body, sql, "students_with_sgpa")
    }

    fun supplementaryCount(): TemplateResult {
        val sql = "SELECT COUNT(*) FROM students WHERE is_supply = 1"
        val n = db.conn.query(sql) { it.getLong(0) }.first()
        return TemplateResult(
            if (n == 0L) "No students appeared for a supplementary examination."
            else "$n students appeared for a supplementary examination.",
            sql, "supplementary_count"
        )
    }

    // --- questions read by ResultQuestion ---------------------------------

    /**
     * Subject names, from the syllabus tables among the college's documents,
     * for the codes the results use. The results themselves hold only codes, so
     * without this "how many failed in Theory of Computation" has no answer.
     *
     * One name can belong to two codes (Business Communication is an elective
     * in both branches), so the value is a list.
     */
    val subjectNames: Map<String, List<String>> by lazy {
        val used = db.conn.query("SELECT DISTINCT subject_code FROM student_subjects") { it.getText(0) }
        val out = LinkedHashMap<String, MutableSet<String>>()
        runCatching {
            db.conn.query("SELECT content FROM chunks WHERE content LIKE '%| BT%'") { it.getText(0) }
        }.getOrDefault(emptyList()).forEach { text ->
            for (m in SYLLABUS_ROW.findAll(text)) {
                val letters = m.groupValues[2].split('/').filter { it.isNotEmpty() }
                val title = m.groupValues[3].replace("&amp;", "&").replace(Regex("""\(.*?\)"""), " ")
                    .replace(Regex("""^\s*(?:Open )?Elective[-IVX]*:"""), " ")
                val parts = if (letters.isEmpty()) listOf(title) else title.split(" / ")
                if (letters.isNotEmpty() && parts.size != letters.size) continue
                parts.forEachIndexed { i, part ->
                    val code = m.groupValues[1] + (letters.getOrNull(i) ?: "")
                    if (code !in used) return@forEachIndexed
                    val name = part.lowercase().replace("&", " and ").replace(Regex("""[^a-z0-9 ]"""), " ")
                        .replace(Regex("""\b(?:project) i\b"""), "project").trim().split(Regex("""\s+"""))
                    if (name.size < 2) return@forEachIndexed
                    out.getOrPut(name.joinToString(" ")) { sortedSetOf() } += code
                    // "TOC", "HCI". Two letters are left out: too many of them are words.
                    val initials = name.joinToString("") { it.take(1) }
                    if (initials.length == 3 && "and" !in name) out.getOrPut(initials) { sortedSetOf() } += code
                }
            }
        }
        out.mapValues { it.value.toList() }
    }

    /** A named code as the results spell it: "BTHM505" is sat as BTHM505B. */
    private fun codesLike(code: String): List<String> = db.conn.query(
        "SELECT DISTINCT subject_code FROM student_subjects WHERE subject_code = ?1 " +
            "OR (subject_code LIKE ?1 || '_' AND NOT EXISTS (SELECT 1 FROM student_subjects WHERE subject_code = ?1)) " +
            "ORDER BY subject_code",
        { it.bindText(1, code) },
    ) { it.getText(0) }

    private fun title(code: String): String {
        val name = subjectNames.entries.filter { code in it.value }.maxByOrNull { it.key.length }?.key ?: return code
        return "$code (" + name.split(' ').joinToString(" ") { w ->
            if (w in setOf("and", "of", "in")) w else if (w == "dbms") "DBMS" else w.replaceFirstChar { it.uppercase() }
        } + ")"
    }

    private fun codes(list: List<String>, join: String = " or ") = list.joinToString(join) { title(it) }
    private fun inList(values: Collection<String>) = values.joinToString(",", "(", ")") { "'${it.replace("'", "")}'" }
    private fun students(n: Long) = if (n == 1L) "1 student" else "$n students"
    private fun failing(grades: List<String>) = grades.toSet() == Grades.FAIL_GRADES
    private fun gradeText(g: List<String>) = if (g.size < 3) g.joinToString(" or ") else g.dropLast(1).joinToString(", ") + " or " + g.last()

    /** Answers one question that [ResultQuestion] read in full. Every condition in it is applied. */
    fun run(plan: ResultQuestion.Plan): TemplateResult {
        val named = when (plan) {
            is ResultQuestion.Plan.Count -> plan.who.subjects.flatMap { it.codes }
            is ResultQuestion.Plan.Share -> plan.who.subjects.flatMap { it.codes }
            is ResultQuestion.Plan.Figure -> plan.who.subjects.flatMap { it.codes }
            is ResultQuestion.Plan.Entries -> plan.codes
            is ResultQuestion.Plan.CommonGrade -> plan.codes
            is ResultQuestion.Plan.Distribution -> plan.codes
            is ResultQuestion.Plan.SubjectRank -> plan.codes
            is ResultQuestion.Plan.Credits -> plan.codes
            else -> emptyList()
        }
        val real = named.associateWith { codesLike(it) }
        // A code nobody sat is not a subject with nobody failing.
        real.entries.firstOrNull { it.value.isEmpty() }?.let {
            return TemplateResult(
                "The results tables hold no subject with the code ${it.key}, so there is no figure for it.",
                "codesLike(${it.key})", "results_question",
            )
        }
        fun List<String>.known() = flatMap { real.getValue(it) }.distinct()
        fun ResultQuestion.Who.known() = copy(subjects = subjects.map { it.copy(codes = it.codes.known()) })
        return when (plan) {
            is ResultQuestion.Plan.Count -> countWho(plan.who.known(), plan.list)
            is ResultQuestion.Plan.Share -> shareOf(plan.who.known(), plan.base)
            is ResultQuestion.Plan.PassFail -> passFail()
            is ResultQuestion.Plan.Figure -> figure(plan.stat, plan.column, plan.who.known())
            is ResultQuestion.Plan.Entries -> gradeEntries(plan.grades, plan.codes.known())
            is ResultQuestion.Plan.CommonGrade -> commonGrade(plan.most, plan.codes.known())
            is ResultQuestion.Plan.Distribution -> distribution(plan.codes.known())
            is ResultQuestion.Plan.SubjectRank -> subjectRank(plan.grades, plan.most, plan.codes.known())
            is ResultQuestion.Plan.SubjectsWhere -> subjectsWhere(plan.grades, plan.times, plan.count)
            is ResultQuestion.Plan.Subjects -> subjects(plan.credit, plan.audit, plan.count)
            is ResultQuestion.Plan.SubjectRates -> subjectPassRates(plan.worstFirst, limit = 50)
            is ResultQuestion.Plan.Credits -> credits(plan.codes.known(), plan.rank)
            ResultQuestion.Plan.Spread -> spread()
            ResultQuestion.Plan.MostFails -> mostFails()
            ResultQuestion.Plan.FailingGrades -> failingGrades()
            ResultQuestion.Plan.Load -> load()
        }
    }

    private fun result(text: String, sql: String) = TemplateResult(text, sql, "results_question")

    /** SQL conditions on `students s`, and the same conditions in words. */
    private fun where(who: ResultQuestion.Who): Pair<String, String> {
        val sql = ArrayList<String>()
        val said = ArrayList<String>()
        fun range(r: ResultQuestion.Range, column: ResultQuestion.Column) {
            val lo = r.low
            val hi = r.high
            sql += "s.${column.sql} IS NOT NULL"
            lo?.let { sql += "s.${column.sql} ${if (it.closed) ">=" else ">"} ${it.value}" }
            hi?.let { sql += "s.${column.sql} ${if (it.closed) "<=" else "<"} ${it.value}" }
            val a = if (column == ResultQuestion.Column.SGPA) "an SGPA" else "total marks"
            said += "have $a " + when {
                lo != null && lo.value == hi?.value -> "of exactly ${trimNum(lo.value)}"
                lo != null && hi != null && lo.closed && hi.closed -> "from ${trimNum(lo.value)} to ${trimNum(hi.value)} (both included)"
                else -> listOfNotNull(
                    lo?.let { if (it.closed) "of ${trimNum(it.value)} or above" else "above ${trimNum(it.value)}" },
                    hi?.let { if (it.closed) "of ${trimNum(it.value)} or below" else "below ${trimNum(it.value)}" },
                ).joinToString(" and ")
            }
        }
        who.result?.let {
            sql += "s.result = '$it'"
            said += if (it == "FAIL") "failed" else "passed"
        }
        who.sgpa?.let { range(it, ResultQuestion.Column.SGPA) }
        who.aboveAverage?.let { up ->
            val avg = db.conn.query("SELECT AVG(sgpa) FROM students") { if (it.isNull(0)) 0.0 else it.getDouble(0) }.first()
            sql += "s.sgpa IS NOT NULL AND s.sgpa ${if (up) ">" else "<"} (SELECT AVG(sgpa) FROM students)"
            said += "have an SGPA ${if (up) "above" else "below"} the average of ${"%.2f".format(avg)}"
        }
        who.marks?.let { range(it, ResultQuestion.Column.MARKS) }
        who.fails?.let { n ->
            val top = n.last == Int.MAX_VALUE
            val count = "(SELECT COUNT(DISTINCT f.subject_code) FROM student_subjects f " +
                "WHERE f.roll_no = s.roll_no AND f.grade IN ($failList))"
            sql += if (top) "$count >= ${n.first}" else "$count BETWEEN ${n.first} AND ${n.last}"
            said += when {
                n.last == 0 -> "failed no subject"
                n.first == n.last -> "failed exactly ${n.first} subject${if (n.first == 1) "" else "s"}"
                top -> "failed ${n.first} or more subjects"
                n.first == 0 -> "failed at most ${n.last} subject${if (n.last == 1) "" else "s"} (including those who failed none)"
                else -> "failed ${n.first} to ${n.last} subjects"
            }
        }
        if (who.failedAll) {
            sql += "NOT EXISTS (SELECT 1 FROM student_subjects p WHERE p.roll_no = s.roll_no " +
                "AND p.grade NOT IN ($failList) AND p.grade NOT IN ($auditList))"
            said += "failed every graded subject they took"
        }
        if (who.grades.isNotEmpty()) {
            val t = who.gradeTimes
            sql += "(SELECT COUNT(*) FROM student_subjects g WHERE g.roll_no = s.roll_no AND g.grade IN ${inList(who.grades)}) " +
                if (t.last == Int.MAX_VALUE) ">= ${t.first}" else "BETWEEN ${t.first} AND ${t.last}"
            said += "have ${gradeText(who.grades)} in " + when {
                t.first == t.last -> "exactly ${t.first} subject${if (t.first == 1) "" else "s"}"
                t.last != Int.MAX_VALUE -> "${t.first} to ${t.last} subjects"
                t.first == 1 -> "at least one subject"
                else -> "${t.first} or more subjects"
            }
        }
        if (who.without.isNotEmpty()) {
            sql += "NOT EXISTS (SELECT 1 FROM student_subjects w WHERE w.roll_no = s.roll_no AND w.grade IN ${inList(who.without)})"
            said += "have no ${gradeText(who.without)} in any subject"
        }
        for (part in who.subjects) {
            val test = when {
                part.grades.isNotEmpty() -> " AND x.grade IN ${inList(part.grades)}"
                part.failed == true -> " AND x.grade IN ($failList)"
                part.failed == false -> " AND x.grade NOT IN ($failList)"
                else -> ""
            }
            sql += "EXISTS (SELECT 1 FROM student_subjects x WHERE x.roll_no = s.roll_no AND x.subject_code IN ${inList(part.codes)}$test)"
            said += when {
                part.grades.isNotEmpty() -> "got ${gradeText(part.grades)} in "
                part.failed == true -> "failed "
                part.failed == false -> "passed "
                else -> "took "
            } + codes(part.codes)
        }
        return (if (sql.isEmpty()) "1" else sql.joinToString(" AND ")) to said.joinToString(" and ")
    }

    private fun count(where: String): Long =
        db.conn.query("SELECT COUNT(*) FROM students s WHERE $where") { it.getLong(0) }.first()

    /**
     * Who an SGPA figure is about. Queried, not assumed: it goes away by itself
     * once a bundle records an SGPA for everybody.
     */
    private fun sgpaCover(): String {
        val (all, with) = db.conn.query("SELECT COUNT(*), COUNT(sgpa) FROM students") { it.getLong(0) to it.getLong(1) }.first()
        return if (with == all) "" else " Only the $with students with a recorded SGPA are counted; the other ${all - with} have none."
    }

    /** Does anybody meeting the rest of [who] have an SGPA of exactly [value]? */
    fun anyoneAt(who: ResultQuestion.Who, value: Double): Boolean {
        val edge = ResultQuestion.Bound(value, true)
        return count(where(who.copy(sgpa = ResultQuestion.Range(edge, edge))).first) > 0L
    }

    private fun countWho(who: ResultQuestion.Who, list: Boolean): TemplateResult {
        val (where, said) = where(who)
        val sql = "SELECT s.roll_no, s.name FROM students s WHERE $where ORDER BY s.roll_no"
        val n = count(where)
        val failSide = who.result == "FAIL" || (who.fails?.first ?: 0) > 0 || who.subjects.any { it.failed == true }
        val gap = if (n == 0L) emptyIntersectionNote(who.sgpa != null, failSide)?.let { " $it" }.orEmpty() else ""
        val cover = if ((who.sgpa != null || who.aboveAverage != null) && gap.isEmpty()) sgpaCover() else ""
        val verb = if (n == 1L) said.replace(Regex("""\bhave\b"""), "has") else said
        val line = (if (n == 0L) "No students $said." else "${students(n)} ${verb.ifEmpty { "are in the results tables" }}.") + gap + cover
        if (!list || n == 0L) return result(line, sql)
        val rows = db.conn.query("$sql LIMIT $LIST_LIMIT") { label(if (it.isNull(1)) null else it.getText(1), it.getText(0)) }
        val more = if (n > rows.size) "\n…and ${n - rows.size} more." else ""
        return result(line + "\n" + rows.joinToString("\n") { "- $it" } + more, sql)
    }

    private fun shareOf(who: ResultQuestion.Who, base: ResultQuestion.Who): TemplateResult {
        val (where, said) = where(who)
        // "What percent got EX in BTCOL506" is a share of those who sat it.
        val sat = who.subjects.singleOrNull()?.takeIf { base.everyone && who == ResultQuestion.Who(subjects = listOf(it)) && (it.failed != null || it.grades.isNotEmpty()) }
        val (of, ofSaid) = if (sat != null) where(ResultQuestion.Who(subjects = listOf(ResultQuestion.InSubject(sat.codes)))) else where(base)
        val n = count("$where AND $of")
        val total = count(of)
        val sql = "SELECT 100.0 * COUNT(*) FILTER (WHERE $where) / COUNT(*) FROM students s WHERE $of"
        fun pct(a: Long, b: Long) = if (b == 0L) "0.0%" else "${"%.1f".format(100.0 * a / b)}%"
        val did = if (sat == null) said else if (sat.failed == true) "failed it" else if (sat.failed == false) "passed it" else "got ${gradeText(sat.grades)} in it"
        var text = "Of the $total students" + (if (ofSaid.isEmpty()) "" else " who $ofSaid") + ", $n (${pct(n, total)}) $did."
        if (who.sgpa != null || who.aboveAverage != null) {
            val with = count("$of AND s.sgpa IS NOT NULL")
            if (with != total) text += " ${total - with} of those $total have no SGPA recorded; of the $with who do, it is ${pct(n, with)}."
        }
        return result(text, sql)
    }

    private fun passFail(): TemplateResult {
        val pass = passPercentage()
        val fail = failPercentage()
        return result(pass.answer + " " + fail.answer, pass.debugSql + " ; " + fail.debugSql)
    }

    private fun figure(stat: ResultQuestion.Stat, column: ResultQuestion.Column, who: ResultQuestion.Who): TemplateResult {
        val (where, said) = where(who)
        val sql = "SELECT s.${column.sql} FROM students s WHERE $where ORDER BY s.${column.sql}"
        val all = db.conn.query(sql) { if (it.isNull(0)) null else it.getDouble(0) }
        val v = all.filterNotNull()
        val whom = if (said.isEmpty()) "students" else "students who $said"
        if (all.isEmpty()) return result("No students $said, so there is no figure to give.", sql)
        if (v.isEmpty()) return result("No ${column.label} is recorded for $whom: all ${all.size} of those records leave it blank.", sql)
        val x = when (stat) {
            ResultQuestion.Stat.AVERAGE -> v.average()
            ResultQuestion.Stat.HIGHEST -> v.last()
            ResultQuestion.Stat.LOWEST -> v.first()
            ResultQuestion.Stat.MEDIAN -> (v[(v.size - 1) / 2] + v[v.size / 2]) / 2
        }
        val shown = if (column == ResultQuestion.Column.MARKS && x == Math.floor(x)) trimNum(x) else "%.2f".format(x)
        val holders = v.count { it == x }
        val by = if (stat == ResultQuestion.Stat.HIGHEST || stat == ResultQuestion.Stat.LOWEST) ", held by ${students(holders.toLong())}" else ""
        val blank = all.size - v.size
        val across = if (blank == 0) "across all ${all.size} $whom" else
            "across the ${v.size} of ${all.size} $whom who have one (the other $blank have no ${column.label} recorded)"
        return result("The ${stat.name.lowercase()} ${column.label} is $shown$by, $across.", sql)
    }

    private fun gradeEntries(grades: List<String>, codes: List<String>): TemplateResult {
        val at = "grade IN ${inList(grades)}" + if (codes.isEmpty()) "" else " AND subject_code IN ${inList(codes)}"
        val sql = "SELECT COUNT(*), COUNT(DISTINCT roll_no) FROM student_subjects WHERE $at"
        val (n, who) = db.conn.query(sql) { it.getLong(0) to it.getLong(1) }.first()
        val place = if (codes.isEmpty()) "across all subjects" else "in ${codes(codes)}"
        return result(
            if (n == 0L) "No ${gradeText(grades)} grade was given $place."
            else "${gradeText(grades)} was given $n time${if (n == 1L) "" else "s"} $place, to ${students(who)}.", sql,
        )
    }

    private fun tally(codes: List<String>): Pair<List<Pair<String, Long>>, String> {
        val sql = "SELECT grade, COUNT(*) FROM student_subjects WHERE grade IS NOT NULL" +
            (if (codes.isEmpty()) "" else " AND subject_code IN ${inList(codes)}") + " GROUP BY grade ORDER BY COUNT(*) DESC, grade"
        return db.conn.query(sql) { it.getText(0) to it.getLong(1) } to sql
    }

    private fun commonGrade(most: Boolean, codes: List<String>): TemplateResult {
        val (all, sql) = tally(codes)
        val graded = all.filterNot { Grades.isAudit(it.first) }
        val place = if (codes.isEmpty()) "across all subjects" else "in ${codes(codes)}"
        if (graded.isEmpty()) return result("Every entry $place is an audit entry, so there is no most common grade.", sql)
        val at = if (most) graded.first().second else graded.last().second
        val top = graded.filter { it.second == at }.map { it.first }
        val audit = all.filter { Grades.isAudit(it.first) }.sumOf { it.second }
        return result(
            "The ${if (most) "most" else "least"} common grade${if (top.size > 1) "s" else ""} $place ${if (top.size > 1) "are" else "is"} ${top.joinToString(" and ")}, given $at time${if (at == 1L) "" else "s"}" +
                (if (top.size > 1) " each" else "") + "." +
                (if (audit > 0) " Audit entries (AU, $audit) are not counted as a grade." else ""), sql,
        )
    }

    private fun distribution(codes: List<String>): TemplateResult {
        val (all, sql) = tally(codes)
        val order = Grades.GRADE_POINTS.entries.sortedByDescending { it.value }.map { it.key } + Grades.AUDIT_GRADES
        val head = if (codes.isEmpty()) "Grades given across all subjects:" else "Grades given in ${codes(codes)}:"
        return result(head + "\n" + all.sortedBy { order.indexOf(it.first) }.joinToString("\n") { (g, n) ->
            "- $g: $n" + if (Grades.isAudit(g)) " (audit)" else if (Grades.isFail(g)) " (fail)" else ""
        }, sql)
    }

    /** How many of [grades] each graded subject holds, most first. Audit courses cannot be failed, so they are left out. */
    private fun perSubject(grades: List<String>, codes: List<String> = emptyList()): Pair<List<Pair<String, Long>>, String> {
        val audit = grades.any { Grades.isAudit(it) }
        val sql = "SELECT subject_code, COUNT(*) FILTER (WHERE grade IN ${inList(grades)}) AS n FROM student_subjects WHERE 1" +
            (if (audit) "" else " AND grade NOT IN ($auditList)") +
            (if (codes.isEmpty()) "" else " AND subject_code IN ${inList(codes)}") +
            " GROUP BY subject_code ORDER BY n DESC, subject_code"
        return db.conn.query(sql) { it.getText(0) to it.getLong(1) } to sql
    }

    private fun subjectRank(grades: List<String>, most: Boolean?, codes: List<String>): TemplateResult {
        val (rows, sql) = perSubject(grades, codes)
        val what = if (failing(grades)) "failures" else "${gradeText(grades)} grades"
        if (rows.isEmpty()) return result("Those are audit courses, which carry no pass or fail.", sql)
        if (rows.all { it.second == 0L }) return result("None of the ${rows.size} graded subjects has any ${what.removeSuffix("s")}.", sql)
        fun line(r: Pair<String, Long>) = "- ${r.first}: ${r.second}"
        if (most == null) return result("Number of $what per subject:\n" + rows.joinToString("\n", transform = ::line), sql)
        val at = if (most) rows.first().second else rows.last().second
        val top = rows.filter { it.second == at }
        val rest = (if (most) rows else rows.reversed()).filter { it.second != at }.take(3)
        val lead = "${top.joinToString(", ") { title(it.first) }} ${if (top.size == 1) "has" else "each have"} the ${if (most) "most" else "fewest"} $what: " +
            (if (at == 0L) "none" else "$at") + "."
        return result(lead + if (rest.isEmpty()) "" else "\nNext:\n" + rest.joinToString("\n", transform = ::line), sql)
    }

    private fun subjectsWhere(grades: List<String>, times: IntRange, count: Boolean): TemplateResult {
        val (rows, sql) = perSubject(grades)
        val hit = rows.filter { it.second >= times.first && it.second <= times.last }
        val what = if (failing(grades)) "failure" else "${gradeText(grades)} grade"
        val how = when {
            times.last == 0 -> "no ${what}s"
            times.first == times.last -> "exactly ${times.first} $what${if (times.first == 1) "" else "s"}"
            times.last == Int.MAX_VALUE -> "${if (times.first <= 1) "at least 1 $what" else "${times.first} or more ${what}s"}"
            else -> "from ${times.first} to ${times.last} ${what}s"
        }
        val verb = if (hit.size == 1) "has" else "have"
        val lead = (if (hit.isEmpty()) "None" else "${hit.size}") + " of the ${rows.size} graded subjects ${if (hit.isEmpty()) "has" else verb} $how"
        val body = if (hit.isEmpty()) "." else if (times.last == 0) ": ${hit.joinToString(", ") { title(it.first) }}." else
            ":\n" + hit.joinToString("\n") { "- ${it.first}: ${it.second}" }
        val audit = subjectTable().count { it.audit }
        return result(lead + body + if (times.last == 0 && failing(grades) && audit > 0) " The $audit audit courses are left out: nobody can fail those." else "", sql)
    }

    private class Sub(val code: String, val credit: Long, val audit: Boolean, val took: Long)
    private val subjectSql = "SELECT subject_code, MAX(credit), MIN(grade IN ($auditList)), COUNT(*) FROM student_subjects GROUP BY subject_code ORDER BY subject_code"
    private fun subjectTable() = db.conn.query(subjectSql) { Sub(it.getText(0), if (it.isNull(1)) 0 else it.getLong(1), it.getLong(2) != 0L, it.getLong(3)) }

    private fun subjects(credit: Int?, audit: Boolean?, count: Boolean): TemplateResult {
        val all = subjectTable()
        val hit = all.filter { (credit == null || it.credit == credit.toLong()) && (audit == null || it.audit == audit) }
        val kind = (if (audit == true) " audit" else if (audit == false) " graded" else "")
        val worth = if (credit == null) "" else " worth $credit credit${if (credit == 1) "" else "s"}"
        if (hit.isEmpty()) return result("No$kind subject in the results tables is$worth.", subjectSql)
        val audits = if (audit == null && credit == null) all.count { it.audit } else 0
        val note = if (audits > 0) " (${all.size - audits} graded and $audits audit)" else ""
        val s = if (hit.size == 1) "subject" else "subjects"
        val list = hit.joinToString(", ") { it.code }
        return result("The results tables hold ${hit.size}$kind $s$worth$note: $list.", subjectSql)
    }

    private fun credits(codes: List<String>, most: Boolean?): TemplateResult {
        val all = subjectTable()
        fun c(n: Long) = "$n credit${if (n == 1L) "" else "s"}"
        if (codes.isNotEmpty()) {
            return result(all.filter { it.code in codes }.joinToString("\n") {
                "${title(it.code)} carries ${c(it.credit)}." + if (it.audit) " It is an audit course." else ""
            }, subjectSql)
        }
        if (most != null) {
            val graded = all.filterNot { it.audit }
            val at = if (most) graded.maxOf { it.credit } else graded.minOf { it.credit }
            return result("The ${if (most) "most" else "fewest"} credits any graded subject carries is $at: " +
                graded.filter { it.credit == at }.joinToString(", ") { it.code } + ".", subjectSql)
        }
        val sql = "SELECT DISTINCT SUM(credit) FROM student_subjects GROUP BY roll_no ORDER BY 1"
        val totals = db.conn.query(sql) { it.getLong(0) }
        val per = if (totals.size == 1) "Each student's subjects add up to ${c(totals[0])}." else
            "Students' subjects add up to between ${totals.first()} and ${c(totals.last())}."
        return result(per + " By subject:\n" + all.joinToString("\n") { "- ${it.code}: ${c(it.credit)}" + if (it.audit) " (audit)" else "" }, sql)
    }

    private fun spread(): TemplateResult {
        val sql = "SELECT MIN(sgpa), MAX(sgpa) FROM students"
        val (lo, hi) = db.conn.query(sql) { if (it.isNull(0)) null else it.getDouble(0) to it.getDouble(1) }.first()
            ?: return result("No SGPA is recorded for any student.", sql)
        return result("SGPA runs from ${"%.2f".format(lo)} to ${"%.2f".format(hi)}, a difference of ${"%.2f".format(hi - lo)}." + sgpaCover(), sql)
    }

    private fun failingGrades(): TemplateResult {
        val fail = Grades.FAIL_GRADES.toList()
        val pass = Grades.GRADE_POINTS.entries.sortedByDescending { it.value }.map { it.key }.filterNot { Grades.isFail(it) }
        return result(
            "${fail.joinToString(", ")} is the only failing grade. ${pass.joinToString(", ")} are all passes, and " +
                "${Grades.AUDIT_GRADES.joinToString(", ")} marks an audit course, which has no pass or fail.",
            "(grade scale from Grades)",
        )
    }

    private fun mostFails(): TemplateResult {
        val sql = "SELECT n, COUNT(*) FROM (SELECT COUNT(DISTINCT subject_code) AS n FROM student_subjects " +
            "WHERE grade IN ($failList) GROUP BY roll_no) GROUP BY n ORDER BY n DESC LIMIT 1"
        val (n, who) = db.conn.query(sql) { it.getLong(0) to it.getLong(1) }.firstOrNull()
            ?: return result("No student failed any subject.", sql)
        return result("The most subjects failed by any one student is $n. ${students(who)} failed that many.", sql)
    }

    private fun load(): TemplateResult {
        val sql = "SELECT DISTINCT COUNT(*), SUM(grade IN ($auditList)) FROM student_subjects GROUP BY roll_no ORDER BY 1"
        val rows = db.conn.query(sql) { it.getLong(0) to it.getLong(1) }
        val each = rows.singleOrNull()
            ?: return result("Students have between ${rows.first().first} and ${rows.last().first} subjects each.", sql)
        return result("Each student has ${each.first} subjects on record" + (if (each.second > 0) ", ${each.second} of them audit" else "") +
            ". There are ${subjectTable().size} different subjects in the tables altogether.", sql)
    }

    private fun label(name: String?, roll: String) = if (name.isNullOrBlank()) roll else "$name ($roll)"

    private fun trimNum(d: Double) = if (d == d.toLong().toDouble()) d.toLong().toString() else d.toString()

    companion object {
        /** Enough to read through on a phone. The count above the list is always the full one. */
        private const val LIST_LIMIT = 50

        /** "| BTHM505 (A/B) | Elective-III: Economics & Management / Business Communication |" */
        private val SYLLABUS_ROW =
            Regex("""\|\s*(BT[A-Z]+\d{3}[A-Z]?)\s*(?:\(([A-Z](?:/[A-Z])*)\))?\s*\|\s*([^|\n]+?)\s*\|""")

        private val NAME_STOPWORDS = setOf(
            "RESULT", "RESULTS", "RECORD", "MARKSHEET", "MARKS", "GRADE", "GRADES",
            "SCORE", "SCORES", "DETAILS", "CGPA", "SGPA", "GPA", "STUDENT",
            "SEARCH", "FOR", "OF", "THE", "SHOW", "ME", "WHAT", "IS",
        )
    }
}

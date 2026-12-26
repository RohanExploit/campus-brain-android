# Training examples for a small "does this line answer this question" model
Invent everything. Do not use the text or the questions of any real corpus or test.
Write to the JSONL file named in your task, one JSON object per line, one organization after another:
 {"org":"<short name>","type":"doc","title":"Leave rules","lines":["...","..."]}      documents: 6-9 per organization, 8-20 lines each.
   A line is one full sentence, one list item, or one table row written "Column: cell; Column: cell; ...". Facts must be specific (amounts, days, times, names, places, limits, conditions).
   Include sibling facts that are easy to confuse (several fees, several deadlines, several people, different limits per group).
 {"org":"...","type":"q","q":"...","title":"Leave rules","answer":[3],"kind":"answer"}     answer = 0-based line numbers in that document that EACH fully answer the question by themselves (usually one)
 {"org":"...","type":"q","q":"...","kind":"none","close":[["Leave rules",3],["Pay",1]]}    a question nobody can answer from this organization's documents; close = 1-3 lines a careless reader would wrongly offer
Questions are what real people in India type on a phone: situations rather than the document's words ("my kid is ill, how early do I tell someone"), short keywords
("gym fee monthly"), a few typos, some long and chatty, some formal. At least 60% must avoid the line's main nouns and verbs. About 45% of questions are kind "none",
and most of those are near misses: right topic, wrong detail (asks weight when only power is given; asks a password when only the password rule is given; asks why when only what is stated; asks about another
company, city, branch, year or person than the documents cover; asks a price where only a deadline is given). Also some yes/no questions, and answers that apply a rule to the asker's case
("I was late four times this month, will I lose anything" -> the line about late arrivals).
Re-read every pair: would a fair person say the line answers the question? If not, fix or drop it. Every organization must differ from textile mill, courier, bank office, software firm, colleges, schools, coaching, refrigerator, bicycle, furniture, solar, library, diagnostics, sports club, cooperative.
Question style mix: a third short keyword or half-sentence, a third situations in the asker's own words, a third plain. Table rows in at least a quarter of documents.
Final message: counts only.

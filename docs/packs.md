# Organization packs

One app, many organizations. A pack holds everything special to one of them, so
the engine never has to know whether it is serving a college or a company.

| Pack | What it is |
|---|---|
| `college` | The original app. Its corpus is `brain.db`, unchanged. |
| `jalvetra` | Jalvetra Pumps, an invented company: 20 documents and a stock table. Every name, price and rule in it is made up. |

## What a pack is made of

| File | Holds |
|---|---|
| `app/src/main/resources/packs/<id>/pack.json` | Names, words, table description, screen text |
| `app/src/main/assets/<corpus.asset>` | The searchable database |
| `packs/<id>/` (under `android-app/`) | The source documents and table, for packs built with `build_pack.py` |
| `app/src/main/resources/packs/index.json` | The packs in this build, in the order the app lists them |

## Adding an organization

1. Put its documents in `android-app/packs/<id>/docs/` as Markdown: `# Title`,
   `category: Name`, then a `##` heading for each passage of up to 1,000
   characters. Put its table beside them as `<table>.csv`.
2. Copy `resources/packs/jalvetra/pack.json` to `resources/packs/<id>/` and
   change it.
3. Add the id to `resources/packs/index.json`.
4. Run `python scripts/build_pack.py android-app/packs/<id> --minilm <folder>`.
5. Run the tests. `OrgPackTest` checks that every column the pack names exists.

No Kotlin changes. If a new organization needs one, the engine is missing
something and that is the thing to fix.

## `pack.json`

| Field | Meaning |
|---|---|
| `format` | `1`. A pack from a newer app is refused. |
| `id`, `name`, `languages` | `languages` is a label for now. Only English works until phase 3. |
| `corpus.asset`, `corpus.user_corpus` | The database, and the file that holds what this organization's user imports. Both must be unique to the pack. |
| `scope.own` | Names that mean "us", in lower case. |
| `scope.other_names`, `scope.other_kinds` | Other organizations by name, and nouns that make a capitalised name one ("Traders", "University"). A question about their records is refused. |
| `scope.refusal` | That refusal. `{name}` is what was asked about. |
| `topics.terms` | Everyday words here. They mark a question as in scope, and say nothing about which document answers it. |
| `topics.off_topic`, `topics.off_topic_reply` | Plainly unrelated subjects, and the reply to them. |
| `topics.min_coverage` | How much of a question one passage must cover to answer it, from 0 (off) to 1. 0.75 stops "what is the salary of Tejas" being answered with another sentence about Tejas. The college is 0, as it was measured. |
| `messages` | The reply to a blank question, and the labels under a cloud answer. |
| `answering.cloud` | May an unanswered question go to the optional cloud model? |
| `answering.meaning_routes` | Use the averaged campus questions to pick a route. Only right for the college. |
| `records.kind` | `student_results`, `table` or `none`. |
| `ui` | Suggested questions, the Ask screen's text, whether the Results tab shows, and words to swap in shared text. |

### `records.kind = "table"`

Describes one table. The app turns a question into a SELECT from this
description, and every figure it states is computed.

- **`item`**: what a row is about, and what people call it. `unit_words` are the
  names that mean the things and not the kinds of them: "how many pumps" is a
  number of units, "how many products" is not.
- **`columns`**: `name` columns match by their opening words ("Khet" finds all
  three Khet pumps), `code` and `group` columns match whole values, and `number`
  columns are figures. `adds_up` says whether a total means anything: stock does,
  a price does not. `sql` makes a computed column, like stock value.
  `aliases` lists what else people call a value ("Home" is also "domestic"), and
  `row_words` are words for one row's figure and not a total ("pile").
- **`conditions`**: named states, such as "out of stock" or "exactly at the
  reorder level". The longest phrase wins, and articles inside a phrase may be
  left out or added.
- **`not_held`**: what people will ask that this table cannot answer. It says so
  instead of answering something nearby.
- **`plain`**: words that say nothing in a question here, such as "catalogue".

From that it reads totals, counts, averages, rankings ("second cheapest", "the
most stocked in each warehouse"), two things side by side, ranges, exclusions,
codes, and two figures about one product. A near spelling is accepted for a word
nothing else explains: one letter dropped, doubled or swapped, or one wrong
letter in a product's name. A place name with a wrong letter is not accepted,
because it may be another place.

It answers only when it understood every word. "How many Zorba pumps do we
have" has a word nobody explained, so it goes to the documents and is not
answered with the number of pumps.

## What is still code

The college's fixed questions about results stay in `SqlTemplates.kt`, and its
attendance, scholarship and backlog readers stay in `AnswerCheck.kt`. The order
of those rules and their exceptions were each measured, so they were left alone.
The college pack owns the names, the topic words, the grade scale, the messages
and the suggestions.

Not in the format yet: who may see what. That is phase 4, and a field that
nothing enforces would be worse than no field.

## The safety line

`CollegeAnswersPinnedTest` asks the college side 685 questions and fails if any
answer, citation or query differs from what `main` gave before packs existed.
`OrgPackTest` fails if one byte of `brain.db` changes.

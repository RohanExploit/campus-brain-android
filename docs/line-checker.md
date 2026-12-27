# The line checker

`assets/reader/line_checker.onnx` answers one question: does this line of a
document answer this question? It returns a single number. It cannot write text.

## Why it exists

The search model turns the question and each line into separate vectors, so it
finds lines about the same thing. It cannot tell "Khet 500 is a 5 HP pump" from
an answer to "khet 500 weight in kg". On our practice questions, going by the
vectors alone answered most questions correctly and also answered four out of
five questions it should have refused.

## What it is

The same MiniLM the app already ships for search (6 layers, 384 wide), with one
output added and trained further as a cross-encoder. Weights are stored as int8,
one scale per row, and turned back into float when the file is opened, so the
result does not depend on the phone's processor. It adds 23 MB to the app.

## What it was trained on

1. SQuAD 2.0 training set (CC BY-SA 4.0): questions paired with the sentence
   that answers them, other sentences of the same page, and, for questions the
   page does not answer, the sentence that looks closest.
2. WikiTableQuestions training set (CC BY-SA 4.0): questions paired with table
   rows written as "Column: cell; Column: cell".
3. About 3,400 questions on 46 invented organizations, many of which their
   documents do not answer (`scripts/line_checker/syn/`). Four organizations
   were kept out, to choose settings on.
4. The practice questions of the stress test, and the recorded college questions
   whose answers were read by hand. The app's score on those is therefore not a
   measurement any more. The 350 held-out questions were never used here.

The scripts are in `scripts/line_checker/`. In order: `data.py`, `train.py`,
`syn.py`, `train.py`, `own.py`, `train.py`, `export.py`.

## Without it

If the file is missing or will not open, the reader goes by the vectors, and the
app still answers.

# Company Brain — iQOO Builders Cup idea submission

**Track:** Smart Education
**Team:** Rohan Gaikwad (lead)
**Live link:** https://github.com/RohanExploit/campus-brain-android

## Disclosure

Company Brain predates the Cup. The retrieval engine, benchmark and first Android
client were built in August–September 2026, and an earlier version was submitted to
the iQOO Hackathon 2026 (`docs/iqoo_submission.pdf`). This document submits the idea
and shows what already works. All prototype and finale work listed under
"Cup build plan" will be new work done during the Cup, kept on its own branch.

## Problem

A student's own record is the one document they cannot get an answer out of.
"Do I have a backlog in DBMS?", "Am I eligible for the scholarship?", "What's the
minimum attendance?" Today the answer comes from a WhatsApp rumour, a queue at the
admin office, or a photo of a notice board. India has roughly 43,000 colleges and
about 4 crore students. Colleges will not paste student records into a cloud LLM,
because those records are personal data, often of minors.

## Idea

An app that answers a student's questions about their own college records and
policies, in their own words, running entirely on their phone. Questions are routed
to four retrievers: SQL for numbers, vector search for facts, a graph for
relationships, and corpus-wide search for overall questions. Every answer cites the
document it came from. When no document answers the question, the app says so
instead of guessing.

## Why it needs the phone

- Student records stay on the device. The current app has no internet permission
  at all.
- Works in airplane mode, on campus Wi-Fi dead zones, and on cheap phones.
- Voice questions in Marathi, Hindi and English (Cup build).
- Uses the phone's own chip for embeddings and search, not a server.

## What already works (measured)

- 88.9% on a 208-question benchmark, against 62.5% for standard RAG and 69.7% for a
  GraphRAG-style system on the same 4 GB hardware.
- Multi-hop questions: 44/54 answered, against 8/54 for standard RAG.
- Says "I don't know" correctly on 20/20 unanswerable questions.
- Android app answers in under a millisecond on an iQOO phone (vivo I2501, Android 16),
  with a 1.9 MB on-device database.
- 415 Python and 41 Kotlin automated tests.

## Cup build plan (new work, Dec 16–27)

1. Turn on the on-device vector search so relationship and overall questions work on
   the phone, not just fact and number questions.
2. Add voice input in Marathi, Hindi and English, transcribed on the phone.
3. Build the knowledge graph on the phone instead of on a laptop.
4. Re-run the 208-question benchmark on the iQOO 16 and publish accuracy, latency,
   battery, heat and memory use.
5. Verify the release build on hardware.

## Impact

Students get instant, cited answers about results, fees, attendance and
scholarships without a queue. Colleges get fewer repeated questions at the admin
office without sending any student data to the cloud. One install per college
covers every student.

## Business model

Free for students. Colleges pay a yearly licence to load their own records and
policies. Answers never depend on licence status: an expired licence still answers
every question, it only blocks new document imports.

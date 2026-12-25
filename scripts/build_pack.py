"""Build one organization's corpus database from plain files.

    python scripts/build_pack.py android-app/packs/jalvetra

A pack folder holds `docs/*.md` and, optionally, one CSV table whose name
becomes the table name. The output is `app/src/main/assets/packs/<id>.db`, in
the same schema as `brain.db`, which this script never opens or writes.

Each document starts with `# Title` and `category: Name`, and each `##` heading
becomes one passage. The same input always gives the same bytes, so a rebuild
that changes the file means the content changed.

The passages also need vectors for the meaning search, from the same
all-MiniLM-L6-v2 file the phone runs. Pass `--minilm DIR` with the folder that
holds `model.onnx` and `vocab.txt`; needs onnxruntime, numpy and tokenizers.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import sqlite3
from pathlib import Path

APP = Path(__file__).resolve().parents[1] / "android-app" / "app" / "src" / "main"
MAX_CHARS = 1000

SCHEMA = """
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE chunks (id INTEGER PRIMARY KEY, doc_id TEXT NOT NULL, section TEXT, content TEXT NOT NULL);
CREATE TABLE embeddings (chunk_id INTEGER PRIMARY KEY REFERENCES chunks(id), vec BLOB NOT NULL);
CREATE TABLE documents (doc_id TEXT PRIMARY KEY, title TEXT NOT NULL, category TEXT NOT NULL,
  chunk_count INTEGER NOT NULL, preview TEXT);
CREATE INDEX idx_chunks_doc ON chunks(doc_id);
CREATE VIRTUAL TABLE chunks_fts USING fts5(
  content, doc_id, content='chunks', content_rowid='id', tokenize='porter unicode61');
"""


def read_doc(path: Path) -> tuple[str, str, list[tuple[str, str]]]:
    title, category, sections = path.stem, "Other", []
    heading, body = None, []

    def flush() -> None:
        text = "\n".join(body).strip()
        if text:
            # The opening passage carries the title the way the app reads one.
            name = heading or f"Subject: {title}"
            if len(text) > MAX_CHARS:
                raise SystemExit(f"{path.name}: \"{name}\" is over {MAX_CHARS} characters")
            sections.append((name, text))

    for line in path.read_text(encoding="utf-8").splitlines():
        if line.startswith("## "):
            flush()
            heading, body = line[3:].strip(), []
        elif line.startswith("# "):
            title = line[2:].strip()
        elif line.startswith("category:"):
            category = line.split(":", 1)[1].strip()
        else:
            body.append(line)
    flush()
    return title, category, sections


def embedder(folder: Path):
    import numpy as np
    import onnxruntime as ort
    from tokenizers import BertWordPieceTokenizer

    tok = BertWordPieceTokenizer(str(folder / "vocab.txt"), lowercase=True)
    session = ort.InferenceSession(str(folder / "model.onnx"), providers=["CPUExecutionProvider"])
    wanted = {i.name for i in session.get_inputs()}

    def embed(text: str) -> bytes:
        ids = tok.encode(text).ids[:256]
        feed = {
            "input_ids": np.array([ids], dtype=np.int64),
            "attention_mask": np.ones((1, len(ids)), dtype=np.int64),
            "token_type_ids": np.zeros((1, len(ids)), dtype=np.int64),
        }
        hidden = session.run(None, {k: v for k, v in feed.items() if k in wanted})[0][0]
        vec = hidden.mean(axis=0)
        return (vec / np.linalg.norm(vec)).astype("<f4").tobytes()

    return embed


def load_table(con: sqlite3.Connection, path: Path) -> int:
    rows = list(csv.DictReader(path.open(encoding="utf-8")))

    def kind(col: str) -> str:
        try:
            [float(r[col]) for r in rows]
            return "REAL" if any("." in r[col] for r in rows) else "INTEGER"
        except ValueError:
            return "TEXT"

    kinds = {c: kind(c) for c in rows[0]}
    cast = {"REAL": float, "INTEGER": int, "TEXT": str}
    con.execute(f"CREATE TABLE {path.stem} ({', '.join(f'{c} {t}' for c, t in kinds.items())})")
    con.executemany(
        f"INSERT INTO {path.stem} VALUES ({', '.join('?' * len(kinds))})",
        [[cast[t](r[c]) for c, t in kinds.items()] for r in rows],
    )
    return len(rows)


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("folder", type=Path)
    ap.add_argument("--minilm", type=Path, help="folder with model.onnx and vocab.txt")
    args = ap.parse_args()

    pack = json.loads((APP / "resources" / "packs" / args.folder.name / "pack.json").read_text(encoding="utf-8"))
    out = APP / "assets" / pack["corpus"]["asset"]
    if out.name == "brain.db":
        raise SystemExit("brain.db is not built by this script")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.unlink(missing_ok=True)

    docs = sorted((args.folder / "docs").glob("*.md"))
    if not docs:
        raise SystemExit(f"no documents in {args.folder}/docs")
    tables = sorted(args.folder.glob("*.csv"))
    # A fingerprint of the content, not a clock: the app copies the file out
    # again whenever this changes, and two builds of the same words are equal.
    stamp = hashlib.sha256(b"".join(p.read_bytes() for p in docs + tables)).hexdigest()[:16]
    embed = embedder(args.minilm) if args.minilm else None

    con = sqlite3.connect(out)
    con.executescript(SCHEMA)
    chunk_id = 0
    for path in docs:
        title, category, sections = read_doc(path)
        con.execute("INSERT INTO documents VALUES (?,?,?,?,?)",
                    (path.name, title, category, len(sections), sections[0][1][:200]))
        for section, text in sections:
            chunk_id += 1
            con.execute("INSERT INTO chunks VALUES (?,?,?,?)", (chunk_id, path.name, section, text))
            if embed:
                con.execute("INSERT INTO embeddings VALUES (?,?)", (chunk_id, embed(text)))
    con.execute("INSERT INTO chunks_fts(chunks_fts) VALUES ('rebuild')")
    rows = sum(load_table(con, t) for t in tables)
    con.executemany("INSERT INTO meta VALUES (?,?)", [
        ("tenant_id", pack["id"]), ("built_at_utc", stamp), ("chunk_count", str(chunk_id)),
        ("document_count", str(len(docs))), ("embedding_dim", "384"), ("table_row_count", str(rows)),
    ])
    con.commit()
    con.execute("VACUUM")
    con.close()
    print(f"{out.name}: {len(docs)} documents, {chunk_id} passages, {rows} table rows, "
          f"vectors={'yes' if embed else 'no'}, {out.stat().st_size // 1024} KB")


if __name__ == "__main__":
    main()

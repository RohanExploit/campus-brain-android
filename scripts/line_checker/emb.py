import os
import re
import unicodedata
import numpy as np
import onnxruntime as ort

V = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "../../android-app/app/src/main/assets/minilm/"
)
voc = {l.rstrip("\n"): i for i, l in enumerate(open(V + "vocab.txt", encoding="utf-8"))}


def pieces(t):
    t = "".join(
        c for c in unicodedata.normalize("NFD", t.lower()) if unicodedata.category(c) != "Mn"
    )
    out = []
    for w in re.findall(r"\w+|[^\w\s]", t.replace("_", " _ ")):
        i = 0
        p = []
        while i < len(w):
            j = len(w)
            while j > i and (("##" if i else "") + w[i:j]) not in voc:
                j -= 1
            if j == i:
                p = ["[UNK]"]
                break
            p.append(("##" if i else "") + w[i:j])
            i = j
        out += p
    return out


o = ort.SessionOptions()
o.intra_op_num_threads = 4
S = ort.InferenceSession(V + "model.onnx", o)


def embed(texts, bs=32):
    order = sorted(range(len(texts)), key=lambda i: len(texts[i]))
    out = [None] * len(texts)
    for b in range(0, len(order), bs):
        ix = order[b : b + bs]
        e = [[voc["[CLS]"]] + [voc[x] for x in pieces(texts[i])[:254]] + [voc["[SEP]"]] for i in ix]
        m = max(map(len, e))
        ids = np.zeros((len(e), m), np.int64)
        mask = np.zeros_like(ids)
        for k, x in enumerate(e):
            ids[k, : len(x)] = x
            mask[k, : len(x)] = 1
        h = S.run(
            None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": np.zeros_like(ids)}
        )[0]
        for k, i in enumerate(ix):
            p = h[k, : len(e[k])].mean(0)
            out[i] = (p / np.linalg.norm(p)).astype(np.float32)
    return out


if __name__ == "__main__":
    import sqlite3

    c = sqlite3.connect("file:" + V + "../brain.db?mode=ro", uri=True)
    r = c.execute(
        "select content,vec from chunks join embeddings on id=chunk_id where id%40=1"
    ).fetchall()
    print(
        [
            round(float(a @ np.frombuffer(v, np.float32)), 4)
            for a, (t, v) in zip(embed([t for t, _ in r]), r)
        ]
    )

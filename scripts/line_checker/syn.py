import json
import random
import pickle
import sys
import numpy as np
from ce import ids
from emb import embed


def load():
    O = {}
    Q = []
    for f in range(1, 11):
        for l in open(f"syn/s{f}.jsonl", encoding="utf-8"):
            if not l.strip():
                continue
            r = json.loads(l)
            o = O.setdefault(r["org"], {})
            if r["type"] == "doc":
                o[r["title"]] = r["lines"]
            else:
                Q.append({**r, "f": f})
    return O, Q


def cands():
    """per question: list of (context text, label), hardest negatives by the search model first"""
    O, Q = load()
    E = {}
    for o, ds in O.items():
        L = [(t, i, f"{t}. {x}") for t, ls in ds.items() for i, x in enumerate(ls)]
        E[o] = (L, np.array(embed([x[2] for x in L])))
    qe = embed([q["q"] for q in Q])
    out = []
    for q, e in zip(Q, qe):
        L, M = E[q["org"]]
        order = np.argsort(-(M @ e))
        gold = (
            {(q.get("title"), i) for i in q.get("answer", [])} if q["kind"] == "answer" else set()
        )
        close = {(a, b) for a, b in q.get("close", [])}
        out.append(
            (
                q,
                [
                    (L[i][2], float((L[i][0], L[i][1]) in gold), (L[i][0], L[i][1]) in close)
                    for i in order
                ],
            )
        )
    return out


if __name__ == "__main__":
    C = cands()
    pickle.dump(C, open("syn.pkl", "wb"))
    orgs = []
    [orgs.append(c[0]["org"]) for c in C if c[0]["org"] not in orgs]
    val = {
        "Zenith Coaching Institute",
        "Ujasgrid Solar",
        "Hirwadi Village Cooperative Society",
        "Quillstack Software",
    }
    print("val", val)
    rnd = random.Random(int(sys.argv[1]) if len(sys.argv) > 1 else 4)

    def pairs(sel):
        P = []
        for q, c in C:
            if (q["org"] in val) != sel:
                continue
            pos = [x for x in c if x[1]]
            close = [x for x in c if x[2]]
            neg = [x for x in c[:12] if not x[1] and not x[2]]
            far = [x for x in c[12:] if not x[1] and not x[2]]
            for x in pos:
                P += [(q["q"], x[0], 1.0)] * 2
            for x in close:
                P.append((q["q"], x[0], 0.0))
            for x in rnd.sample(neg, min(5, len(neg))) + rnd.sample(far, 1):
                P.append((q["q"], x[0], 0.0))
        return P

    tr, va = pairs(False), pairs(True)
    print(len(tr), len(va))
    sq = pickle.load(open("ce.pkl", "rb"))

    def mk(P, n):
        X = [(ids(q, c), y) for q, c, y in P] * 2 + sq[-n:]
        rnd.shuffle(X)
        return X

    pickle.dump(mk(tr, 9000), open("ft_val.pkl", "wb"))
    pickle.dump(mk(tr + va, 9000), open("ft_all.pkl", "wb"))

import json
import random
import csv
import re
import pickle
from ce import sents, ids

rnd = random.Random(9)
hold = {a.split("\n")[0] for a in []}
# never train on the 40 articles whose questions calibrate the final threshold


def squad():
    d = json.load(open("squad-train.json"))["data"]
    r2 = random.Random(3)
    dd = d[:]
    r2.shuffle(dd)
    cal = {a["title"] for a in dd[:40]}
    P = []
    for a in d:
        if a["title"] in cal:
            continue
        t = a["title"].replace("_", " ")
        allp = [sents(p["context"]) for p in a["paragraphs"]]
        for pi, p in enumerate(a["paragraphs"]):
            ss = allp[pi]
            for q in p["qas"]:
                if rnd.random() > 0.36:
                    continue
                Q = q["question"].strip()

                def ctx(s):
                    return (t + ". " if rnd.random() < 0.6 else "") + s

                if q["is_impossible"]:
                    pl = q.get("plausible_answers") or []
                    near = [s for s in ss if any(x["text"] in s for x in pl)] or ss
                    P.append((Q, ctx(rnd.choice(near)), 0.0))
                    if len(ss) > 1:
                        P.append((Q, ctx(rnd.choice(ss)), 0.0))
                else:
                    ans = q["answers"][0]["text"]
                    st = q["answers"][0]["answer_start"]
                    pos = None
                    o = 0
                    for s in ss:
                        k = p["context"].find(s, o)
                        o = k + len(s)
                        if k <= st < o:
                            pos = s
                    if not pos:
                        continue
                    P.append((Q, ctx(pos), 1.0))
                    neg = [s for s in ss if ans not in s]
                    rnd.shuffle(neg)
                    for s in neg[:1]:
                        P.append((Q, ctx(s), 0.0))
                    o = rnd.choice(allp)
                    if o and rnd.random() < 0.5:
                        s = rnd.choice(o)
                        if ans not in s:
                            P.append((Q, ctx(s), 0.0))
    return P


def wtq():
    B = "wtq/WikiTableQuestions/"
    P = []
    for l in open(B + "data/training.tsv", encoding="utf-8").read().split("\n")[1:]:
        f = l.split("\t")
        if len(f) < 4 or "|" in f[3]:
            continue
        try:
            R = list(csv.reader(open(B + f[2], encoding="utf-8"), escapechar="\\"))
        except Exception:
            continue
        h, rows = R[0], R[1:]
        hit = [r for r in rows if f[3] in r]
        if len(hit) != 1 or len(rows) < 3:
            continue
        # leave out questions that need the whole table (most, first, after, how many ...)
        if re.search(
            r"\b(most|least|first|last|next|after|before|previous|total|difference|highest|lowest|longest|shortest|more|only|top|largest|smallest|how many|earliest|latest|same)\b",
            f[1],
        ):
            continue
        def ser(r):
            return "; ".join(f"{a.strip()}: {b.strip()}" for a, b in zip(h, r) if b.strip())[
                    :380
                ].replace("\n", " ")
        P.append((f[1], ser(hit[0]), 1.0))
        neg = [r for r in rows if r is not hit[0]]
        for r in rnd.sample(neg, min(2, len(neg))):
            P.append((f[1], ser(r), 0.0))
    return P


if __name__ == "__main__":
    a, b = squad(), wtq()
    print(len(a), len(b), b[:2])
    X = [(ids(q, c), y) for q, c, y in a + b + b]
    rnd.shuffle(X)
    pickle.dump(X, open("ce.pkl", "wb"))
    print(len(X), sum(y for _, y in X) / len(X))

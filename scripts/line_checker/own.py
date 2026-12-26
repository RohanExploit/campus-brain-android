"""Adds judged questions about the shipped documents to the training file.

own.json: [{"q": question, "want": [[alternatives]...], "line": the line that answers, "c": [{"t": line, "x": heading + line}...]}]
where c is what EvidenceReader.rank returned, and an empty want means the documents do not answer.
"""

import json
import pickle
import random
import re
import sys
from ce import ids

rnd = random.Random(5)
def nz(s):
    return re.sub(r"\W+", " ", s.lower()).strip()
P = []
for r in json.load(open(sys.argv[1], encoding="utf-8")):
    want = r["want"]
    line = nz(r.get("line") or "")
    pos = []
    part = []
    neg = []
    for x in r["c"]:
        t = nz(x["t"])
        hit = [any(nz(a) in t for a in g) for g in want]
        same = bool(line) and len(t) > 12 and (t in line or line in t)
        if want and (same or (all(hit) and max(len(nz(a)) for g in want for a in g) >= 4)):
            pos.append(x)
        elif want and any(hit):
            part.append(x)
        else:
            neg.append(x)
    if want and not pos and not part:
        continue
    P += [(r["q"], x["x"], 1.0) for x in pos[:3]] * 2
    if not pos:
        P += [(r["q"], x["x"], 1.0) for x in part[:2]]
    P += [(r["q"], x["x"], 0.0) for x in neg[:7] + rnd.sample(neg[7:], min(2, len(neg[7:])))]
X = [(ids(q, c), y) for q, c, y in P]
base = pickle.load(open("ft_val.pkl", "rb"))
rnd.shuffle(base)
Y = X * 2 + base[:20000]
rnd.shuffle(Y)
pickle.dump(Y, open("ft5.pkl", "wb"))
print(len(Y))

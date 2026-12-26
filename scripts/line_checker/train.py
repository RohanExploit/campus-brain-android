import pickle
import time
import torch
import random
import sys
from ce import batch, model

torch.set_num_threads(4)
torch.manual_seed(1)
rnd = random.Random(2)
inp, out, start, lr, maxs = (
    sys.argv[1],
    sys.argv[2],
    sys.argv[3],
    float(sys.argv[4]),
    float(sys.argv[5]),
)
X = pickle.load(open(inp, "rb"))
m = model()
if start != "-":
    m.load_state_dict(torch.load(start))
B = 48
ch = []
for k in range(0, len(X), B * 50):
    z = sorted(X[k : k + B * 50], key=lambda e: len(e[0][0]))
    bs = [z[i : i + B] for i in range(0, len(z), B)]
    rnd.shuffle(bs)
    ch += bs
opt = torch.optim.AdamW(
    [
        {
            "params": [p for n, p in m.named_parameters() if "classifier" in n or "pooler" in n],
            "lr": lr * 5,
        },
        {
            "params": [
                p for n, p in m.named_parameters() if not ("classifier" in n or "pooler" in n)
            ],
            "lr": lr,
        },
    ],
    weight_decay=0.01,
)
base = [g["lr"] for g in opt.param_groups]
m.train()
t0 = time.time()
L = 0
N = len(ch)
for s, b in enumerate(ch):
    el = time.time() - t0
    frac = max(s / N, el / maxs)
    if frac >= 1:
        break
    f = min(1, (s + 1) / 100) * (1 - frac)
    for g, l in zip(opt.param_groups, base):
        g["lr"] = l * f
    o = m(**batch([e[0] for e in b])).logits[:, 0]
    loss = torch.nn.functional.binary_cross_entropy_with_logits(o, torch.tensor([e[1] for e in b]))
    loss.backward()
    torch.nn.utils.clip_grad_norm_(m.parameters(), 1.0)
    opt.step()
    opt.zero_grad()
    L = 0.99 * L + 0.01 * loss.item() if s else loss.item()
    if s % 100 == 0:
        print(s, N, round(L, 3), int(el), flush=True)
torch.save(m.state_dict(), out)
print("saved", s, int(time.time() - t0))

import re
import sys
import numpy as np
import torch
import onnx
import os
from onnx import numpy_helper
from transformers import BertConfig, BertForSequenceClassification

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
V = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "../../android-app/app/src/main/assets/minilm/"
)
voc = {l.rstrip("\n"): i for i, l in enumerate(open(V + "vocab.txt", encoding="utf-8"))}
from emb import pieces


def model():
    c = BertConfig(
        vocab_size=30522,
        hidden_size=384,
        num_hidden_layers=6,
        num_attention_heads=12,
        intermediate_size=1536,
        num_labels=1,
        attention_probs_dropout_prob=0.1,
        hidden_dropout_prob=0.1,
    )
    m = BertForSequenceClassification(c)
    sd = m.state_dict()
    g = onnx.load(V + "model.onnx").graph
    init = {i.name: numpy_helper.to_array(i) for i in g.initializer}
    got = 0
    miss = []
    # linear weights are stored transposed under generated names: match them through the MatMul nodes
    names = {}
    for n in g.node:
        if n.op_type in ("MatMul", "Gemm"):
            for i in n.input:
                if i in init:
                    names[n.name] = i
    for k in sd:
        if k.startswith("classifier") or "pooler" in k or "position_ids" in k:
            continue
        cand = [x for x in init if x.endswith(k.replace("bert.", ""))]
        if cand:
            a = init[cand[0]]
        else:
            path = (
                "/"
                + k.replace("bert.", "")
                .replace(".weight", "")
                .replace("layer.", "layer.")
                .replace(".", "/")
                + "/MatMul"
            )
            hit = [
                v
                for n, v in names.items()
                if re.sub(r"[^a-z0-9]", "", n.lower()).endswith(
                    re.sub(r"[^a-z0-9]", "", path.lower())
                )
            ]
            if not hit:
                miss.append(k)
                continue
            a = init[hit[0]].T
        assert tuple(a.shape) == tuple(sd[k].shape), (k, a.shape, sd[k].shape)
        sd[k] = torch.tensor(np.array(a))
        got += 1
    print("loaded", got, "missing", miss[:5], len(miss))
    m.load_state_dict(sd)
    return m


def ids(q, c, mx=128):
    a = [voc[x] for x in pieces(q)][:40]
    b = [voc[x] for x in pieces(c)][: mx - 3 - len(a)]
    return [101] + a + [102] + b + [102], [0] * (len(a) + 2) + [1] * (len(b) + 1)


def batch(ps):
    m = max(len(p[0]) for p in ps)
    I = torch.zeros(len(ps), m, dtype=torch.long)
    T = I.clone()
    A = I.clone()
    for k, (i, t) in enumerate(ps):
        I[k, : len(i)] = torch.tensor(i)
        T[k, : len(t)] = torch.tensor(t)
        A[k, : len(i)] = 1
    return dict(input_ids=I, token_type_ids=T, attention_mask=A)


def sents(t):
    return [s.strip() for s in re.split(r"(?<=[.!?])\s+|\n", t) if len(s.strip()) >= 12]

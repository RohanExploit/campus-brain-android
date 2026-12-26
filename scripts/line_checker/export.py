"""export.py ck.pt out.onnx : weights stored as int8 per row, computed in float, so every phone gets the same number"""

import sys
import torch
import onnx
import numpy as np
from onnx import numpy_helper, helper
from ce import batch, ids, model

m = model()
m.load_state_dict(torch.load(sys.argv[1]))
m.eval()


class W(torch.nn.Module):
    def __init__(s, m):
        super().__init__()
        s.m = m

    def forward(s, input_ids, attention_mask, token_type_ids):
        return s.m(
            input_ids=input_ids, attention_mask=attention_mask, token_type_ids=token_type_ids
        ).logits


b = batch(
    [
        ids("how long is probation", "x. The probation period is 6 months."),
        ids("fee?", "Rs. 200 for all students"),
    ]
)
tmp = "/tmp/raw.onnx"
torch.onnx.export(
    W(m),
    (b["input_ids"], b["attention_mask"], b["token_type_ids"]),
    tmp,
    input_names=["input_ids", "attention_mask", "token_type_ids"],
    output_names=["score"],
    dynamic_axes={k: {0: "b", 1: "n"} for k in ("input_ids", "attention_mask", "token_type_ids")},
    opset_version=17,
    dynamo=False,
)
g = onnx.load(tmp)
G = g.graph
keep = []
new = []
for t in list(G.initializer):
    a = numpy_helper.to_array(t)
    if a.dtype == np.float32 and a.ndim == 2 and a.size > 10000:
        ax = (
            0 if a.shape[0] >= 1000 or a.shape[0] > a.shape[1] else 1
        )  # one scale per token, or per output
        sc = np.maximum(np.abs(a).max(axis=1 - ax), 1e-8) / 127
        q = np.clip(np.round(a / (sc[:, None] if ax == 0 else sc[None, :])), -127, 127).astype(
            np.int8
        )
        keep += [
            numpy_helper.from_array(q, t.name + "_q"),
            numpy_helper.from_array(sc.astype(np.float32), t.name + "_s"),
            numpy_helper.from_array(np.zeros(sc.shape, np.int8), t.name + "_z"),
        ]
        new.append(
            helper.make_node(
                "DequantizeLinear", [t.name + "_q", t.name + "_s", t.name + "_z"], [t.name], axis=ax
            )
        )
    else:
        keep.append(t)
del G.initializer[:]
G.initializer.extend(keep)
nodes = new + list(G.node)
del G.node[:]
G.node.extend(nodes)
g.ir_version = 9
onnx.checker.check_model(g)
onnx.save(g, sys.argv[2])
import onnxruntime as ort
import os

f = {k: b[k].numpy() for k in ("input_ids", "attention_mask", "token_type_ids")}
print(
    os.path.getsize(sys.argv[2]) / 1e6,
    "MB",
    m(**b).logits.detach().numpy().ravel(),
    ort.InferenceSession(sys.argv[2]).run(None, f)[0].ravel(),
)

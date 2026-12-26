"""Untrained stand-in for B's small per-frame model, for speed tests only.

docs/plan.md T5: speed depends on the architecture and input size, not on the
weights, so an untrained network of the right shape is enough until B's file
arrives. This one follows the YOLOv8n layout (stride-2 conv stem, C2f-style
blocks with 16-32-64-128-256 channels, SiLU, a 1x1 head per stride 8/16/32
with 4 box + 2 class outputs) at a configurable square input, NCHW float32
RGB in [0, 1], as the model card example (docs/plan.md, model_card.json).

The file goes to $ISABET_DATA/models/standin/ (never the repo). Prints the
multiply-accumulate count so results can be compared with B's real model.

    uv run --project app python tools/make_standin_model.py --size 160
"""

from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

CLASSES = 2  # bottle, tip


class Builder:
    def __init__(self, seed: int) -> None:
        self.rng = np.random.default_rng(seed)
        self.nodes: list[onnx.NodeProto] = []
        self.inits: list[onnx.TensorProto] = []
        self.macs = 0
        self.n = 0

    def name(self, kind: str) -> str:
        self.n += 1
        return f"{kind}{self.n}"

    def conv(
        self, x: str, cin: int, cout: int, k: int, s: int, hw: int, act: bool = True
    ) -> tuple[str, int]:
        """Conv (+ folded BN bias) + SiLU; returns (output, output size)."""
        w = self.rng.normal(0, (2.0 / (cin * k * k)) ** 0.5, (cout, cin, k, k)).astype(
            np.float32
        )
        b = np.zeros(cout, np.float32)
        wn, bn, y = self.name("w"), self.name("b"), self.name("conv")
        self.inits += [numpy_helper.from_array(w, wn), numpy_helper.from_array(b, bn)]
        p = k // 2
        self.nodes.append(
            helper.make_node(
                "Conv",
                [x, wn, bn],
                [y],
                kernel_shape=[k, k],
                strides=[s, s],
                pads=[p, p, p, p],
            )
        )
        out = (hw + 2 * p - k) // s + 1
        self.macs += cout * cin * k * k * out * out
        if not act:
            return y, out
        sig, z = self.name("sig"), self.name("silu")
        self.nodes += [
            helper.make_node("Sigmoid", [y], [sig]),
            helper.make_node("Mul", [y, sig], [z]),
        ]
        return z, out

    def c2f(self, x: str, c: int, hw: int, n: int) -> str:
        """C2f: 1x1 split in two halves, n bottlenecks on the second, concat all, 1x1."""
        y, _ = self.conv(x, c, c, 1, 1, hw)
        a, b = self.name("split_a"), self.name("split_b")
        self.nodes.append(helper.make_node("Split", [y, self.split(c)], [a, b], axis=1))
        parts, cur, h = [a, b], b, c // 2
        for _ in range(n):
            t, _ = self.conv(cur, h, h, 3, 1, hw)
            t, _ = self.conv(t, h, h, 3, 1, hw)
            s = self.name("add")
            self.nodes.append(helper.make_node("Add", [cur, t], [s]))
            parts.append(s)
            cur = s
        cat = self.name("cat")
        self.nodes.append(helper.make_node("Concat", parts, [cat], axis=1))
        out, _ = self.conv(cat, h * len(parts), c, 1, 1, hw)
        return out

    def split(self, c: int) -> str:
        n = self.name("split")
        self.inits.append(
            numpy_helper.from_array(np.array([c // 2, c // 2], np.int64), n)
        )
        return n


def build(size: int, seed: int) -> tuple[onnx.ModelProto, int]:
    g = Builder(seed)
    x, hw = g.conv("images", 3, 16, 3, 2, size)  # /2
    x, hw = g.conv(x, 16, 32, 3, 2, hw)  # /4
    x = g.c2f(x, 32, hw, 1)
    x, hw = g.conv(x, 32, 64, 3, 2, hw)  # /8
    p3 = g.c2f(x, 64, hw, 2)
    x, hw4 = g.conv(p3, 64, 128, 3, 2, hw)  # /16
    p4 = g.c2f(x, 128, hw4, 2)
    x, hw5 = g.conv(p4, 128, 256, 3, 2, hw4)  # /32
    p5 = g.c2f(x, 256, hw5, 1)
    heads = []
    for p, c, s in ((p3, 64, hw), (p4, 128, hw4), (p5, 256, hw5)):
        h, _ = g.conv(p, c, 64, 3, 1, s)
        h, _ = g.conv(h, 64, 4 + CLASSES, 1, 1, s, act=False)
        r, shape = g.name("flat"), g.name("shape")
        g.inits.append(
            numpy_helper.from_array(np.array([1, 4 + CLASSES, -1], np.int64), shape)
        )
        g.nodes.append(helper.make_node("Reshape", [h, shape], [r]))
        heads.append(r)
    g.nodes.append(helper.make_node("Concat", heads, ["output"], axis=2))
    anchors = hw * hw + hw4 * hw4 + hw5 * hw5
    graph = helper.make_graph(
        g.nodes,
        f"standin_yolo_n_{size}",
        [
            helper.make_tensor_value_info(
                "images", TensorProto.FLOAT, [1, 3, size, size]
            )
        ],
        [
            helper.make_tensor_value_info(
                "output", TensorProto.FLOAT, [1, 4 + CLASSES, anchors]
            )
        ],
        g.inits,
    )
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    model.ir_version = 8
    onnx.checker.check_model(model)
    return model, g.macs


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--size", type=int, default=160, help="square input size (px)")
    ap.add_argument("--seed", type=int, default=0)
    default_dir = (
        Path(os.environ.get("ISABET_DATA", "/srv/isabet-data")) / "models" / "standin"
    )
    ap.add_argument("--out-dir", type=Path, default=default_dir)
    a = ap.parse_args()
    model, macs = build(a.size, a.seed)
    a.out_dir.mkdir(parents=True, exist_ok=True)
    out = a.out_dir / f"standin_yolo_n_{a.size}.onnx"
    onnx.save(model, out)
    digest = hashlib.sha256(out.read_bytes()).hexdigest()
    print(
        f"{out}  {out.stat().st_size / 1e6:.2f} MB  {macs / 1e6:.0f} MMAC  sha256 {digest}"
    )


if __name__ == "__main__":
    main()

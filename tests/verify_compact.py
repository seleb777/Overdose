"""Check the pinned HTDemucs export against the model produced by CompactModel.write.

Usage: python tests/verify_compact.py original.onnx compact.onnx
Requires numpy, onnx and onnxruntime. Neither file is included in the repository.
"""
import hashlib
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort


def check_graph(source, compact):
    # Independently reproduce the byte-level Android transform using GraphProto.
    model = onnx.load(source)
    nodes = model.graph.node
    assert nodes[3782].name == "/real_istft/Slice"
    assert nodes[24884].name == "/real_istft/Div"
    denominator = np.zeros(351232, dtype=np.float64)
    for frame in range(340):
        node = nodes[3797 + 62 * frame]
        squared_window = onnx.numpy_helper.to_array(node.attribute[0].t)
        pos = frame * 1024
        denominator[pos:pos + 4096] += squared_window
    data = denominator[2048:-2048].clip(min=1e-11).astype(np.float32)
    constant = onnx.helper.make_node(
        "Constant", [], [nodes[24883].output[0]], value=onnx.numpy_helper.from_array(data)
    )
    del nodes[3783:24884]
    nodes.insert(3783, constant)
    onnx.checker.check_model(model)
    with compact.open("rb") as stream:
        assert hashlib.file_digest(stream, "sha256").digest() == hashlib.sha256(model.SerializeToString()).digest()


def infer(path, inputs, pattern):
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    opts.enable_mem_pattern = pattern
    opts.add_session_config_entry("session.intra_op.allow_spinning", "0")
    session = ort.InferenceSession(str(path), opts, providers=["CPUExecutionProvider"])
    return [session.run(["stems"], {"mix": mix})[0] for mix in inputs]


if __name__ == "__main__":
    original, derived = map(Path, sys.argv[1:])
    check_graph(original, derived)
    t = np.arange(343980) / 44100
    tone = np.stack([np.sin(440 * np.pi * t), np.sin(660 * np.pi * t)])
    noise = np.random.default_rng(42).standard_normal(tone.shape)
    inputs = [(x[None] * 0.1).astype(np.float32) for x in (tone, noise)]
    baseline = infer(original, inputs, True)
    optimized = infer(derived, inputs, False)
    for ref, actual in zip(baseline, optimized):
        assert actual.shape == (1, 4, 2, 343980) and np.isfinite(actual).all()
        print("Maximum absolute error:", np.max(np.abs(actual - ref)))
        np.testing.assert_allclose(actual, ref, rtol=1e-5, atol=1e-6)

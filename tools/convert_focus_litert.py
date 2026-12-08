"""MDX-Net Inst HQ 4 (ONNX, NCHW) -> LiteRT/TFLite FP16 for the phone GPU / MediaTek NPU.

A direct translation of this model's op set (Conv, ConvTranspose, BatchNormalization, Relu, MatMul, Add, Mul,
Transpose) with every activation kept in NHWC, as LiteRT's GPU wants. The model keeps the app's NCHW input and
output [1, 4, 2560, 256]: one transpose at each end. onnx2tf fails on this graph (MatMul layout inference).

    python convert_hq4.py hq4_sim.onnx out.tflite
"""
import sys
import numpy as np
import onnx
from onnx import numpy_helper
import tensorflow as tf

src, dst = sys.argv[1], sys.argv[2]
m = onnx.load(src)
init = {i.name: numpy_helper.to_array(i).astype(np.float32) for i in m.graph.initializer}
nodes = list(m.graph.node)
IN = m.graph.input[0].name
OUT = m.graph.output[0].name


def attrs(n):
    return {a.name: onnx.helper.get_attribute_value(a) for a in n.attribute}


@tf.function(input_signature=[tf.TensorSpec([1, 4, 2560, 256], tf.float32, name="input")])
def model(x):
    t = {IN: tf.transpose(x, [0, 2, 3, 1])}  # NCHW -> NHWC
    for n in nodes:
        a = attrs(n)
        op = n.op_type
        if op == "Conv":
            w = init[n.input[1]]  # OIHW
            assert a.get("group", 1) == 1 and list(a.get("dilations", [1, 1])) == [1, 1]
            k = w.shape[2:]
            s = list(a.get("strides", [1, 1]))
            pads = list(a.get("pads", [0, 0, 0, 0]))
            if pads == [0, 0, 0, 0]:
                padding = "VALID"
            elif k[0] == 3 and pads == [1, 1, 1, 1] and s == [1, 1]:
                padding = "SAME"
            else:
                raise ValueError(f"pads {pads} kernel {k} strides {s}")
            y = tf.nn.conv2d(t[n.input[0]], np.transpose(w, (2, 3, 1, 0)), strides=[1] + s + [1], padding=padding)
            if len(n.input) > 2:
                y = y + init[n.input[2]]
        elif op == "ConvTranspose":
            w = init[n.input[1]]  # (Cin, Cout, kh, kw)
            assert list(a.get("pads", [0, 0, 0, 0])) == [0, 0, 0, 0] and list(a["strides"]) == list(w.shape[2:])
            xi = t[n.input[0]]
            sh = xi.shape
            s = list(a["strides"])
            out_shape = [sh[0], sh[1] * s[0], sh[2] * s[1], w.shape[1]]
            y = tf.nn.conv2d_transpose(xi, np.transpose(w, (2, 3, 1, 0)), out_shape, strides=[1] + s + [1], padding="VALID")
            if len(n.input) > 2:
                y = y + init[n.input[2]]
        elif op == "BatchNormalization":
            sc, b, mean, var = (init[i] for i in n.input[1:5])
            k = sc / np.sqrt(var + a.get("epsilon", 1e-5))
            y = t[n.input[0]] * k + (b - mean * k)
        elif op == "Relu":
            y = tf.nn.relu(t[n.input[0]])
        elif op == "MatMul":
            # NCHW x[..., W] @ M[W, K] contracts W, which is axis 2 in NHWC: move it last, multiply, move it back.
            # As a 1x1 CONV_2D over [N, H, C, W] (W as channels): LiteRT's GPU runs CONV_2D on OpenGL too, where
            # FULLY_CONNECTED on a 4D tensor falls back to the CPU (Pixel phones have no OpenCL).
            w = init[n.input[1]]
            xi = tf.transpose(t[n.input[0]], [0, 1, 3, 2])  # N H C W
            y = tf.nn.conv2d(xi, w[None, None, :, :], strides=[1, 1, 1, 1], padding="VALID")  # N H C K
            y = tf.transpose(y, [0, 1, 3, 2])  # N H K C
        elif op in ("Add", "Mul"):
            p, q = (t[i] if i in t else init[i] for i in n.input)
            y = p + q if op == "Add" else p * q
        elif op == "Transpose":
            perm = list(a["perm"])
            assert perm == [0, 1, 3, 2], perm  # swaps H and W in NCHW = axes 1 and 2 in NHWC
            y = tf.transpose(t[n.input[0]], [0, 2, 1, 3])
        else:
            raise ValueError(op)
        t[n.output[0]] = y
    return {"output": tf.transpose(t[OUT], [0, 3, 1, 2])}  # NHWC -> NCHW


conv = tf.lite.TFLiteConverter.from_concrete_functions([model.get_concrete_function()], model)
conv.optimizations = [tf.lite.Optimize.DEFAULT]
conv.target_spec.supported_types = [tf.float16]
open(dst, "wb").write(conv.convert())
print("written", dst)

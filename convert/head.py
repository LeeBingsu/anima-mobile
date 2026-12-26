"""픽셀 디코더(head.onnx)를 NPU용 모양으로 다시 짠다. head.py <head.onnx> <headn.onnx>
입력 feat [1,64,64,2048], lat [1,64,64,64] → px [1,128,128,192], 모두 fp16. 배치는 runner/engine.cpp의 headNpu와 맞춘다.
"""
import sys
import numpy as np, onnx
from onnx import TensorProto as T, helper as oh, numpy_helper as nh
from graph import Builder


def build(src):
    m = onnx.load(src); W = {i.name: nh.to_array(i) for i in m.graph.initializer}; g = Builder()
    # 행렬에는 이름이 없어 순서로 찾는다
    mats = [n.input[1] for n in m.graph.node if n.op_type == "MatMul"]
    names = ["proj", "lat_embed", "blocks.0.fc1", "blocks.0.fc2", "blocks.1.fc1", "blocks.1.fc2", "up_proj", "up_blocks.0.fc1", "up_blocks.0.fc2", "out"]
    assert len(mats) == len(names)
    M = dict(zip(names, mats))
    fc = lambda n, x: g.op("Add", [g.op("MatMul", [x, g.const(W[M[n]])]), g.const(W[n + ".bias"])])
    ln = lambda n, x: g.op("LayerNormalization", [x, g.const(W[n + ".weight"]), g.const(W[n + ".bias"])], axis=-1, epsilon=1e-6)

    def block(n, x):  # x는 NCHW
        y = g.op("Conv", [x, g.const(W[n + ".dw.weight"]), g.const(W[n + ".dw.bias"])], group=len(W[n + ".dw.bias"]), kernel_shape=[3, 3], pads=[1, 1, 1, 1])
        y = fc(n + ".fc2", g.op("Gelu", [fc(n + ".fc1", ln(n + ".norm", g.op("Transpose", [y], perm=[0, 2, 3, 1])))]))
        return g.op("Add", [x, g.op("Transpose", [g.op("Mul", [y, g.const(W[n + ".gamma"])])], perm=[0, 3, 1, 2])])

    f = g.op("Cast", [g.inp("feat", T.FLOAT16, [1, 64, 64, 2048])], to=T.FLOAT); l = g.op("Cast", [g.inp("lat", T.FLOAT16, [1, 64, 64, 64])], to=T.FLOAT)
    x = g.op("Transpose", [g.op("Add", [fc("proj", f), fc("lat_embed", l)])], perm=[0, 3, 1, 2])
    x = block("blocks.1", block("blocks.0", x))
    x = fc("up_proj", ln("up_norm", g.op("Transpose", [x], perm=[0, 2, 3, 1])))
    x = g.op("DepthToSpace", [g.op("Transpose", [x], perm=[0, 3, 1, 2])], blocksize=2, mode="CRD")
    x = fc("out", ln("norm_out", g.op("Transpose", [block("up_blocks.0", x)], perm=[0, 2, 3, 1])))
    g.out(x, "px", [1, 128, 128, 192])
    return oh.make_model(oh.make_graph(g.nodes, "head", g.inputs, g.outputs, g.init), opset_imports=[oh.make_opsetid("", 23)], ir_version=10)


if __name__ == "__main__":
    onnx.save(build(sys.argv[1]), sys.argv[2])

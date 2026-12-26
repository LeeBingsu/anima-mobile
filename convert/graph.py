"""Anima 2B의 DiT 블록 묶음을 NPU용 ONNX로 조립한다. 입출력의 이름과 모양은 runner/core.h의 worker와 맞춘다.

속도와 메모리를 위한 모양은 PORTING.md '속도와 메모리를 가른 모양'을 따른다:
토큰을 토막 내 블록 끝까지 처리 · 어텐션은 헤드마다 따로, 네 개 앞 헤드에 묶어 차례로 · Linear와 LoRA는 QDQ(int8 가중치, uint16 값) · 나머지는 fp16.
"""
import numpy as np
import onnx
from onnx import TensorProto as T, helper as oh, numpy_helper as nh

D, HEADS, HD, CTX, NCTX, FF, NR = 2048, 16, 128, 1024, 512, 8192, 1024
# runner/core.h의 모듈 순서 0~9
MODS = ["self_attn.q_proj", "self_attn.k_proj", "self_attn.v_proj", "self_attn.output_proj",
        "cross_attn.q_proj", "cross_attn.k_proj", "cross_attn.v_proj", "cross_attn.output_proj", "mlp.layer1", "mlp.layer2"]
IN = [D, D, D, D, D, CTX, CTX, D, D, FF]
OU = [D, D, D, D, D, D, D, D, FF, D]
RANK = [128] * 5 + [64, 64] + [128] * 3
CHUNKS = {1024: 2, 4096: 8}


def ref_blocks(n):
    """참조 그림을 읽는 블록: 512²는 0~20, 1024²는 14~20"""
    return range(0, 21) if n == 1024 else range(14, 21)


def qparams(lo, hi):
    lo, hi = min(float(lo), 0.0), max(float(hi), 1e-6)
    s = (hi - lo) / 65535
    return np.float32(s), np.uint16(np.clip(round(-lo / s), 0, 65535))


def quant_weight(w):
    """PyTorch의 [out, in] → MatMul용 [in, out] int8과 출력 채널별 배율"""
    s = np.maximum(np.abs(w).max(1), 1e-8) / 127
    return np.clip(np.rint(w / s[:, None]), -127, 127).astype(np.int8).T, s.astype(np.float32)


class Builder:
    def __init__(self):
        self.nodes, self.init, self.inputs, self.outputs, self.known, self.k = [], [], [], [], {}, 0

    def op(self, kind, ins, n=1, **a):
        self.k += 1
        outs = [f"{kind}_{self.k}" + (f"_{i}" if n > 1 else "") for i in range(n)]
        self.nodes.append(oh.make_node(kind, ins, outs, name=f"{kind}_{self.k}", **a))
        return outs[0] if n == 1 else outs

    def const(self, v, dtype=None):
        v = np.array(v, dtype) if dtype else np.asarray(v)
        key = (v.dtype.str, v.shape, v.tobytes()) if v.size < 64 else None
        if key in self.known:
            return self.known[key]
        self.k += 1
        name = f"c{self.k}"
        self.init.append(nh.from_array(np.ascontiguousarray(v), name))
        if key:
            self.known[key] = name
        return name

    def inp(self, name, ty, shape):
        self.inputs.append(oh.make_tensor_value_info(name, ty, shape))
        return name

    def out(self, src, name, shape):
        self.nodes.append(oh.make_node("Cast", [src], [name], name=f"cast_{name}", to=T.FLOAT16))
        self.outputs.append(oh.make_tensor_value_info(name, T.FLOAT16, shape))

    def f(self, v):
        return self.const(v, np.float32)

    def reshape(self, x, *s):
        return self.op("Reshape", [x, self.const(s, np.int64)])

    def split(self, x, n, axis):
        return self.op("Split", [x], n, axis=axis, num_outputs=n) if n > 1 else [x]

    def qdq(self, x, rng):
        s, z = qparams(*rng)
        s, z = self.const(s), self.const(z)
        return self.op("DequantizeLinear", [self.op("QuantizeLinear", [x, s, z]), s, z])

    def int8(self, x, scale=1 / 127):
        return self.op("DequantizeLinear", [x, self.f(scale), self.const(0, np.int8)])


class Linear:
    """Linear 하나 + LoRA 가지. 토막마다 같은 가중치와 배율을 쓴다"""

    def __init__(self, g, b, i, w, rng, lq):
        self.g, self.rng = g, rng
        q, s = quant_weight(w)
        self.w = g.op("DequantizeLinear", [g.const(q), g.const(s), g.const(np.zeros(len(s), np.int8))], axis=1)
        self.A = g.int8(g.inp(f"A{b}_{i}", T.INT8, [IN[i], RANK[i]]))
        self.B = g.int8(g.inp(f"B{b}_{i}", T.INT8, [RANK[i], OU[i]]))
        G = g.inp(f"G{b}_{i}", T.UINT16, [1, 1, RANK[i]])
        self.G = g.op("DequantizeLinear", [G, g.f(lq), g.const(0, np.uint16)])

    def __call__(self, x):
        g, r = self.g, self.rng
        y = g.qdq(g.op("MatMul", [x, self.w]), r["base"])
        a = g.qdq(g.op("MatMul", [x, self.A]), r["a"])
        a = g.qdq(g.op("Mul", [a, self.G]), r["g"])
        a = g.qdq(g.op("MatMul", [a, self.B]), r["b"])
        return g.qdq(g.op("Add", [y, a]), r["out"])


def attention(g, q, K, V, bias):
    """q [1,n,16,128], K 헤드마다 [1,128,m], V 헤드마다 [1,m,128] → [1,n,2048]"""
    n, out = q[1], []
    for h, x in enumerate(g.split(q[0], HEADS, 2)):
        x = g.op("Mul", [g.reshape(x, 1, n, HD), g.f(HD ** -0.5)])
        if h >= 4:  # 점수표가 한꺼번에 살아 있지 않게 순서를 강제한다
            x = g.op("Add", [x, g.op("Mul", [out[h - 4], g.f(1e-6)])])
        s = g.op("MatMul", [x, K[h]])
        if bias:
            s = g.op("Add", [s, bias])
        out.append(g.op("MatMul", [g.op("Softmax", [s], axis=-1), V[h]]))
    return g.op("Concat", out, axis=-1)


def block(g, h, b, n, W, R, lq, shared):
    """h [1,n,2048](8로 나눈 은닉값). W(이름) → 가중치 배열, R[b][i] = 범위"""
    C = CHUNKS[n]
    nc = n // C
    p = f"blocks.{b}."
    lin = [Linear(g, b, i, W(p + m + ".weight"), R[f"{b}.{i}"], float(lq[b, i])) for i, m in enumerate(MODS)]
    m = g.split(g.inp(f"M{b}", T.FLOAT, [1, 9, D]), 9, 1)
    one = g.f(1.0)
    scale = [g.op("Add", [m[k * 3 + 1], one]) for k in range(3)]
    ones = g.const(np.ones(D, np.float32))

    def norm(x, k):  # LayerNorm(원래 eps 1e-6). 값이 1/8이라 eps는 1/64이어야 하지만 fp16에서 0이 되지 않게 둔다
        x = g.op("LayerNormalization", [x, ones], axis=-1, epsilon=1e-7)
        return g.qdq(g.op("Add", [g.op("Mul", [x, scale[k]]), m[k * 3]]), R[f"{b}.{(0, 4, 8)[k]}"]["in"])

    def rms(x, name, c):
        return g.op("RMSNormalization", [g.reshape(x, 1, c, HEADS, HD), g.const(W(p + name + ".weight").astype(np.float32))], axis=-1, epsilon=1e-6)

    def rot(x, rc, rs):
        x, y = g.split(x, 2, 3)
        return g.op("Concat", [g.op("Sub", [g.op("Mul", [x, rc]), g.op("Mul", [y, rs])]), g.op("Add", [g.op("Mul", [x, rs]), g.op("Mul", [y, rc])])], axis=3)

    def heads(x, c, kt):  # [1,c,16,128] → 헤드마다 [1,128,c] 또는 [1,c,128]
        o = [g.reshape(t, 1, c, HD) for t in g.split(x, HEADS, 2)]
        return [g.op("Transpose", [t], perm=[0, 2, 1]) for t in o] if kt else o

    xs = g.split(h, C, 1)
    xn = [norm(x, 0) for x in xs]
    # 자기어텐션의 K·V는 모든 토큰에서 먼저 만든다
    rc, rs = shared["rc"], shared["rs"]
    kn = [rms(lin[1](x), "self_attn.k_norm", nc) for x in xn]
    vv = [lin[2](x) for x in xn]
    if n == 1024 and b in ref_blocks(n):  # 참조 그림을 읽을 때 꺼낸다. 돌리기 전의 K
        g.out(g.reshape(g.op("Concat", kn, axis=1), 1, n, D), f"k{b}", [1, n, D])
        g.out(g.op("Concat", vv, axis=1), f"v{b}", [1, n, D])
    kr = [rot(k, rc[c], rs[c]) for c, k in enumerate(kn)]
    parts = [heads(k, nc, True) for k in kr]
    K = [g.op("Concat", [q[i] for q in parts], axis=2) for i in range(HEADS)]
    parts = [g.split(v, HEADS, 2) for v in vv]
    V = [g.op("Concat", [q[i] for q in parts], axis=1) for i in range(HEADS)]
    bias = None
    if b in ref_blocks(n):
        rk = g.op("Mul", [g.int8(g.inp(f"rk{b}", T.INT8, [1, D, NR])), g.inp(f"rks{b}", T.FLOAT, [1, D, 1])])
        rv = g.op("Mul", [g.int8(g.inp(f"rv{b}", T.INT8, [1, NR, D])), g.inp(f"rvs{b}", T.FLOAT, [1, 1, D])])
        K = [g.op("Concat", [a, z], axis=2) for a, z in zip(K, g.split(rk, HEADS, 1))]
        V = [g.op("Concat", [a, z], axis=1) for a, z in zip(V, g.split(rv, HEADS, 2))]
        bias = shared["bias"]
    # 교차어텐션의 K·V는 토막과 무관하게 한 번
    r = R[f"{b}.5"]["in"], R[f"{b}.6"]["in"]
    ck = heads(rms(lin[5](g.qdq(shared["ctx"], r[0])), "cross_attn.k_norm", NCTX), NCTX, True)
    cv = g.split(lin[6](g.qdq(shared["ctx_v"], r[1])), HEADS, 2)

    out = []
    for c, x in enumerate(xs):
        q = rot(rms(lin[0](xn[c]), "self_attn.q_norm", nc), rc[c], rs[c])
        a = lin[3](g.qdq(attention(g, (q, nc), K, V, bias), R[f"{b}.3"]["in"]))
        x = g.op("Add", [x, g.op("Mul", [a, m[2]])])
        q = rms(lin[4](norm(x, 1)), "cross_attn.q_norm", nc)
        a = lin[7](g.qdq(attention(g, (q, nc), ck, cv, None), R[f"{b}.7"]["in"]))
        x = g.op("Add", [x, g.op("Mul", [a, m[5]])])
        a = lin[9](g.qdq(g.op("Gelu", [lin[8](norm(x, 2))]), R[f"{b}.9"]["in"]))
        out.append(g.op("Add", [x, g.op("Mul", [a, m[8]])]))
    return g.op("Concat", out, axis=1)


def build(blocks, gi, n, W, R, lq):
    """blocks = 블록 번호들, gi = 묶음 번호(입력 h{gi}, 출력 h{gi+1}), n = 토큰 수, lq [28,10] = 이 크기의 LoRA 배율표"""
    g = Builder()
    C = CHUNKS[n]
    h = g.op("Cast", [g.inp(f"h{gi}", T.FLOAT16, [1, n, D])], to=T.FLOAT)
    sh = {k: g.inp(k, T.FLOAT, [1, NCTX, CTX]) for k in ("ctx", "ctx_v")}
    for k in ("rc", "rs"):
        sh[k] = g.split(g.reshape(g.inp(k, T.FLOAT, [1, n, 64]), 1, n, 1, 64), C, 1)
    if any(b in ref_blocks(n) for b in blocks):
        sh["bias"] = g.op("Concat", [g.const(np.zeros((1, 1, n), np.float32)), g.inp(f"rb{gi}", T.FLOAT, [1, 1, NR])], axis=2)
    for b in blocks:
        h = block(g, h, b, n, W, R, lq, sh)
    g.out(h, f"h{gi + 1}", [1, n, D])
    m = oh.make_model(oh.make_graph(g.nodes, f"u{gi}_{n}", g.inputs, g.outputs, g.init), opset_imports=[oh.make_opsetid("", 23)], ir_version=10)
    return m

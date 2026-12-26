"""체크포인트 + 값의 범위(ranges.json) → 앱이 쓰는 판 폴더.

export.py onnx    : u{0..3}_{512,1024}.onnx를 만든다(하나에 약 450MB)
export.py compile : 묶음마다 두 크기를 함께 컴파일해 u*_1024_qnn.bin과 껍데기를 만든다
export.py merge   : 껍데기를 둘씩 이어 p0·p1_{512,1024}.onnx를 만든다
"""
import argparse, json, os, subprocess, sys
import numpy as np, onnx
import graph as G

TOK = {512: 1024, 1024: 4096}


def widen(r, k):
    return [r[0] * k, r[1] * k]


def ranges(path, z):
    """본체 15%, LoRA 가지는 재 보지 못한 LoRA를 위해 두 배로 넉넉하게. uint16이라 넓혀도 오차가 거의 늘지 않는다"""
    raw, R = json.load(open(path)), {}
    for b in range(28):
        for i in range(10):
            r, o = raw[f"{z}.{b}.{i}"], raw.get(f"{1 - z}.{b}.{i}", {})
            q = {k: widen(r[k], 1.15) for k in ("in", "base")}
            for k in ("a", "g", "b"):  # LoRA는 두 크기에서 본 것을 합친다
                c = [x[k] for x in (r, o) if k in x]
                if not c: raise SystemExit(f"블록 {b} 모듈 {i}: LoRA가 든 그림을 재지 않았습니다")
                q[k] = widen([min(x[0] for x in c), max(x[1] for x in c)], 2.0)
            u = widen(r["out"], 1.3)
            q["out"] = [min(u[0], q["base"][0]), max(u[1], q["base"][1])]
            R[f"{b}.{i}"] = q
    return R


def merge(a, b, out):
    """묶음 a의 출력 h를 묶음 b의 입력에 잇는다. EPContext 노드 이름은 그대로 두어야 한다(그 이름으로 그래프를 찾는다)"""
    a, b = onnx.load(a), onnx.load(b)
    link = {o.name for o in a.graph.output} & {i.name for i in b.graph.input}
    assert len(link) == 1, link
    have = {i.name for i in a.graph.input}
    names = [n.name for m in (a, b) for n in m.graph.node]
    assert len(set(names)) == len(names) == 2, names
    a.graph.node.extend(b.graph.node)
    a.graph.input.extend(i for i in b.graph.input if i.name not in link | have)
    keep = [o for o in a.graph.output if o.name not in link]
    mid = [o for o in a.graph.output if o.name in link]
    del a.graph.output[:]
    a.graph.output.extend(keep + list(b.graph.output)); a.graph.value_info.extend(mid)
    dom = {o.domain for o in a.opset_import}
    a.opset_import.extend(o for o in b.opset_import if o.domain not in dom)
    a.ir_version = 10
    onnx.save(a, out)


if __name__ == "__main__":
    p = argparse.ArgumentParser(); p.add_argument("what", choices=["onnx", "compile", "merge"])
    for k in ("ckpt", "models", "ranges"): p.add_argument("--" + k)
    p.add_argument("--src", required=True); p.add_argument("--out"); p.add_argument("--groups", default="0123"); p.add_argument("--sub", default="")
    a = p.parse_args(); groups = [int(c) for c in a.groups]
    if a.what == "onnx":
        import model
        m = model.Model(a.ckpt, a.models, a.sub); os.makedirs(a.src, exist_ok=True)
        for z, px in enumerate((512, 1024)):
            R = ranges(a.ranges, z)
            for g in groups:
                onnx.save(G.build(list(range(g * 7, g * 7 + 7)), g, TOK[px], m.weight, R, m.lq[z]), f"{a.src}/u{g}_{px}.onnx"); print("onnx", g, px, flush=True)
    elif a.what == "compile":
        here = os.path.dirname(os.path.abspath(__file__))
        for g in groups:  # 묶음마다 새 프로세스: 램을 돌려받는다
            subprocess.run([sys.executable, f"{here}/compile.py", a.out, f"{a.src}/u{g}_1024.onnx", f"{a.src}/u{g}_512.onnx"], check=True)
    else:
        for px in TOK:
            for p in (0, 1): merge(f"{a.src}/u{p * 2}_{px}.onnx", f"{a.src}/u{p * 2 + 1}_{px}.onnx", f"{a.out}/p{p}_{px}.onnx")

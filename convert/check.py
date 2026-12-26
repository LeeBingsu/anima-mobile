"""변환한 묶음을 기준(PyTorch bf16)과 비교한다. 엔진처럼 입력을 채우고 참조·LoRA도 넣는다.

check.py --ckpt .. --models .. --sub .. --src <onnx 폴더> --ctx <조건> [--ref 그림] [--lora 파일] [--plan lo8|sp8] [--out 그림]
  : 양자화된 ONNX를 PC의 CPU로 돌려 그림을 끝까지 그린다(QDQ 그대로 계산)
--npu <컴파일한 폴더> --group g --px 512|1024
  : 컴파일된 묶음 하나를 QNN의 PC용 HTP 에뮬레이터로 한 번 돌려 출력을 비교한다(느리다)
"""
import argparse, time
import numpy as np, onnxruntime as ort, torch
from PIL import Image
import model as M
from graph import D, HD, HEADS, NR, IN, OU, RANK, ref_blocks


def fill(n, N):  # runner/engine.cpp의 fill
    k = torch.arange(N)
    return torch.where(k < n, k, ((k - n + .5) * n / max(N - n, 1)).long().clamp(max=n - 1))


class Quant(M.Model):
    def setup(self, open_, base):
        self.open, self.base, self.ss, self.at = open_, base, {}, None
        self.stat = []

    def feeds(self, g, z, h, ctx, ctxv, mods, rope, lora, ref):
        N = 4096 if z else 1024; q = fill(len(h), N)
        f = {f"h{g}": h[q].numpy().astype(np.float16)[None], "ctx": ctx.numpy()[None], "ctx_v": ctxv.numpy()[None], "rc": rope[0][q].numpy()[None], "rs": rope[1][q].numpy()[None]}
        bl = range(g * 7, g * 7 + 7)
        if any(b in ref_blocks(N) for b in bl): f[f"rb{g}"] = np.full((1, 1, NR), -1000, np.float32)
        for b in bl:
            f[f"M{b}"] = mods[b].numpy()[None]
            for i in range(10):
                f[f"A{b}_{i}"], f[f"B{b}_{i}"] = lora.A[b, i], lora.B[b, i]
                f[f"G{b}_{i}"] = np.rint(lora.G[z, b, i] / lora.lq[z, b, i]).astype(np.uint16)[None, None]
            if b in ref_blocks(N):
                k, v = np.zeros((D, NR), np.float32), np.zeros((NR, D), np.float32)
                if ref and b in ref:
                    n = ref[b][0].shape[1]; k[:, :n] = ref[b][0].permute(0, 2, 1).reshape(D, n); v[:n] = ref[b][1].permute(1, 0, 2).reshape(n, D); f[f"rb{g}"][0, 0, :n] = ref[b][2]
                sk, sv = np.maximum(np.abs(k).max(1), 1e-6), np.maximum(np.abs(v).max(0), 1e-6)
                f[f"rk{b}"], f[f"rv{b}"] = np.rint(k / sk[:, None] * 127).astype(np.int8)[None], np.rint(v / sv * 127).astype(np.int8)[None]
                f[f"rks{b}"], f[f"rvs{b}"] = sk[None, :, None], sv[None, None]
        return f

    def forward(self, z, h, ctx, ctxv, mods, rope, lora, ref=None, keep=None):
        if self.at != z: self.ss, self.at = {}, z
        n = len(h)
        for g in range(4 if keep is None else 3):
            t = time.time()
            if g not in self.ss: self.ss[g] = self.open(g, z)
            s = self.ss[g]; names = [o.name for o in s.get_outputs()]
            f = self.feeds(g, z, h, ctx, ctxv, mods, rope, lora, ref)
            o = dict(zip(names, s.run(None, {i.name: f[i.name] for i in s.get_inputs()})))
            if keep is not None:
                for b in range(g * 7, g * 7 + 7): keep[b] = tuple(torch.from_numpy(o[f"{c}{b}"][0].astype(np.float32)).view(-1, HEADS, HD).transpose(0, 1)[:, :n] for c in "kv")
            y = torch.from_numpy(o[f"h{g + 1}"][0].astype(np.float32))[:n]
            if self.base is not None and len(self.stat) < 8:  # 같은 입력에서 한 묶음의 오차
                r = h
                for b in range(g * 7, g * 7 + 7): r = self.base.block(z, b, r, ctx, ctxv, mods[b], rope, lora, ref, {} if keep is not None else None)
                self.stat.append(float((y - r).norm() / r.norm())); print(f"묶음 {g} {'1024' if z else '512'}: 상대 오차 {self.stat[-1] * 100:.2f}%  {time.time() - t:.0f}s", flush=True)
            self.ss = {}  # 램 16GB에서는 묶음을 하나씩만 올린다
            h = y
        return h


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    for k in ("ckpt", "models", "src", "ctx"): p.add_argument("--" + k, required=True)
    for k in ("sub", "ref", "lora", "out", "npu"): p.add_argument("--" + k, default="")
    p.add_argument("--mode", default="cs"); p.add_argument("--plan", default="lo8"); p.add_argument("--seed", type=int, default=7); p.add_argument("--size", type=int, nargs=2, default=(512, 512))
    p.add_argument("--group", type=int, default=0); p.add_argument("--px", type=int, default=512)
    a = p.parse_args()
    base = M.Model(a.ckpt, a.models, a.sub); q = Quant(a.ckpt, a.models, a.sub); c = torch.from_numpy(np.fromfile(a.ctx, np.float32).reshape(2, 512, 1024)); T = time.time()
    L = M.Lora(a.models, "g_tgt" if a.ref else "g_none", q.lq)
    if a.lora: print("LoRA 최대", L.add(a.lora, 1.0))

    if a.npu:
        import compile as C, json
        got = {}
        class Stop(Exception): pass
        def dump(z, b, *x):
            if b == a.group * 7 and z == (a.px == 1024): got["x"] = (z, *x); raise Stop
        base.dump = dump
        try: base.sample(c[0], c[1], a.seed, *a.size, "sp8" if a.px == 1024 else "lo8", L, log=lambda s: None)
        except Stop: pass
        base.dump = None
        z, h, ctx, ctxv, mods, rope, ref = got["x"]; so = ort.SessionOptions(); so.add_session_config_entry("session.disable_cpu_ep_fallback", "1"); so.add_provider_for_devices(C.device(), C.options("87", "81"))
        s = ort.InferenceSession(f"{a.npu}/u{a.group}_{a.px}.onnx", so); f = q.feeds(a.group, z, h, ctx, ctxv, mods, rope, L, ref)
        print("올림", round(time.time() - T), flush=True)
        y = torch.from_numpy(s.run([f"h{a.group + 1}"], {i.name: f[i.name] for i in s.get_inputs()})[0][0].astype(np.float32))[:len(h)]
        with torch.inference_mode():
            for b in range(a.group * 7, a.group * 7 + 7): h = base.block(z, b, h, ctx, ctxv, mods[b], rope, L)
        print(f"v81 에뮬레이터 묶음 {a.group} {a.px}: 상대 오차 {float((y - h).norm() / h.norm()) * 100:.2f}%  {time.time() - T:.0f}s"); raise SystemExit

    def open_(g, z):
        so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC; so.add_session_config_entry("session.disable_quant_qdq", "1")
        return ort.InferenceSession(f"{a.src}/u{g}_{1024 if z else 512}.onnx", so, providers=["CPUExecutionProvider"])
    q.setup(open_, base); log = lambda s: print(s, f"{time.time() - T:.0f}s", flush=True)

    def refs(m):
        if not a.ref: return ()
        mod, rl, al = {"char": ("refmods_char.bin", "r_ref", False), "cs": ("refmods_cs.bin", "r_ref", True), "style": ("refmods_style.bin", "r_style", True)}[a.mode]
        return [(m.read_ref(M.encode(a.models, Image.open(a.ref)), mod, M.Lora(a.models, rl, q.lq)), al, 0.0)]
    x = q.sample(c[0], c[1], a.seed, *a.size, a.plan, L, refs(q), log=log); q.ss = {}
    y = base.sample(c[0], c[1], a.seed, *a.size, a.plan, L, refs(base), log=log)
    print(f"잠재값의 상대 오차 {float((x[0] - y[0]).norm() / y[0].norm()):.3f}")
    if a.out:
        i, j = M.decode(a.models, *x), M.decode(a.models, *y); w = Image.new("RGB", (i.width * 2, i.height)); w.paste(j, (0, 0)); w.paste(i, (i.width, 0)); w.save(a.out)

"""PyTorch 기준 모델: runner/engine.cpp·core.h와 같은 계산을 PC에서 한다(그림 그리기, 참조 읽기, LoRA 묶음).

블록의 가중치만 체크포인트에서 읽고, 변조값 등 칩과 무관한 파일은 이미 배포된 모델 폴더의 것을 쓴다.
"""
import re
import numpy as np
import torch
import torch.nn.functional as F
from safetensors import safe_open
from graph import MODS, IN, OU, RANK, D, HEADS, HD, NR, CTX

BF = torch.bfloat16


class Ranges(dict):
    """(크기, 블록, 모듈) → {자리: (최소, 최대)}"""
    def see(self, key, where, x):
        lo, hi = torch.aminmax(x.detach())
        d = self.setdefault(key, {})
        a, b = d.get(where, (0.0, 0.0))
        d[where] = (min(a, float(lo)), max(b, float(hi)))


class Lora:
    """.ab/.g 묶음. g는 이미 배율(lq)을 곱한 실수"""
    def __init__(self, d, name, lq):
        ab = np.memmap(f"{d}/{name}.ab", np.int8, "r"); g = np.fromfile(f"{d}/{name}.g", np.uint16)
        self.A, self.B, self.G, o = {}, {}, {}, 0
        for b in range(28):
            for i in range(10):
                n = IN[i] * RANK[i]; self.A[b, i] = np.array(ab[o:o + n]).reshape(IN[i], RANK[i]); o += n
                n = OU[i] * RANK[i]; self.B[b, i] = np.array(ab[o:o + n]).reshape(RANK[i], OU[i]); o += n
        o = 0
        for z in range(2):
            for b in range(28):
                for i in range(10):
                    self.G[z, b, i] = g[o:o + RANK[i]].astype(np.float32) * lq[z, b, i]; o += RANK[i]
        self.lq, self.cache = lq, {}

    def add(self, path, strength):
        """사용자 LoRA를 빈 랭크에 붙인다: runner/prep.h의 addLora와 같은 정규화. 한도에 대한 가장 큰 크기를 돌려준다"""
        f, parts, top = safe_open(path, "pt"), {}, 0.0
        for k in f.keys():
            m = re.search(r"blocks[._](\d+)[._](.+?)\.(lora_down|lora_A|lora_up|lora_B|alpha)(?:\.default)?(?:\.weight)?$", k)
            if not m or "llm_adapter" in k: continue
            mod = [i for i, x in enumerate(MODS) if x.replace(".", "_") == m[2].replace(".", "_")]
            if mod: parts.setdefault((int(m[1]), mod[0]), {})[{"lora_down": "a", "lora_A": "a", "lora_up": "b", "lora_B": "b", "alpha": "s"}[m[3]]] = f.get_tensor(k).float().numpy()
        for (b, i), p in parts.items():
            r = p["a"].shape[0]; sc = strength * float(p.get("s", r)) / r
            g0, g1 = self.G[0, b, i], self.G[1, b, i]
            used = np.nonzero((g0 > 0) | (g1 > 0))[0]; at = used[-1] + 1 if len(used) else 0
            if at + r > RANK[i]: raise ValueError("LoRA 랭크의 합이 너무 큽니다")
            for e in range(r):
                x, y = p["a"][e], p["b"][:, e] * sc
                al = min(1 / max(np.abs(x).max(), 1e-12), 16 / max(np.linalg.norm(x), 1e-12)); be = 1 / max(np.abs(y).max(), 1e-12)
                self.A[b, i][:, at + e] = np.rint(x * al * 127); self.B[b, i][at + e] = np.rint(y * be * 127)
                for z in range(2):
                    v = 1 / (al * be) / self.lq[z, b, i]; top = max(top, v / 65535)
                    self.G[z, b, i][at + e] = min(round(v), 65535) * self.lq[z, b, i]
        self.cache = {}
        return top

    def get(self, z, b, i):
        """쓰는 랭크만 추린 (A, G, B). 없으면 None"""
        if (z, b, i) not in self.cache:
            g = self.G[z, b, i]; k = np.nonzero(g)[0]
            self.cache[z, b, i] = None if not len(k) else (torch.from_numpy(self.A[b, i][:, k] / np.float32(127)).to(BF), torch.from_numpy(g[k]), torch.from_numpy(self.B[b, i][k] / np.float32(127)).to(BF))
        return self.cache[z, b, i]


class Model:
    def __init__(self, ckpt, d, sub="", ranges=None):
        self.f, self.d, self.m, self.R = safe_open(ckpt, "pt"), d, f"{d}/{sub}" if sub else d, ranges
        self.pre = next(k for k in self.f.keys() if k.endswith("blocks.0.mlp.layer1.weight") and "llm" not in k).removesuffix("blocks.0.mlp.layer1.weight")
        self.w = {}
        for b in range(28):
            for n in MODS + [f"{a}.{q}_norm" for a in ("self_attn", "cross_attn") for q in "qk"]:
                t = self.f.get_tensor(f"{self.pre}blocks.{b}.{n}.weight")
                self.w[f"blocks.{b}.{n}.weight"] = t.float() if "norm" in n else t.to(BF)
        self.lq = np.fromfile(f"{d}/lq.bin", np.float32).reshape(2, 28, 10)
        self.ew = torch.from_numpy(np.fromfile(f"{d}/embed_w.bin", np.float32).reshape(D, 64))
        self.fw = torch.from_numpy(np.fromfile(f"{self.m}/final_w.bin", np.float32).reshape(64, D))
        q = np.fromfile(f"{d}/freq.bin", np.float32); self.nt, self.nh, self.fq = int(q[0]), int(q[1]), torch.from_numpy(q[3:67].copy())
        self.empty = torch.from_numpy(np.fromfile(f"{d}/empty_ctx.bin", np.float32).reshape(512, CTX))
        self.dump = None

    def weight(self, name):
        return self.w[name].float().numpy()

    def rope(self, n, gw, t0=0, h0=0, w0=0):
        q = torch.arange(n); i, j = (q // gw + h0).float(), (q % gw + w0).float(); k = torch.arange(64)
        a = self.fq * torch.where(k < self.nt, torch.full((n, 1), float(t0)), torch.where(k < self.nt + self.nh, i[:, None], j[:, None]))
        return a.cos(), a.sin()

    def linear(self, z, b, i, x, lora):
        y = F.linear(x.to(BF), self.w[f"blocks.{b}.{MODS[i]}.weight"]).float()
        p = lora.get(z, b, i)
        if self.R is not None:
            see = lambda w, v: self.R.see((z, b, i), w, v)
            see("in", x); see("base", y)
        if p:
            a = (x.to(BF) @ p[0]).float(); g = a * p[1]; e = (g.to(BF) @ p[2]).float()
            y = y + e
            if self.R is not None: see("a", a); see("g", g); see("b", e)
        if self.R is not None: see("out", y)
        return y

    @staticmethod
    def rot(x, r):
        c, s = r; a, b = x[..., :64], x[..., 64:]
        return torch.cat([a * c - b * s, a * s + b * c], -1)

    def block(self, z, b, h, ctx, ctxv, M, rope, lora, ref=None, keep=None):
        """h [n,2048](8로 나눈 값). ref = {블록: (K, V, 점수에 더할 값)}, keep = 참조로 쓸 K·V를 담을 사전"""
        n, w = len(h), self.w
        lin = lambda i, x: self.linear(z, b, i, x, lora)
        nm = lambda x, k: F.layer_norm(x, (D,), eps=1e-6 / 64) * (1 + M[k * 3 + 1]) + M[k * 3]
        rms = lambda x, name: F.rms_norm(x.view(-1, HEADS, HD), (HD,), w[f"blocks.{b}.{name}.weight"], 1e-6).transpose(0, 1)
        x = nm(h, 0); q, k, v = lin(0, x), lin(1, x), lin(2, x)
        k = rms(k, "self_attn.k_norm")
        if keep is not None and b < 21: keep[b] = (k.clone(), v.view(n, HEADS, HD).transpose(0, 1).clone())
        q, k, v, mask = self.rot(rms(q, "self_attn.q_norm"), rope), self.rot(k, rope), v.view(n, HEADS, HD).transpose(0, 1), None
        if ref and b in ref:
            rk, rv, bias = ref[b]; k, v = torch.cat([k, rk], 1), torch.cat([v, rv], 1)
            if bias.abs().max() > 0: mask = torch.cat([torch.zeros(n), bias])[None, None].expand(1, n, -1)
        a = F.scaled_dot_product_attention(q[None], k[None], v[None], mask)[0]
        h = h + lin(3, a.transpose(0, 1).reshape(n, D)) * M[2]
        q = rms(lin(4, nm(h, 1)), "cross_attn.q_norm"); k = rms(lin(5, ctx), "cross_attn.k_norm"); v = lin(6, ctxv).view(-1, HEADS, HD).transpose(0, 1)
        a = F.scaled_dot_product_attention(q[None], k[None], v[None])[0]
        h = h + lin(7, a.transpose(0, 1).reshape(n, D)) * M[5]
        return h + lin(9, F.gelu(lin(8, nm(h, 2)))) * M[8]

    def patch(self, lat):  # [16,H,W] → [n,64]
        c, H, W = lat.shape
        return lat.view(16, H // 2, 2, W // 2, 2).permute(1, 3, 0, 2, 4).reshape(-1, 64)

    def forward(self, z, h, ctx, ctxv, M, rope, lora, ref=None, keep=None):
        for b in range(28 if keep is None else 21):
            if self.dump: self.dump(z, b, h, ctx, ctxv, M, rope, ref)
            h = self.block(z, b, h, ctx, ctxv, M[b], rope, lora, ref, keep)
        if self.dump: self.dump(z, 28, h, ctx, ctxv, M, rope, ref)
        return h

    @torch.inference_mode()
    def read_ref(self, lat, mod, lora):
        """참조 그림의 잠재값 → 블록 0~20의 돌리기 전 K·V"""
        M = torch.from_numpy(np.fromfile(f"{self.m}/{mod}", np.float32).reshape(28, 9, D)); gw, x = lat.shape[2] // 2, self.patch(lat)
        keep = {}; self.forward(0, x @ self.ew.T / 8, self.empty, self.empty, M, self.rope(len(x), gw, 10), lora, None, keep)
        return keep, lat.shape[1] // 2, gw

    def place(self, refs, gh, gw, z):
        """refs = [(read_ref의 결과, 그림체인가, 세기)]. 이 크기의 그림 가운데로 돌린 K·V"""
        o = {}
        for b in (range(21) if z == 0 else range(14, 21)):
            K, V, B = [], [], []
            for (keep, h, w), al, bias in refs:
                n = h * w
                K.append(self.rot(keep[b][0], self.rope(n, w, 10, round(gh / 2 - h / 2), round(gw / 2 - w / 2)))); V.append(keep[b][1]); B.append(torch.full((n,), float(bias) if al or b >= 14 else -1000.0))
            o[b] = (torch.cat(K, 1), torch.cat(V, 1), torch.cat(B))
        return o

    @torch.inference_mode()
    def sample(self, ctx, ctxv, seed, W, H, plan, lora, refs=(), log=print, steps=None):
        P = np.loadtxt(f"{self.d}/{plan}.txt", skiprows=1); NS = len(P)
        two, low = (P[:, 0] == 64).any(), (P[:, 0] == 32).any()
        mods = np.memmap(f"{self.m}/{plan}_mods.bin", np.float32, "r").reshape(NS, 28, 9, D); fm = torch.from_numpy(np.fromfile(f"{self.m}/{plan}_fmods.bin", np.float32).reshape(NS, 2, D))
        hh, ww = H // 8, W // 8
        def dmat(n): k, j = torch.arange(n)[:, None], torch.arange(n)[None]; return torch.cos(torch.pi * k * (2 * j + 1) / (2 * n)) * torch.sqrt(torch.where(k > 0, 2.0, 1.0) / n)
        dct = lambda x: dmat(x.shape[1]) @ x @ dmat(x.shape[2]).T
        idct = lambda x: dmat(x.shape[1]).T @ x @ dmat(x.shape[2])
        rnd = lambda s: torch.randn(16 * hh * ww, generator=torch.Generator().manual_seed(s)).view(16, hh, ww)
        lat = rnd(seed)
        if two and low: xn = rnd(seed + 1000); lat = idct(dct(lat)[:, :hh // 2, :ww // 2])
        for q, (g, s, sn, e) in enumerate(P[:steps]):
            z = int(g == 64)
            if e > 0: X = xn * float(e); X[:, :hh // 2, :ww // 2] = dct(lat); lat = idct(X) * float(2 / (1 + e))
            gh, gw = lat.shape[1] // 2, lat.shape[2] // 2; prev = lat
            y = self.forward(z, self.patch(lat) @ self.ew.T / 8, ctx, ctxv, torch.from_numpy(np.array(mods[q])), self.rope(gh * gw, gw), lora, self.place(refs, gh, gw, z) if refs else None)
            feat = F.layer_norm(y, (D,), eps=1e-6 / 64) * (1 + fm[q, 1]) + fm[q, 0]
            v = (feat @ self.fw.T).view(gh, gw, 2, 2, 16).permute(4, 0, 2, 1, 3).reshape(lat.shape)
            lat = lat + v * float(sn - s)
            log(f"step {q + 1} std {float(lat.std()):.3f}")
        return lat, prev, feat


def decode(d, lat, prev, feat):
    """엔진의 headCpu"""
    import onnxruntime as ort
    from PIL import Image
    h = ort.InferenceSession(f"{d}/head.onnx", providers=["CPUExecutionProvider"]); _, H, W = prev.shape
    o = h.run(["image"], {"feat": feat.view(1, 1, H // 2, W // 2, D).numpy(), "latent": prev[None, :, None].numpy().astype(np.float16)})[0].reshape(3, H * 8, W * 8)
    return Image.fromarray(np.rint(np.clip((o.transpose(1, 2, 0) + 1) * 127.5, 0, 255)).astype(np.uint8))


def encode(d, img, tokens=1024):
    """참조 그림 → 잠재값. 16의 배수로 맞추고 토큰을 tokens개까지 쓴다"""
    import onnxruntime as ort
    r = (tokens * 256 / (img.width * img.height)) ** .5; w, h = int(img.width * r) // 16 * 16, int(img.height * r) // 16 * 16
    x = np.asarray(img.convert("RGB").resize((w, h), 1), np.float32).transpose(2, 0, 1)[None] / 127.5 - 1
    return torch.from_numpy(ort.InferenceSession(f"{d}/enc.onnx").run(["latent"], {"image": x})[0].astype(np.float32)).view(16, h // 8, w // 8)

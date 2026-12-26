"""값의 범위를 잰다: 여러 조건으로 그림을 끝까지 그리며 Linear마다 입출력의 최소·최대를 모은다.

calibrate.py --ckpt <safetensors> --models <모델 폴더> --sub turbo-v1.2b --ctx <convert/text로 만든 조건들> --ref <그림들> --lora <LoRA들> --out ranges.json
"""
import argparse, json, os, time
import numpy as np, torch
from PIL import Image
import model as M

a = argparse.ArgumentParser()
for k in ("ckpt", "models", "out"): a.add_argument("--" + k, required=True)
a.add_argument("--sub", default=""); a.add_argument("--images", default="")
for k in ("ctx", "ref", "lora"): a.add_argument("--" + k, nargs="+", default=[])
a = a.parse_args()
R = M.Ranges(); m = M.Model(a.ckpt, a.models, a.sub, R); T0 = time.time()
C = [torch.from_numpy(np.fromfile(p, np.float32).reshape(2, 512, 1024)) for p in a.ctx]
SZ = [(1024, 1024), (832, 1216), (1344, 768), (1216, 832), (768, 1344), (1024, 1024)]; LO = [(512, 512), (384, 576), (672, 384), (576, 384), (384, 672), (512, 512)]
MODE = {"char": ("refmods_char.bin", "r_ref", "g_tgt", False), "cs": ("refmods_cs.bin", "r_ref", "g_tgt", True), "style": ("refmods_style.bin", "r_style", "g_tgt", True), "duo": ("refmods_char.bin", "r_duo", "g_duo", True)}
lat = [M.encode(a.models, Image.open(p), 1024) for p in a.ref]; half = [M.encode(a.models, Image.open(p), 512) for p in a.ref]

def go(name, c, plan, size, refs=(), loras=(), seed=1):
    base, got = "g_none", []
    for mode, l in refs:
        mod, rl, base, al = MODE[mode]; got.append((m.read_ref(l, mod, M.Lora(a.models, rl, m.lq)), al, 0.0))
    L = M.Lora(a.models, base, m.lq); top = max([L.add(p, s) for p, s in loras] or [0])
    r = m.sample(C[c][0], C[c][1], seed, *size, plan, L, got, log=lambda s: None)
    if a.images: os.makedirs(a.images, exist_ok=True); M.decode(a.models, *r).save(f"{a.images}/{name}.png")
    json.dump({f"{z}.{b}.{i}": v for (z, b, i), v in R.items()}, open(a.out, "w"))
    print(f"{name}: lora max {top:.3f}, {time.time() - T0:.0f}s", flush=True)

n = len(C)
for i in range(n): go(f"lo{i}", i, "lo8", LO[i % 6], seed=i)
for k, (mode, r) in enumerate({"char": [0], "cs": [-1], "style": [0]}.items()): go(f"lo_{mode}", (k + 1) % n, "lo8", LO[k], [(mode, lat[r[0]])], seed=20 + k)
go("lo_duo", 3 % n, "lo8", LO[3], [("duo", half[0]), ("duo", half[-1])], seed=30)
for k, p in enumerate(a.lora):
    for s in (1.0, 1.6): go(f"lo_lora{k}_{s}", k % n, "lo8", LO[k], loras=[(p, s)], seed=40 + k)
if a.lora: go("lo_style_lora", 0, "lo8", LO[0], [("style", lat[-1])], [(a.lora[0], 1.0)], 50)
go("sp_duo", 3 % n, "sp8", SZ[0], [("duo", half[0]), ("duo", half[-1])], seed=30)
go("sp_style", 2 % n, "sp8", SZ[1], [("style", lat[-1])], seed=31)
go("sp_char", 0, "sp8", SZ[2], [("char", lat[0])], seed=32)
for k, p in enumerate(a.lora): go(f"sp_lora{k}", (k + 1) % n, "sp8", SZ[k + 2], loras=[(p, 1.6)], seed=60 + k)
for i in range(n): go(f"sp{i}", i, "sp8", SZ[i % 6], seed=70 + i)
print("done")

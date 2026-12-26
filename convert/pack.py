"""앱에 넣을 목록(models.tsv)과 폰에 옮길 압축 파일을 만든다.

pack.py <원래 models.tsv> <모델 폴더> <NPU 파일 폴더> <판 이름> <나올 models.tsv> <나올 zip> [<주소>]
<주소>를 주면 앱이 NPU 파일을 <주소> + 파일 이름에서 받는다. 없으면 폴더에서만 넣을 수 있다.
NPU 파일 폴더에는 u*_1024_qnn.bin, p*.onnx, headn.onnx, headn_qnn.bin이 있어야 한다. 칩과 무관한 파일은 원래 목록의 줄을 그대로 쓴다.
"""
import hashlib, os, re, sys, zipfile

old, models, npu, sub, out, dst = sys.argv[1:7]
url = sys.argv[7] if len(sys.argv) > 7 else ""
CHIP = re.compile(r"(u\d_1024_qnn\.bin|p\d_\d+\.onnx|headn\.onnx|headn_qnn\.bin)$")
OWN = re.compile(r"(final_w\.bin|\w+mods(_\w+)?\.bin)$")  # 맨 위 폴더에 있는 0.2판의 것


def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        while b := f.read(1 << 22): h.update(b)
    return h.hexdigest()


rows = []
for l in open(old).read().split("\n"):
    if not l.strip(): continue
    s, n, p = l.strip().split("\t")[:3]
    d, _, f = p.rpartition("/")
    if CHIP.match(f) or (d.startswith("turbo-") and d != sub) or (not d and OWN.match(f)): continue
    assert os.path.getsize(f"{models}/{p}") == int(n) and sha(f"{models}/{p}") == s, p
    rows.append(f"{s}\t{n}\t{p}")
# 앱은 빠진 파일을 앞의 둘만 보여 준다. 껍데기, 묶음, 디코더 순서로 적는다
chip = sorted((f for f in os.listdir(npu) if CHIP.match(f)), key=lambda f: ("puh".index(f[0]), f[:2], "1024" in f, f))
first = []
assert len(chip) == 10, chip
with zipfile.ZipFile(dst, "w", zipfile.ZIP_STORED) as z:
    for f in chip:
        p = f if f.startswith("headn") else f"{sub}/{f}"
        first.append(f"{sha(f'{npu}/{f}')}\t{os.path.getsize(f'{npu}/{f}')}\t{p}\t{url + f if url else 'folder'}"); z.write(f"{npu}/{f}", p)
    here = os.path.dirname(os.path.abspath(__file__))
    z.write(f"{here}/../legal/NOTICE-model.txt", "NOTICE.txt"); z.write(f"{here}/../legal/src/anima_LICENSE.md", "LICENSE-circlestone.md"); z.write(f"{here}/../legal/src/nvidia.pdf", "LICENSE-nvidia.pdf")
rows = first + rows
open(out, "w", newline="\n").write("\n".join(rows) + "\n")
print(f"{len(rows)}개, zip {os.path.getsize(dst) / 2**30:.2f} GiB")

"""원본 dynamicprompts 0.34.2로 cases.json을 만든다: pip install dynamicprompts==0.34.2 && python make.py

글마다 무작위로 여러 번 펼쳐 나올 수 있는 글을 모은다. 난수가 달라 어느 시드에 무엇이 나오는지는 견주지 않는다.
"""
import json
import random
import tempfile
import warnings
from pathlib import Path

from dynamicprompts.sampling_context import SamplingContext
from dynamicprompts.enums import SamplingMethod
from dynamicprompts.wildcards import WildcardManager

warnings.simplefilter("ignore")
HERE = Path(__file__).parent
FILES = {
    "color": "red\ngreen\nblue\n# memo\n\nred\n",
    "clothes/top": "shirt\n{long|short} sleeves\n",
    "clothes/bottom": "skirt\npants\n",
    "deep/er/one": "1\n2\n",
    "uses": "a ${who:nobody}\n",
    "single": "only\n",
}
TEXTS = """
{a|b|c}
{a|b|}
{ a | b }
x {a|{b|c}} y
{2$$a|b|c}
{1-2$$a|b|c}
{-2$$a|b|c}
{2-$$a|b|c}
{5$$a|b}
{0-1$$a|b}
{2$$ and $$a|b|c}
{2$$ | $$a|b|c}
{2$$a|{b|c}}
{0.5::a|2::b|c}
{2$$0.5::a|2::b|c}
{1::a|{2::b|c}}
{~a|b}
{~2$$a|b|c}
__color__
a __color__, __color__ b
{__color__|x}
{2$$__color__}
{2$$ and $$__color__}
{1-2$$__color__}
{5$$__color__}
{2$$__color__|x}
__clothes/top__
__clothes/*__
__cl*/bottom__
__**/one__
__*__
__one__
__~color__
__single__
__uses__
__uses(who=me)__
__uses(who={me|you})__
${x=a}${x}
${x={a|b}}${x} ${x}
${x=!{a|b}}${x} ${x}
${x=__color__} is ${x}
${x=!__color__} is ${x} and ${x}
${ x = a b }${ x }
${x:a}
${x:{a|b}}
${x=1}${x:2}
${x=1}${y=${x}2}${y}
${x=1}{${x}|b}
{${x=1}${x}|b}
{a|b} # memo {
a // memo {
a /* memo { */ b
a, {b|c}, (d:1.2), [e], <lora:x:1>
{(a:1.2)|[b]}
%{(…:1.2)$$a}
%{ a ... b $$ {x|y} }
%{{(…:1.1)|[…]}$$__color__}
%{no$$a}
${t=top}__clothes/${t}__
${t={top|bottom}}__clothes/${t}__
__clothes/${t:top}__
__{color|single}__
__clothes/{top|bottom}__
{2$$__clothes/{top|bottom}__}
__uses(who=(a\\, b:1.2))__
__uses(who=a (b))__
${x=1}${x?=2}${x}
${x?=2}${x}
${x?=!{a|b}}${x} ${x}
${x=1}${y=!${x}}${x=2}${x}${y}
{\\@a|b}
a \\__color\\__ b
a #1 b, {c|d}
a_b __color__ c_d
""".strip().splitlines()

with tempfile.TemporaryDirectory() as d:
    for name, text in FILES.items():
        path = Path(d, name + ".txt")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
    manager = WildcardManager(Path(d))
    cases = []
    for text in TEXTS:
        out = set()
        for seed in range(300):
            context = SamplingContext(SamplingMethod.RANDOM, manager, rand=random.Random(seed))
            try:
                out |= {str(p) for p in context.sample_prompts(text, 1)}
            except Exception as e:
                print("원본이 못 펼침:", text, "|", repr(e)[:90])
                break
        else:
            cases.append({"text": text, "out": sorted(out)})
(HERE / "cases.json").write_text(json.dumps({"files": FILES, "cases": cases}, ensure_ascii=False, indent=1) + "\n")
print(len(cases))

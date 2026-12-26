# Anima Mobile (Galaxy S26 Ultra)

[Anima](https://huggingface.co/circlestone-labs/Anima) 2B 모델로 애니메이션풍 그림을 **폰 안에서** 만드는 안드로이드 앱입니다. [joykst96/anima-phone](https://github.com/joykst96/anima-phone)(Snapdragon 8 Gen 2용)을 **Snapdragon 8 Elite Gen 5(SM8850, HTP v81)** 로 옮긴 것입니다. 계산은 NPU로 하고, 프롬프트와 그림을 서버로 보내지 않습니다.

CircleStone Labs가 만들거나 승인한 것이 아닌 비공식 앱입니다.

> Galaxy S26 Ultra에서 작동을 확인했습니다. 속도, 메모리, 발열은 아직 재지 않았습니다.

## 되는 폰

**Snapdragon 8 Elite Gen 5**(Galaxy S26 Ultra). 모델이 이 칩의 NPU용으로 컴파일되어 있어 다른 칩에서는 돌지 않습니다.

## 설치

1. APK를 설치합니다.
2. 앱에서 **모델 받기**를 누릅니다. 약 3.9GB이니 와이파이를 권합니다. 끊겨도 이어받습니다.

이 칩용으로 컴파일한 파일은 이 저장소의 [릴리스](https://github.com/LeeBingsu/anima-mobile/releases)에서, 칩과 무관한 나머지는 원작자의 [Hugging Face](https://huggingface.co/joykst96/anima-2b-snapdragon-8gen2)에서 옵니다. 릴리스의 zip을 따로 받아 풀었다면 **폴더에서 넣기**로 넣어도 됩니다.

## 기능

- **모델**: Anima Turbo 1.2b. 8스텝.
- **크기**: 1024급과 512급, 비율 1:1 · 2:3 · 3:2 · 9:16 · 16:9. **직접 입력**을 고르면 256~3072 사이의 숫자로 적을 수 있습니다(예: 1200 × 1800). 모델은 1024 × 1024만큼의 화소까지만 그리므로, 그보다 크면 같은 비율로 그린 뒤 적은 크기로 늘립니다.
- **부정 프롬프트**: NegPiP 방식.
- **참조 그림**: SnapRef. 캐릭터, 스타일, 캐릭터+스타일, 두 캐릭터. 3장까지.
- **LoRA**: Anima 2B용 safetensors 파일을 그대로 넣습니다. 앱 안에 복사해 두므로 원래 파일은 지워도 됩니다. **LoRA 관리**에서 추가, 이름 바꾸기, 교체, 삭제를 합니다. adaln 층까지 고치는 LoRA는 아직 못 씁니다.
- **태그 자동완성**: Danbooru 태그 15만 개를 영어나 한글로 찾습니다. 설정에서 끌 수 있습니다.
- **다이나믹 프롬프트**: [dynamicprompts](https://github.com/adieyal/dynamicprompts) 문법을 씁니다. `{2$$a|b|c}`, `{0.5::a|2::b}`, `__파일__`, `${변수=값}`, `{@차례|대로}`, `{!모든|조합}`, `%{(…:1.2)$$감싸기}`, 주석까지 됩니다(Jinja2 템플릿은 안 됩니다). 와일드카드 파일은 txt, yaml, json, zip으로 앱 안에 넣거나 직접 적고, 고치거나 교체하거나 지울 수 있습니다. 원본과 다른 점: 없는 파일이나 짝이 안 맞는 괄호는 글자로 두지 않고 알려 주고, `{@a|@b}`는 작가 이름으로 보아 무작위로 고릅니다(차례대로는 `{@@a|@b}`).
- **크게 쓰기**: 프롬프트를 화면 가득 펼쳐 쓰고, 태그의 강도를 단추로 바꾸고, 어떤 글로 펼쳐지는지 미리 봅니다.
- **프리셋**: 프롬프트, 부정 프롬프트, 크기와 속도, LoRA를 이름 붙여 저장합니다. 글만 지금 프롬프트 앞에 붙일 수도 있습니다.
- **와일드카드**: `{smile|frown}`처럼 적으면 생성할 때마다 하나를 고릅니다. 설정에 [와카아카](https://wakaaka.baepoyong.com) 유저 아이디를 넣으면 그 유저의 와일드카드를 `${이름}`으로 불러 씁니다. 같은 글과 시드면 와카아카 ComfyUI 노드의 Wakaaka Text와 같은 글이 나옵니다. 프롬프트는 폰 안에서 펼치고, 서버에는 유저 아이디와 와일드카드 ID만 보냅니다. 한 번 받은 것은 인터넷이 없어도 씁니다.
- **여러 장 만들기**: 생성 단추 옆에서 장수(20장까지)를 고르면 차례로 그립니다. 장마다 시드가 다르고 와일드카드도 새로 뽑습니다. 시드를 고정했으면 1씩 늘립니다. 그리는 동안 "다른 그림 추가"로 다음에 그릴 것을 대기열에 넣을 수 있습니다. 앱이 종료되면 기다리던 그림은 사라집니다.
- 스텝마다 미리보기, 이전 결과 보기와 다시 쓰기, 갤러리 저장과 공유. 설정에서 **갤러리에 바로 저장**을 켜면 완성될 때마다 `Anima_Mobile` 앨범에 저장합니다.
- 이전 결과에서 프롬프트나 시드로 찾기, 즐겨찾기, 결과를 바로 참조 그림으로 쓰기.
- **그림에 설정 담기**(처음에는 꺼짐): 내보내는 png에 프롬프트와 시드를 적습니다. AUTOMATIC1111 형식이라 그쪽에서 만든 png의 설정도 프리셋 화면에서 불러올 수 있습니다.

그리는 동안에는 화면을 켜 두어야 합니다. 화면을 끄거나 다른 앱으로 가면 시스템이 앱을 종료할 수 있습니다.

## 직접 빌드하기

준비물과 순서는 [MAINTENANCE.md](MAINTENANCE.md)에, 모델을 이 칩용으로 변환하는 방법은 [convert/README.md](convert/README.md)에 있습니다.

## 라이선스

- **이 저장소의 코드**: MIT. 다른 곳에서 가져온 부분은 [LICENSE](LICENSE)에 적었습니다.
- **모델과 그 변환본**: [CircleStone Labs Non-Commercial License](https://huggingface.co/circlestone-labs/Anima/blob/main/LICENSE.md). **비상업 용도로만** 쓸 수 있습니다. NVIDIA Open Model License도 적용됩니다. Built on NVIDIA Cosmos.
- **시험 자료**(`app/src/test/resources/dynamic/cases.json`): dynamicprompts(MIT)를 돌려 얻은 결과.
- **태그 자료**(`app/src/main/assets/tags.tsv`): 한글화 기여분 CC BY-SA 4.0.
- **APK에 든 라이브러리**: ONNX Runtime(MIT), Qualcomm AI Engine Direct(Qualcomm 라이선스). 퀄컴 라이브러리는 이 저장소에 없습니다.

전문은 앱의 라이선스 화면과 `app/src/main/assets/licenses/`에 있습니다. 컴파일한 모델은 릴리스에 있고, 그 고지와 라이선스는 `model-5.zip`에 들어 있습니다.

## 고마운 것들

CircleStone Labs · Comfy Org(Anima), NVIDIA(Cosmos), Alibaba(Qwen3, Qwen-Image VAE), [sorryhyun](https://github.com/sorryhyun/ComfyUI-Spectrum-KSampler)(SPEED, 픽셀 디코더), [ruwwww](https://github.com/ruwwww/ComfyUI-SPEED)(SPEED), [ArcAnima](https://github.com/ArcAnima/SnapRef)(SnapRef), [hako-mikan](https://github.com/hako-mikan/sd-webui-negpip)(NegPiP), [mengod-hf](https://huggingface.co/datasets/mengod-hf/danbooru-tags-kr)(한글 태그), ComfyUI, ONNX Runtime.

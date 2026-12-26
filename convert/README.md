# Snapdragon 8 Elite Gen 5(HTP v81)용 변환

원작([joykst96/anima-phone](https://github.com/joykst96/anima-phone))은 컴파일된 v73 파일만 공개했습니다. 이 폴더는 [PORTING.md](../PORTING.md)의 설명과 `runner/core.h`의 입출력 약속을 보고 컴파일 전 그래프를 새로 만든 것입니다. PC(Linux x64)에서 돌고, 폰은 필요 없습니다.

| 파일 | 하는 일 |
|---|---|
| `graph.py` | DiT 블록 7개 묶음을 ONNX로 조립(양자화 포함) |
| `model.py` | PyTorch 기준 모델. 엔진의 샘플링, 참조 읽기, LoRA까지 같은 계산 |
| `text_main.cpp` | 엔진과 같은 코드로 프롬프트를 조건으로 바꾸는 PC용 프로그램 |
| `calibrate.py` | 여러 조건으로 그림을 그리며 값의 범위를 잰다 |
| `export.py` · `compile.py` | ONNX 만들기, 컴파일, 껍데기 잇기 |
| `head.py` | 픽셀 디코더를 NPU용으로 다시 조립 |
| `check.py` | 양자화한 묶음과 컴파일한 묶음을 기준과 비교 |
| `pack.py` | `models.tsv`와 폰에 옮길 zip 만들기. 주소를 주면 앱이 거기서 직접 받으므로, zip 속 파일을 그 릴리스에 올린다 |

## 순서

준비: `onnxruntime-qnn==2.9.0`(QNN 2.53, 앱의 qnn-runtime과 같은 판), `onnx`, `torch`(CPU), `safetensors`, `pillow`. 램 16GB, 디스크 25GB.

칩과 무관한 파일(변조값, 텍스트 인코더, SnapRef 묶음 등)은 `app/src/main/assets/model_source.txt`의 저장소에서 `$M` 폴더로 받아 둡니다. 체크포인트 `$C`는 [Anima](https://huggingface.co/circlestone-labs/Anima)의 `anima-turbo-v1.2b.safetensors`입니다.

```sh
./text $M prompts/0.txt - ctx0.bin        # text_main.cpp를 빌드한 것. 프롬프트마다. 둘째 자리는 부정 프롬프트
python calibrate.py --ckpt $C --models $M --sub turbo-v1.2b --ctx ctx?.bin --ref a.png b.png --lora x.safetensors --out ranges.json
python export.py onnx --ckpt $C --models $M --sub turbo-v1.2b --ranges ranges.json --src src
python export.py compile --src src --out ctx
python export.py merge --src ctx --out ctx
python head.py $M/head.onnx src/headn.onnx && python compile.py ctx src/headn.onnx
python check.py --ckpt $C --models $M --sub turbo-v1.2b --src src --ctx ctx0.bin --out compare.png
python pack.py 원래_models.tsv $M ctx turbo-v1.2b ../app/src/main/assets/models.tsv anima-s26u.zip https://github.com/LeeBingsu/anima-mobile/releases/download/<태그>/
```

다른 터보 판(1.1, 1.2)은 체크포인트와 `--sub`만 바꾸면 됩니다. 다른 칩은 `compile.py`의 `--soc`, `--arch`와 앱의 QNN 라이브러리를 바꿉니다.

보정은 CPU를 모두 씁니다. 다른 무거운 일과 함께 돌리면 몇 배로 느려집니다.

# PC 官方 PyTorch 参考链

该脚本只用于补足 Android Proot 无法加载 PTH 的官方参照；它不会改手机工程。

## Windows/Linux CPU 环境

```bash
git clone https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI.git official-rvc
cd official-rvc
git checkout 81eed5e8f68b6bed1789f682fe78cdd324495afc
python -m venv .venv
# CPU-only Torch：不要安装 CUDA 版，RTX 50 支持问题与此脚本无关
. .venv/bin/activate  # Windows: .venv\Scripts\activate
pip install --upgrade pip
pip install --index-url https://download.pytorch.org/whl/cpu torch torchaudio
pip install -r requirements.txt
```

下载官方 RVC RMVPE 权重（发布仓库说明的来源）：

```bash
huggingface-cli download lj1995/VoiceConversionWebUI rmvpe.pt --local-dir assets/rmvpe
```

**下载后自行执行 `sha256sum assets/rmvpe/rmvpe.pt` 并把值传给 `--expected-rmvpe-sha256`。** 当前手机上没有该官方 `.pt`，因此不能诚实预填 SHA。

## 运行

```bash
python pc_reference.py \
  --rvc-root /absolute/path/official-rvc \
  --input /absolute/path/input.wav \
  --model /absolute/path/胡桃.pth \
  --index /absolute/path/胡桃.index \
  --rmvpe /absolute/path/official-rvc/assets/rmvpe/rmvpe.pt \
  --out ./official_reference
```

输出四个固定组合：idx `0/0.75` × key `+12/+18`，并写 `manifest.json`。若任一步失败，保留 stdout/stderr，不使用替代音频。

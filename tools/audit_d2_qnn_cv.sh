#!/system/bin/sh
# D2: 用 contentvec_20480_ctx.bin（1.28s 上下文）对整段音频逐窗推理，导出逐帧特征。
#
# 为什么要在设备上跑：contentvec_20480 只有 QNN ctx 形态（没有 .onnx），
# 只能在 HTP 上执行。ORT 加载不了它。
#
# 输出：/sdcard/d2_cv20480_frames.json
#   {"hop":10240, "n_frames":63, "windows":[{"pos":0,"frames":[[...768...],...]}, ...]}
#
# 依赖：/data/local/tmp/B7（qnn-net-run + qnn247 运行库）+ /sdcard/models/胡桃/contentvec_20480_ctx.bin
set -e
B7=/data/local/tmp/B7
Q=/data/local/tmp/qnn247
WAV_F32=$1          # 16k float32 raw（无头）
OUT=${2:-/sdcard/d2_cv20480_frames.json}
HOP=10240
WIN=20480

[ -f "$WAV_F32" ] || { echo "缺输入 $WAV_F32"; exit 1; }
cd "$B7"
mkdir -p d2in d2out
rm -rf d2out/* d2in/*

# 逐窗切出 20480 样本 fp16（ctx 的 source 输入是 fp16），写 input_list
N=$(python3 - "$WAV_F32" "$HOP" "$WIN" <<'PY'
import sys, numpy as np
src, hop, win = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
a = np.fromfile(src, np.float32)
pos, k = 0, 0
lines = []
while pos + win <= len(a):
    seg = a[pos:pos+win].astype(np.float16)
    fn = '/data/local/tmp/B7/d2in/w%03d.raw' % k
    seg.tofile(fn)
    lines.append('source:=%s' % fn.replace('/data/local/tmp/B7/', ''))
    k += 1
    pos += hop
open('/data/local/tmp/B7/d2in/list.txt','w').write('\n'.join(lines) + '\n')
print(k)
PY
)
echo "窗口数 = $N"

export ADSP_LIBRARY_PATH="$Q;/vendor/lib/rfsa/adsp;/dsp"
export LD_LIBRARY_PATH="$Q"
./bin/qnn-net-run --backend=$Q/libQnnHtp.so \
  --retrieve_context=ctx/contentvec_20480_ctx.bin \
  --input_list=d2in/list.txt --output_dir=$PWD/d2out \
  --use_native_input_files --num_inferences=$N --perf_profile=burst >/dev/null 2>&1

python3 - "$OUT" "$N" "$HOP" <<'PY'
import sys, json, os, numpy as np
out, n, hop = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
wins = []
for k in range(n):
    d = '/data/local/tmp/B7/d2out/Result_%d' % k
    raws = sorted(os.listdir(d)) if os.path.isdir(d) else []
    if not raws:
        continue
    a = np.fromfile(os.path.join(d, raws[0]), np.float32)
    a = a.reshape(-1, 768)
    wins.append({'pos': k*hop, 'shape': list(a.shape),
                 'frames': [[round(float(x), 6) for x in row] for row in a]})
json.dump({'hop': hop, 'n_frames': (len(wins[0]['frames']) if wins else 0),
           'windows': wins}, open(out, 'w'))
print('写出 %s  窗口=%d  每窗帧=%d' % (out, len(wins), (len(wins[0]['frames']) if wins else 0)))
PY

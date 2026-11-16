#!/system/bin/sh
# B3: 用 --profiling_level=basic 采集四个 HTP 图的单次耗时。
#
# 为什么必须是 basic 而不是 detailed：
#   detailed 会记录每个算子的 (cycles)，开销极大 —— 实测同一个 fromhar 图
#   basic 报 QNN(execute) p50 = 192.7 ms，detailed 报 295.6 ms（虚高 53%）。
#   detailed 的 per-op 数值还是 DSP 周期数，不能当时间用。
#
# 输出：/sdcard/bp_<graph>.log（二进制，用 tools/audit_qnn_prof.py 解析）
set -e
B7=/data/local/tmp/B7
Q=/data/local/tmp/qnn247
[ -d "$B7" ] || { echo "缺 $B7"; exit 1; }
cd "$B7"
export ADSP_LIBRARY_PATH="$Q;/vendor/lib/rfsa/adsp;/dsp"
export LD_LIBRARY_PATH="$Q"

run() {
  rm -rf "bp_$1"
  ./bin/qnn-net-run --backend=$Q/libQnnHtp.so --retrieve_context="$2" \
    --input_list="$3" --output_dir="$PWD/bp_$1" --use_native_input_files \
    --num_inferences=9 --perf_profile=burst --profiling_level=basic >/dev/null 2>&1
  cp "bp_$1/qnn-profiling-data_0.log" "/sdcard/bp_$1.log"
  echo "  $1 -> /sdcard/bp_$1.log"
}

run hub ctx/hubert_mix_def_t4800.bin  input_hub/input_list.txt
run rmv ctx/rmvpe_fp32_64.bin.bin     input_rmv/input_list.txt
run cv  ctx/contentvec_20480_ctx.bin  input_cv/il2.txt
run fh  ctx/hutao_fromhar_fp32_ctx.bin input_fromhar/input_list.txt

echo
echo "解析（在 proot 里跑）：python3 tools/audit_qnn_prof.py /sdcard/bp_<g>.log"

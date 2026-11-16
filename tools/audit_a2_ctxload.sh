#!/system/bin/sh
# A2: 在 App 的运行库组合下逐个加载 4 个 ctx，报告 rc 与耗时。
cd /data/local/tmp/B7 || exit 1
Q=/data/local/tmp/qnn247
export ADSP_LIBRARY_PATH="$Q;/vendor/lib/rfsa/adsp;/dsp"
export LD_LIBRARY_PATH="$Q"
for spec in \
  "hubert_mix_def_t4800.bin:input_hub/input_list.txt" \
  "rmvpe_fp32_64.bin.bin:input_rmv/input_list.txt" \
  "contentvec_20480_ctx.bin:input_cv/il2.txt" \
  "hutao_fromhar_fp32_ctx.bin:input_fromhar/input_list.txt" ; do
  C="ctx/$(echo $spec | cut -d: -f1)"
  I="$(echo $spec | cut -d: -f2)"
  T0=$(date +%s%N)
  OUT=$(./bin/qnn-net-run --backend=$Q/libQnnHtp.so --retrieve_context="$C" \
        --input_list="$I" --output_dir=$PWD/ldtmp --use_native_input_files \
        --num_inferences=1 --perf_profile=burst 2>&1)
  RC=$?
  T1=$(date +%s%N)
  ERR=$(echo "$OUT" | grep -iE "failure|error|could not|invalid" | head -2 | tr '\n' ' ')
  echo "$(basename $C)  rc=$RC  load_ms=$(( (T1-T0)/1000000 ))  ${ERR:-OK}"
done

#!/bin/sh
# 牢大 ctx 部署：校验 → 解压 → 放置 → 真机 HTP 自检 → 报告
# 用法: 在手机 root shell 下 sh tools/deploy_kobe_ctx.sh <zip路径>
set -e
ZIP="$1"
EXPECT_SHA="3ebe84615f3a4b97e8af39223154ff8829c4dff47436c5caed3016aa475e2a69"
EXPECT_BIN_SHA="edb35aab2cc9bec934b8a7d33d37895fbe05577adcad3d87db32257c9c408cc2"
[ -f "$ZIP" ] || { echo "用法: $0 <kobe_fromhar_fp32_ctx_v79.zip 路径>"; exit 1; }
WORK=/data/local/tmp/kobe_ctx
mkdir -p $WORK; rm -rf $WORK/*; cd $WORK
cp "$ZIP" ctx.zip
ACT=$(sha256sum ctx.zip | cut -d' ' -f1)
[ "$ACT" = "$EXPECT_SHA" ] || { echo "❌ zip SHA 不匹配: $ACT"; exit 1; }
echo "✅ zip SHA-256 匹配"
# 解压（zip 内含 verify/）
unzip -o ctx.zip >/dev/null
BSHA=$(sha256sum hutao_fromhar_fp32_ctx.bin | cut -d' ' -f1)
[ "$BSHA" = "$EXPECT_BIN_SHA" ] || { echo "❌ bin SHA 不匹配: $BSHA"; exit 1; }
echo "✅ ctx bin SHA-256 匹配"
cp hutao_fromhar_fp32_ctx.bin /sdcard/models/牢大/models/hutao_fromhar_fp32_ctx.bin
echo "✅ 已放置 /sdcard/models/牢大/models/"
# 真机 HTP 自检（用包内 verify/ 输入）
if [ -f verify/input_list_phone.txt ]; then
  /data/local/tmp/B7/bin/qnn-net-run --backend /data/local/tmp/B7/lib/libQnnHtp.so \
    --retrieve_context $WORK/hutao_fromhar_fp32_ctx.bin \
    --input_list verify/input_list_phone.txt --output_dir $WORK/out && echo "✅ qnn-net-run HTP 自检通过" \
    || echo "⚠ qnn-net-run 自检未通过（ctx 可能与设备运行库不兼容）"
  ls -la $WORK/out 2>/dev/null | head -3
fi
echo "== 部署完成。下一步: 副屏启动牢大 → 日志应见 gen = HTP(fromhar) + ORT(sgen) upp=480 =="

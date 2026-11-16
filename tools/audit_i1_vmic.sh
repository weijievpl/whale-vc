#!/data/data/com.termux/files/usr/bin/bash
# 【v223.3 / I1】注入通道覆盖能力取证（只读）
#
# 用途：在**注入通道正在运行**的时刻抓一份 audio_policy dump，用来看
#   ① RVC 的 AudioMix 到底注册了哪几条（preset 6/7/9/5/10）；
#   ② 录音端实际选到了哪个输入设备（primary_in / voip_record / voice_rx / telephony_tx）。
#
# 为什么要卡时机：audio_policy 的 "Audio Policy Mix:" 段只在有注册时才有内容，
# 注入没跑时这一段是空的（实测见 docs/audit_evidence/q10_audio_policy_dump.txt 第 2226 行）。
#
# 用法（用户操作）：
#   1. 打开 RVC → 声卡页 → 启用注入通道（并保持页面不退出）
#   2. 在 Termux / root shell 执行： bash tools/audit_i1_vmic.sh
#   3. 把输出的三条命令结果贴回来，或直接把 /sdcard/RVC_UI_Audit/i1_* 发出来
set -u
OUT=/sdcard/RVC_UI_Audit
mkdir -p "$OUT" 2>/dev/null || true

echo "== 1. 注入 helper 是否在跑 =="
su -c 'ps -A -o PID,USER,NAME,ARGS 2>/dev/null | grep -E "app_process|VmicInject" | grep -v grep' \
    | tee "$OUT/i1_helper_ps.txt"

echo
echo "== 2. Audio Policy Mix（注入运行时才有内容） =="
su -c 'dumpsys media.audio_policy 2>/dev/null' > "$OUT/i1_audio_policy_full.txt"
sed -n '/Audio Policy Mix:/,/^Policy Engine dump:/p' "$OUT/i1_audio_policy_full.txt" \
    | tee "$OUT/i1_audio_policy_mix.txt"

echo
echo "== 3. 当前活跃录音（谁在录、用什么 source/设备） =="
su -c 'dumpsys media.audio_flinger 2>/dev/null' \
    | sed -n '/Input thread/,/^$/p' | tee "$OUT/i1_audio_flinger_input.txt" | head -60

echo
echo "== 4. helper 自己的日志（presets / excludeMixRule / tracks） =="
su -c 'cat /data/data/com.rvc.app/files/vmic_diag.log 2>/dev/null' | tail -20 \
    | tee "$OUT/i1_vmic_diag_tail.txt"

echo
echo "完成。文件在 $OUT/i1_*.txt"
echo "关键看第 2 节是否为 空：空 = mix 压根没注册（preset 匹配失败）。"

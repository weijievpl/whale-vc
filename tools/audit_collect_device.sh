#!/system/bin/sh
# Read-only device evidence collector for backend audit.
# Must run as the app uid (su 10347 -c "sh this.sh <outdir>") so that
# /data/data/com.rvc.app/files is readable (mode 0700, owner u0_a347).
OUT="$1"
F=/data/data/com.rvc.app/files
mkdir -p "$OUT" 2>/dev/null

{
  echo '== identity =='
  getprop ro.product.model; getprop ro.soc.model; getprop ro.build.version.sdk
  echo
  echo '== app files =='
  ls -l "$F"
  echo
  echo '== rvc_status.json =='
  cat "$F/rvc_status.json"
  echo
  echo '== rvc_selftest.txt =='
  cat "$F/rvc_selftest.txt"
  echo
  echo '== presets dir =='
  ls -l "$F/presets"
  for p in "$F"/presets/*; do
    [ -f "$p" ] || continue
    echo "-- $p"
    cat "$p"
  done
  echo
  echo '== roles dir =='
  ls -l "$F/roles"
  echo
  echo '== rvc_py.log summary lines =='
  grep -nE '\[diag\]|执行路径|mode=|init |丢帧|警告' "$F/rvc_py.log" | head -60
  echo
  echo '== rvc_py.log first 24 lines =='
  head -24 "$F/rvc_py.log"
  echo
  echo '== rvc_debug.log first 60 lines =='
  head -60 "$F/rvc_debug.log"
  echo
  echo '== exit_info.txt =='
  cat "$F/exit_info.txt"
  echo
  echo '== lifecycle_timeline.txt =='
  cat "$F/lifecycle_timeline.txt"
  echo
  echo '== vmic_diag.log =='
  cat "$F/vmic_diag.log"
  echo
  echo '== ui_audit tour listing =='
  ls -l "$F/ui_audit/tour" 2>/dev/null | head -50
} > "$F/backend_evidence_tmp.txt" 2>&1

echo "written: $F/backend_evidence_tmp.txt"
wc -l "$F/backend_evidence_tmp.txt" 2>/dev/null

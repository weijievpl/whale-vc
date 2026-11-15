#!/system/bin/sh
# Read-only Android snapshot; run as root with one output-directory argument.
set -u
OUT="$1"
mkdir -p "$OUT"
{
 echo '## identity'; getprop ro.product.model; getprop ro.product.device; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.soc.model; getprop ro.board.platform
 echo '## battery'; dumpsys battery 2>&1
 echo '## thermal'; dumpsys thermalservice 2>&1
 echo '## cpu policy'; for p in /sys/devices/system/cpu/cpufreq/policy*; do echo "-- $p"; cat "$p/scaling_cur_freq" "$p/scaling_max_freq" "$p/scaling_min_freq" 2>&1; done
 echo '## app memory/process'; pidof com.rvc.app || true; dumpsys meminfo com.rvc.app 2>&1 | head -160
 echo '## audio'; dumpsys media.audio_flinger 2>&1 | head -180
 echo '## exit diagnostics'; for f in /sdcard/RVC_UI_Audit/exit_info.txt /sdcard/RVC_UI_Audit/last_crash.txt /sdcard/RVC_UI_Audit/lifecycle_timeline.txt; do echo "-- $f"; [ -r "$f" ] && cat "$f" || echo MISSING; done
} > "$OUT/device_snapshot.txt" 2>&1

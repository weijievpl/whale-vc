#!/usr/bin/env bash
# Read-only baseline collector for backend audit.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
OUT=docs/audit_evidence
mkdir -p "$OUT"
{
  echo '== toolchain =='
  sed -n '1,180p' android/build.gradle.kts
  sed -n '1,160p' android/app/build.gradle.kts
  echo '== gradle properties =='; cat android/gradle.properties
  echo '== sdk/local properties =='; sed -n '1,80p' android/local.properties 2>/dev/null || true
  echo '== tool versions =='
  "${JAVA_HOME:-/home/coomi/toolchains/temurin-17}/bin/java" -version 2>&1 || java -version 2>&1
  ./android/gradlew --version 2>&1 || true
  echo '== aapt2 =='; /home/coomi/toolchains/qemu-user/aapt2-override/aapt2 version 2>&1 || true
  echo '== native unique source =='
  find android/app/src/main/jniLibs -type f -name '*.so' -printf '%s\t%p\n' | sort -nr
} > "$OUT/q1_build_chain.txt"

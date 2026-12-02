#!/data/user/0/com.agy/files/usr/bin/bash
set -e
export JAVA_HOME="/data/user/0/com.agy/files/usr/lib/jvm/java-21-openjdk"
export PATH="$JAVA_HOME/bin:$PATH"
export TMPDIR="/data/user/0/com.agy/files/usr/tmp"
mkdir -p "$TMPDIR"
export ANDROID_HOME="/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android-env/android-sdk"
export ANDROID_USER_HOME="/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android-env/android-home"
mkdir -p "$ANDROID_USER_HOME"
export GRADLE_USER_HOME="/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android-env/gradle-home"
export RVC_BUILD_PYTHON="/data/user/0/com.agy/files/usr/bin/python3"
export GRADLE_OPTS="-Djava.io.tmpdir=$TMPDIR"
GRADLE="/data/user/0/com.agy/files/.gemini/antigravity-app/scratch/android-env/gradle-8.14.4/bin/gradle"

cd /data/user/0/com.agy/files/.gemini/antigravity-app/scratch/whale-vc/android
sh "$GRADLE" :app:assembleDesignDebug \
  -I /data/user/0/com.agy/files/.gemini/antigravity-app/brain/ea9f2614-7151-42c8-83b4-7b99cc9e71d6/scratch/local_init.gradle \
  --no-daemon --max-workers=2 \
  -Djava.io.tmpdir="$TMPDIR" \
  -Dorg.gradle.java.home="$JAVA_HOME" \
  -Dorg.gradle.jvmargs="-Xmx3g -Dfile.encoding=UTF-8 -Djava.io.tmpdir=$TMPDIR" \
  -Pandroid.aapt2FromMavenOverride="/data/user/0/com.agy/files/usr/bin/aapt2" \
  "$@"

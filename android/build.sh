#!/usr/bin/env bash
# Reproducible build without Gradle: aapt2 + javac + d8 + zipalign + apksigner.
# Usage: ./build.sh [lite|full|both]   (default: both)
# Toolchain/deps are downloaded into ~/workspace/tools (override with FP_TOOLS).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
TOOLS="${FP_TOOLS:-$HOME/workspace/tools}"
JDK="$TOOLS/jdk17"
SDK="$TOOLS/android-sdk"
DEPS="$TOOLS/deps"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"
export _JAVA_OPTIONS="-Xmx512m"
mkdir -p "$TOOLS" "$DEPS" "$ROOT/build"

dl() { # url dest
  if [ ! -s "$2" ]; then echo ">> download $2"; curl -fL --retry 3 -o "$2" "$1"; fi
}

# ---- toolchain ----
if [ ! -x "$JDK/bin/javac" ]; then
  dl "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" "$TOOLS/jdk17.tar.gz"
  mkdir -p "$JDK" && tar -xzf "$TOOLS/jdk17.tar.gz" -C "$JDK" --strip-components=1
fi
if [ ! -f "$ANDROID_JAR" ]; then
  dl "https://dl.google.com/android/repository/platform-36_r02.zip" "$TOOLS/platform-36.zip"
  mkdir -p "$SDK/platforms" /tmp/fp-plat36
  unzip -q -o "$TOOLS/platform-36.zip" -d /tmp/fp-plat36
  cp -r /tmp/fp-plat36/android-36 "$SDK/platforms/"
fi
if [ ! -x "$BT/aapt2" ]; then
  dl "https://dl.google.com/android/repository/build-tools_r36_linux.zip" "$TOOLS/build-tools-36.zip"
  mkdir -p "$BT" /tmp/fp-bt36
  unzip -q -o "$TOOLS/build-tools-36.zip" -d /tmp/fp-bt36
  cp -r /tmp/fp-bt36/android-16/* "$BT/"
fi

# ---- dependencies ----
dl "https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar" "$DEPS/webkit-1.12.1.aar"
dl "https://dl.google.com/dl/android/maven2/androidx/core/core/1.1.0/core-1.1.0.aar" "$DEPS/core-1.1.0.aar"
if [ ! -f "$DEPS/webkit/classes.jar" ]; then
  mkdir -p "$DEPS/webkit" && unzip -q -o "$DEPS/webkit-1.12.1.aar" -d "$DEPS/webkit"
fi
# AndroidX WebKit references only androidx.core.util.Pair from core: ship just that class.
if [ ! -f "$DEPS/pair.jar" ]; then
  mkdir -p /tmp/fp-core && unzip -q -o "$DEPS/core-1.1.0.aar" -d /tmp/fp-core
  mkdir -p /tmp/fp-pair && cd /tmp/fp-pair
  unzip -q -o /tmp/fp-core/classes.jar "androidx/core/util/Pair.class"
  "$JDK/bin/jar" cf "$DEPS/pair.jar" androidx
  cd "$ROOT"
fi

need_libbox() {
  # sing-box libbox 1.14.10 (GPL-3.0), official singbox-android/libbox release.
  dl "https://github.com/singbox-android/libbox/releases/download/1.14.10/libbox.aar" "$DEPS/libbox-1.14.10.aar"
  echo "31151e3600f6a5844d50cde7b8e5c0b45a45aa0cb4592532898f23f76b0b2326  $DEPS/libbox-1.14.10.aar" | sha256sum -c -
  if [ ! -f "$DEPS/libbox/classes.jar" ]; then
    mkdir -p "$DEPS/libbox"
    unzip -q -o "$DEPS/libbox-1.14.10.aar" "classes.jar" "jni/arm64-v8a/libbox.so" -d "$DEPS/libbox"
  fi
}

# ---- signing key: must be the original keystore, never auto-generate ----
# Auto-generating a fresh key changes the certificate and breaks
# overwrite-install (signature conflict) for existing users.
if [ ! -f "$ROOT/debug.keystore" ]; then
  echo "error: $ROOT/debug.keystore not found." >&2
  echo "Refusing to auto-generate a new signing key: it would change the" >&2
  echo "certificate and existing installs could not upgrade in place." >&2
  echo "Restore the original debug.keystore (from private backup) and retry." >&2
  exit 1
fi

build_flavor() {
  local flavor="$1"
  echo "===== building $flavor ====="
  local out="$ROOT/build/$flavor"
  rm -rf "$out" && mkdir -p "$out/classes" "$out/dex"

  "$BT/aapt2" compile --dir "$ROOT/res" -o "$out/compiled-res.zip"
  "$BT/aapt2" link -o "$out/unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "$ROOT/AndroidManifest.xml" "$out/compiled-res.zip"

  local cp="$DEPS/webkit/classes.jar"
  if [ "$flavor" = "full" ]; then
    need_libbox
    cp="$cp:$DEPS/libbox/classes.jar"
  fi
  find "$ROOT/src/main/java" "$ROOT/src/$flavor/java" -name '*.java' > "$out/sources.txt"
  # Do not mask javac failures: a broken compile must not produce an APK.
  if ! "$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 \
      -cp "$ANDROID_JAR:$cp" \
      -d "$out/classes" @"$out/sources.txt" >"$out/javac.log" 2>&1; then
    grep -v "bootstrap class path" "$out/javac.log" || true
    echo "javac failed for $flavor" >&2
    exit 1
  fi
  grep -v "bootstrap class path" "$out/javac.log" || true

  (cd "$out/classes" && "$JDK/bin/jar" cf "$out/app-classes.jar" .)
  local dex_inputs=("$out/app-classes.jar" "$DEPS/webkit/classes.jar" "$DEPS/pair.jar")
  if [ "$flavor" = "full" ]; then dex_inputs+=("$DEPS/libbox/classes.jar"); fi
  "$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
    --output "$out/dex" "${dex_inputs[@]}"

  (cd "$out/dex" && zip -q -9 "$out/unsigned.apk" classes*.dex)
  if [ "$flavor" = "full" ]; then
    # arm64-v8a only (target device: OnePlus Ace 2 Pro). .so is already stripped.
    mkdir -p "$out/lib/arm64-v8a"
    cp "$DEPS/libbox/jni/arm64-v8a/libbox.so" "$out/lib/arm64-v8a/"
    (cd "$out" && zip -q -9 unsigned.apk lib/arm64-v8a/libbox.so)
  fi

  "$BT/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
  "$BT/apksigner" sign --ks "$ROOT/debug.keystore" \
    --ks-pass pass:android --key-pass pass:android \
    --out "$ROOT/build/fpbrowser-$flavor.apk" "$out/aligned.apk"
  "$BT/apksigner" verify "$ROOT/build/fpbrowser-$flavor.apk"
  ls -lh "$ROOT/build/fpbrowser-$flavor.apk"
}

case "${1:-both}" in
  lite) build_flavor lite ;;
  full) build_flavor full ;;
  both) build_flavor lite; build_flavor full ;;
  *) echo "usage: $0 [lite|full|both]"; exit 1 ;;
esac
echo "done."

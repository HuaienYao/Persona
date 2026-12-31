#!/usr/bin/env bash
# Desktop-JVM tests for the pure-Java core (no Android runtime needed).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TOOLS="${FP_TOOLS:-$HOME/workspace/tools}"
JDK="$TOOLS/jdk17"
JSON_JAR="$TOOLS/deps/json-20240303.jar"
if [ ! -f "$JSON_JAR" ]; then
  mkdir -p "$TOOLS/deps"
  curl -fsSL -o "$JSON_JAR" https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
fi
OUT="$(mktemp -d)"
SRC="$ROOT/src/main/java/com/hirosi/fpbrowser"
"$JDK/bin/javac" -encoding UTF-8 -cp "$JSON_JAR" -d "$OUT" \
  "$SRC/Env.java" "$SRC/NodeParser.java" "$SRC/SyncCrypto.java" \
  "$SRC/SyncFormat.java" "$SRC/FingerprintScript.java" "$SRC/LocalProxy.java" \
  "$SRC/SelfCheck.java" "$SRC/AccountLogic.java" "$SRC/GroupChat.java" \
  "$SRC/CloudSync.java" "$SRC/CookieImport.java" "$SRC/IpQuality.java" \
  "$SRC/ProxyPool.java" "$SRC/PoolHealth.java" "$SRC/Appearance.java" "$SRC/LaunchAnimLogic.java" "$SRC/UpdateCheck.java" "$SRC/Strings.java" "$ROOT/tests/TestMain.java"
"$JDK/bin/java" -cp "$OUT:$JSON_JAR" TestMain "${1:-$ROOT/tests/cross-sample}"

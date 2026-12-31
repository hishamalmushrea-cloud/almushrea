#!/usr/bin/env bash
# Compiles the pure-Kotlin core engine + its test harness and runs the full suite.
# Exit code is non-zero if compilation or any test fails. No network is used by the
# tests themselves; everything runs in fresh temp directories.
set -euo pipefail
cd "$(dirname "$0")/.."

if [ -f .toolchain/env.sh ]; then
  # shellcheck disable=SC1091
  set -a; . ./.toolchain/env.sh; set +a
fi

KOTLINC="${KOTLINC:-$(command -v kotlinc || true)}"
if [ -z "$KOTLINC" ]; then
  echo "kotlinc not found. Run scripts/setup-toolchain.sh first." >&2
  exit 1
fi
if ! command -v java >/dev/null 2>&1; then
  echo "java not found (set JAVA_HOME or run scripts/setup-toolchain.sh)." >&2
  exit 1
fi

BUILD_DIR="${BUILD_DIR:-.toolchain/build}"
mkdir -p "$BUILD_DIR"
find core-engine/src/main/kotlin core-engine/src/test/kotlin -name '*.kt' > "$BUILD_DIR/sources.txt"

echo "Compiling core-engine + tests ..."
"$KOTLINC" @"$BUILD_DIR/sources.txt" -include-runtime -d "$BUILD_DIR/selfdev-tests.jar"

echo "Running tests ..."
java -cp "$BUILD_DIR/selfdev-tests.jar" com.almushrea.selfdev.CoreTestsKt

if [ "${1:-}" = "demo" ]; then
  echo
  echo "=== Live demo: two real processes (develop -> restart -> still active) ==="
  DEMO_ROOT="$(mktemp -d)/root"
  DEMO_WS="$(mktemp -d)/ws"
  export LANG=C.UTF-8 LC_ALL=C.UTF-8
  java -cp "$BUILD_DIR/selfdev-tests.jar" com.almushrea.selfdev.host.CliHost agent "$DEMO_ROOT" "$DEMO_WS" \
    "أضف مدير ملفات متقدماً، مع إمكانية البحث والفرز والنسخ والنقل"
  java -cp "$BUILD_DIR/selfdev-tests.jar" com.almushrea.selfdev.host.CliHost agent "$DEMO_ROOT" "$DEMO_WS" \
    "أضف آلة حاسبة بسيطة"
  java -cp "$BUILD_DIR/selfdev-tests.jar" com.almushrea.selfdev.host.CliHost agent "$DEMO_ROOT" "$DEMO_WS" \
    "add a quick notes tool"
  echo "--- simulated app restart (new JVM process, no reinstall) ---"
  java -cp "$BUILD_DIR/selfdev-tests.jar" com.almushrea.selfdev.host.CliHost boot "$DEMO_ROOT"
fi

#!/usr/bin/env bash
# Provisions a JDK + Kotlin compiler into .toolchain/ when the host has neither
# (e.g. the restricted sandbox used to develop this repo, where only
# github.com / registry.npmjs.org / pypi.org are reachable).
# On a normal dev machine with java + kotlinc installed this script is unnecessary.
set -euo pipefail
cd "$(dirname "$0")/.."
TC="$PWD/.toolchain"
mkdir -p "$TC"

if command -v java >/dev/null 2>&1 && command -v kotlinc >/dev/null 2>&1; then
  echo "System java/kotlinc found; nothing to provision. Run scripts/run-core-tests.sh."
  exit 0
fi

echo "Provisioning JDK (jdk4py wheel from PyPI) ..."
python3 -m pip install --quiet --target "$TC/jdk4py_pkg" jdk4py

echo "Provisioning Kotlin compiler (kotlin-compiler npm package) ..."
mkdir -p "$TC/npm" && cd "$TC/npm"
if [ ! -f kotlin-compiler-*.tgz ]; then npm pack kotlin-compiler@2.5.0 >/dev/null; fi
tar xzf kotlin-compiler-*.tgz
rm -rf "$TC/kotlin" && mv package "$TC/kotlin"
cd - >/dev/null

cat > "$TC/env.sh" <<EOF
export JAVA_HOME="$TC/jdk4py_pkg/jdk4py/java-runtime"
export PATH="\$JAVA_HOME/bin:$TC/kotlin/bin:\$PATH"
EOF
echo "Done. Usage:  source .toolchain/env.sh && scripts/run-core-tests.sh"

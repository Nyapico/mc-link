#!/usr/bin/env bash
# JUnit/Bukkit/DBなし。SnakeYAMLだけを使い、純粋クラスのmain試験を実行する。
set -e
ROOT="$(cd "$(dirname "$0")" && pwd)"
SRC="$ROOT/domlink/src/main/java"
TEST="$ROOT/domlink/src/test/java"
OUT="$ROOT/build/test-$$"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT"
YAML="${SNAKEYAML_JAR:-/opt/minecraft/libraries/org/yaml/snakeyaml/2.2/snakeyaml-2.2.jar}"
[ -f "$YAML" ] || { echo "SnakeYAML 2.xが必要です。SNAKEYAML_JARを指定してください" >&2; exit 1; }
PURE=("$SRC"/domlink/core/*.java "$SRC"/domlink/ops/Json.java "$SRC"/domlink/ops/OpsCommandLine.java "$TEST"/domlink/PureTests.java)
javac -nowarn -encoding UTF-8 --release 21 -cp "$YAML" -d "$OUT" "${PURE[@]}"
java -cp "$OUT:$YAML" domlink.PureTests

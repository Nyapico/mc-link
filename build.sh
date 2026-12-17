#!/usr/bin/env bash
# DomLink のビルド（Gradle 不使用。purpur-api / paper-api に対して直接コンパイルする）
#
#   bash build.sh
#   出力: dist/domlink-<version>.jar
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
MODULE="$ROOT/domlink"
SRC="$MODULE/src/main/java"
RES="$MODULE/src/main/resources"
OUT="$ROOT/build"
DIST="$ROOT/dist"

VERSION="$(grep -E '^version:' "$RES/plugin.yml" | head -1 | tr -d '\r' | awk '{print $2}')"
[ -n "$VERSION" ] || { echo "plugin.yml から version を読めませんでした" >&2; exit 1; }

CP=""
add_dir() {
  [ -d "$1" ] || return 0
  for j in "$1"/*.jar; do
    [ -e "$j" ] || continue
    CP="$CP:$j"
  done
}
add_file() { [ -e "$1" ] && CP="$CP:$1"; return 0; }

add_file "/opt/minecraft/libraries/org/purpurmc/purpur/purpur-api/1.21.8-R0.1-SNAPSHOT/purpur-api-1.21.8-R0.1-SNAPSHOT.jar"
add_dir "${LIBS:-}"
add_dir "$ROOT/libs"
# Purpur APIを優先する。上記パスが無ければLIBSのPaper/Purpur APIを使う。
# adventure などは NationSystem/libs または LIBS から受け取る
add_dir "$ROOT/../NationSystem/libs"
# guava は NationSystem/libs に無い。Material の型注釈の解決に要るので、
# サーバーが自分で落としている版を使う。
add_file "/opt/minecraft/libraries/com/google/guava/guava/33.3.1-jre/guava-33.3.1-jre.jar"
add_file "${SNAKEYAML_JAR:-/opt/minecraft/libraries/org/yaml/snakeyaml/2.2/snakeyaml-2.2.jar}"

CP="${CP#:}"
[ -n "$CP" ] || { echo "依存 jar が見つかりません。LIBS を指定してください" >&2; exit 1; }

case "$CP" in
  *purpur-api*|*paper-api*) ;;
  *) echo "サーバー API が見つかりません" >&2; exit 1 ;;
esac

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$DIST"

echo "== version: $VERSION"
find "$SRC" -name '*.java' | sort > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

cp -r "$RES/." "$OUT/classes/"
JAR="$DIST/domlink-$VERSION.jar"
rm -f "$JAR"
(cd "$OUT/classes" && jar --create --file "$JAR" .)

echo "== built: $JAR"
echo "OK"

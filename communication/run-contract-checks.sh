#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT HUP INT TERM
find "$ROOT/src/main/java" "$ROOT/src/test/java" -name '*.java' -print > "$OUT/sources"
javac -source 8 -target 8 -encoding UTF-8 -Xlint:-options -d "$OUT/classes" @"$OUT/sources"
java -ea -cp "$OUT/classes" dev.wearos.communication.ContractChecks

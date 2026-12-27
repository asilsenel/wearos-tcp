#!/bin/sh
# Compiles the app classes that must stay free of Android types and runs every app check on the JVM.
set -eu

repo_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/wearos-mode-checks.XXXXXX")
cleanup() {
  case "$tmp_dir" in */wearos-mode-checks.*) rm -rf -- "$tmp_dir" ;; esac
}
trap cleanup EXIT HUP INT TERM

cd "$repo_dir"
{
  find communication/src/main/java app/src/test/java -name '*.java' -print
  printf 'app/src/main/java/asilsenel/example/app/%s.java\n' CommunicationMode PeerConnection
} > "$tmp_dir/sources"
deps=$(sh communication/check-classpath.sh)
javac -cp "$deps" --release 8 -encoding UTF-8 -Xlint:all -d "$tmp_dir/classes" @"$tmp_dir/sources"

for source in app/src/test/java/asilsenel/example/app/*Checks.java; do
  suite=$(basename "$source" .java)
  java -ea -cp "$deps:$tmp_dir/classes" "asilsenel.example.app.$suite"
  printf '%s: PASS\n' "$suite"
done

#!/bin/sh
set -eu

repo_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/wearos-mode-checks.XXXXXX")
cleanup() {
  case "$tmp_dir" in */wearos-mode-checks.*) rm -rf -- "$tmp_dir" ;; esac
}
trap cleanup EXIT HUP INT TERM

javac --release 8 -Xlint:all -d "$tmp_dir/classes" \
  "$repo_dir/app/src/main/java/asilsenel/example/app/CommunicationMode.java" \
  "$repo_dir/app/src/test/java/asilsenel/example/app/CommunicationModeChecks.java" \
  "$repo_dir/communication/src/main/java/dev/wearos/communication/CommunicationConfiguration.java" \
  "$repo_dir/communication/src/main/java/dev/wearos/communication/CommunicationPolicy.java" \
  "$repo_dir/communication/src/main/java/dev/wearos/communication/MonotonicClock.java"

java -ea -cp "$tmp_dir/classes" asilsenel.example.app.CommunicationModeChecks
printf '%s\n' 'CommunicationModeChecks: PASS'

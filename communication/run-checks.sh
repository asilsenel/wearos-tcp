#!/bin/sh
# Java 8 API compilation and executable unit/loopback checks.
set -eu
module_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
check_dir=$(mktemp -d "${TMPDIR:-/tmp}/wearos-checks.XXXXXX")
cleanup() {
    case "$check_dir" in
        */wearos-checks.*) rm -rf -- "$check_dir" ;;
    esac
}
trap cleanup EXIT HUP INT TERM
cd "$module_dir"
find src/main/java src/test/java -name '*.java' -print | sort > "$check_dir/sources"
deps=$(sh ./check-classpath.sh)
javac -cp "$deps" --release 8 -encoding UTF-8 -Xlint:all -d "$check_dir/classes" @"$check_dir/sources"
find src/test/java -name '*Checks.java' -print | sort > "$check_dir/checks"
suite_count=0
while IFS= read -r source; do
    test_class=${source#src/test/java/}
    test_class=$(printf '%s' "${test_class%.java}" | tr / .)
    printf 'RUN %s\n' "$test_class"
    java -ea -cp "$deps:$check_dir/classes" "$test_class"
    suite_count=$((suite_count + 1))
done < "$check_dir/checks"
test "$suite_count" -gt 0
printf 'PASS: %s executable check suites\n' "$suite_count"

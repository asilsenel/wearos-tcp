#!/bin/sh
# Standalone JDK checks use the same Maven artifacts as Gradle, without an Android SDK.
set -eu
version=1.87
dir=${XDG_CACHE_HOME:-$HOME/.cache}/wearos-tcp/bc-$version
mkdir -p "$dir"
artifact() {
    name=$1-jdk18on
    file=$name-$version.jar
    verify() { printf '%s  %s\n' "$2" "$1" | shasum -a 256 -c - >/dev/null; }
    if ! test -f "$dir/$file" || ! verify "$dir/$file" "$2"; then
        tmp=$(mktemp "$dir/download.XXXXXX")
        trap 'rm -f "$tmp"' EXIT
        curl --retry 3 -fsS "https://repo.maven.apache.org/maven2/org/bouncycastle/$name/$version/$file" -o "$tmp"
        verify "$tmp" "$2"
        mv "$tmp" "$dir/$file"
        trap - EXIT
    fi
    cp_list=${cp_list:+$cp_list:}$dir/$file
}
artifact bcprov 12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa
artifact bcutil af46dd381553fdc466cd0c18f8bf2144c7dbcb7337eee3e16cab15e96613ddf0
artifact bctls 63319e1721859d4c97b11489457aae7823a4f88d70e49ac92058ebae04183ec7
printf '%s\n' "$cp_list"

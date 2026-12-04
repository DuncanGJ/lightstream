#!/bin/sh
# Self-check for bump-version.sh. Run: scripts/test-bump-version.sh
set -eu
here=$(dirname "$0")
toml=$(mktemp)
trap 'rm -f "$toml"' EXIT

expect() { # <bump> <start name> <start code> <want name> <want code>
    printf '[tool]\nid = "x.y"\nversionCode = %s\nversionName = "%s"\nlabel = "keep me"\n' "$3" "$2" > "$toml"
    LIGHTTOOL_TOML="$toml" "$here/bump-version.sh" "$1" > /dev/null
    grep -qx "versionName = \"$4\"" "$toml" || { echo "FAIL $1: versionName"; cat "$toml"; exit 1; }
    grep -qx "versionCode = $5" "$toml" || { echo "FAIL $1: versionCode"; cat "$toml"; exit 1; }
    grep -qx 'label = "keep me"' "$toml" || { echo "FAIL $1: other lines changed"; exit 1; }
}

expect patch 0.3.2 7 0.3.3 8
expect minor 0.3.2 7 0.4.0 8
expect major 0.3.2 7 1.0.0 8
expect patch 0.9.9 99 0.9.10 100

printf '[tool]\nversionName = "1.0"\nversionCode = 1\n' > "$toml"
if LIGHTTOOL_TOML="$toml" "$here/bump-version.sh" patch 2> /dev/null; then
    echo "FAIL: accepted a versionName that is not major.minor.patch"; exit 1
fi
echo ok

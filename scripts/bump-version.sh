#!/bin/sh
# Bump LightStream's version in tool/lighttool.toml, or tag the current one.
#
#   scripts/bump-version.sh patch|minor|major   raise versionName, add 1 to versionCode
#   scripts/bump-version.sh tag                 create the tag lightstream-v<versionName> at HEAD
#
# versionCode must rise on every published build (ADR-0004). The release workflow
# fails unless the pushed tag equals lightstream-v<versionName>.
set -eu

toml="${LIGHTTOOL_TOML:-$(dirname "$0")/../tool/lighttool.toml}"

name=$(sed -n 's/^versionName *= *"\([0-9]*\.[0-9]*\.[0-9]*\)" *$/\1/p' "$toml")
code=$(sed -n 's/^versionCode *= *\([0-9]*\) *$/\1/p' "$toml")
if [ -z "$name" ] || [ -z "$code" ]; then
    echo "Cannot read versionName (major.minor.patch) and versionCode from $toml" >&2
    exit 1
fi

major=${name%%.*}
rest=${name#*.}
minor=${rest%%.*}
patch=${rest#*.}

case "${1:-}" in
    patch) patch=$((patch + 1)) ;;
    minor) minor=$((minor + 1)); patch=0 ;;
    major) major=$((major + 1)); minor=0; patch=0 ;;
    tag)
        git tag "lightstream-v$name"
        echo "Tagged lightstream-v$name. To publish: git push origin lightstream-v$name"
        exit 0
        ;;
    *)
        echo "usage: $0 patch|minor|major|tag" >&2
        exit 2
        ;;
esac

new_name="$major.$minor.$patch"
new_code=$((code + 1))

tmp="$toml.tmp"
sed -e "s/^versionName *= *\"$name\" *$/versionName = \"$new_name\"/" \
    -e "s/^versionCode *= *$code *$/versionCode = $new_code/" "$toml" > "$tmp"
mv "$tmp" "$toml"

echo "$name (vc$code) -> $new_name (vc$new_code)"

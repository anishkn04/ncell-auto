#!/usr/bin/env bash
# Validate before using a tag as a filename or Gradle argument.
set -euo pipefail
base=$(sed -n 's/^ncell\.version=//p' gradle.properties)
floor=$(sed -n 's/^ncell\.revision=//p' gradle.properties)
tag=${1:?expected a release tag}
latest=${2:?expected the previous release tag}
pattern='^v([0-9]+\.[0-9]+\.[0-9]+)-auto\.([1-9][0-9]{0,9})$'
[[ $latest =~ $pattern ]] || { echo "Unrecognized previous release" >&2; exit 1; }
prior=${BASH_REMATCH[2]}
[[ $tag =~ $pattern && ${BASH_REMATCH[1]} == "$base" ]] || {
    echo "Expected v$base-auto.N" >&2; exit 1;
}
revision=${BASH_REMATCH[2]}
if (( revision <= prior || revision < floor || revision > 2099989898 )); then
    echo "Revision must exceed $prior and produce a valid Android version code" >&2
    exit 1
fi
echo "$revision"

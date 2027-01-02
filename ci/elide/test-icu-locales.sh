#!/usr/bin/env bash
# Pass the Bazel TRUFFLE_ICU4J.jar and optionally TRUFFLE_XZ.jar for native checks.
set -euo pipefail
icu=$(realpath "${1:?Pass TRUFFLE_ICU4J.jar}")
xz=${2:+$(realpath "$2")}
test_source=$(dirname "$0")/LocaleAvailabilityCheck.java
work=$(mktemp -d)
trap 'rm -r -- "$work"' EXIT
javac -cp "$icu" -d "$work" "$test_source"
cd "$work"
cp "$icu" full.jar
cp "$icu" trimmed.jar
chmod u+w trimmed.jar
zip -qd trimmed.jar '*/icudata/af.res' '*/icudata/ar.res' '*/icudata/tr.res' \
    '*/icudata/af_*.res' '*/icudata/ar_*.res' '*/icudata/tr_*.res'
cp trimmed.jar missing.jar
zip -qd missing.jar '*/icudata/plurals.res' '*/icudata/brkitr/word.brk'
for variant in full trimmed missing; do
    java -cp ".:$variant.jar" LocaleAvailabilityCheck "$variant"
    if [[ -n "$xz" ]]; then
        native-image -Ob -cp ".:$variant.jar:$xz" -o check LocaleAvailabilityCheck
        ./check "$variant"
    fi
done

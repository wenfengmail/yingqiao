#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
output=${1:?Provide an absolute asset output directory}
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}
tools="$sdk/build-tools/35.0.0"
android="$sdk/platforms/android-35/android.jar"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
commit=fb6381f5b9bb96f3fa823d899f4c32de2ec84ab3
EXPECTED_SHA=$(<server.sha256)

curl --fail --silent --show-error --location \
    "https://codeload.github.com/Genymobile/scrcpy/tar.gz/$commit" -o "$work/source.tgz"
sha() { shasum -a 256 "$1" | cut -d' ' -f1; }
[[ $(sha "$work/source.tgz") == 598ba485f764308a48ccaac3b62f9dbb108faa1b0c293194235d3e1d3c3cd4d2 ]]
tar -xzf "$work/source.tgz" -C "$work" --strip-components=1
patch --batch --fuzz=0 -d "$work" -p1 < display-event.patch

mkdir -p "$work/gen/com/genymobile/scrcpy" "$work/classes" "$work/dex"
cat > "$work/gen/com/genymobile/scrcpy/BuildConfig.java" <<'JAVA'
package com.genymobile.scrcpy;
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String VERSION_NAME = "3.3.4";
}
JAVA
src="$work/server/src/main"
while IFS= read -r -d '' aidl; do
    "$tools/aidl" -p"$sdk/platforms/android-35/framework.aidl" -I"$src/aidl" -o"$work/gen" "$aidl"
done < <(find "$src/aidl" -name '*.aidl' -print0)
cd "$work"
find server/src/main/java gen -name '*.java' | LC_ALL=C sort > sources
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" -encoding UTF-8 -source 8 -target 8 -Xlint:-options \
    -classpath "$android" -d classes @sources
find classes -name '*.class' | LC_ALL=C sort > classes.list
"$tools/d8" --release --min-api 21 --lib "$android" --output dex @classes.list
python3 - <<'PY'
from pathlib import Path
from zipfile import ZipFile, ZipInfo

with ZipFile('scrcpy-g0.jar', 'w') as out:
    out.writestr(ZipInfo('classes.dex'), Path('dex/classes.dex').read_bytes())
PY
actual=$(sha scrcpy-g0.jar)
if [[ $actual != "$EXPECTED_SHA" ]]; then
    printf 'Unexpected scrcpy server SHA-256: %s\n' "$actual" >&2
    exit 1
fi
mkdir -p "$output"
cp scrcpy-g0.jar "$output/"

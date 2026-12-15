#!/usr/bin/env bash
# Build an opt-in diagnostic agent without changing the game runtime classpath.
set -euo pipefail
source_dir=$(cd "$(dirname "$0")" && pwd)
output="$source_dir/../../build/loader-meter"
mkdir -p "$output"
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac --release 25 -d "$classes" "$source_dir/LoaderMeter.java"
printf 'Premain-Class: LoaderMeter\n' > "$output/manifest"
jar cfm "$output/loader-meter.jar" "$output/manifest" -C "$classes" .

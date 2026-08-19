#!/usr/bin/env bash
# Resolve the VLite version from the jar in vendor/ and print it on stdout.
#
# Single source of truth for build.sh and CI, so the local build and the pushed
# image can never disagree about what they are. Diagnostics go to stderr.
set -euo pipefail
cd "$(dirname "$0")"

shopt -s nullglob
jars=(vendor/*.jar)
if [ ${#jars[@]} -ne 1 ]; then
  echo "ERROR: expected exactly one VLite jar in vendor/, found ${#jars[@]}" >&2
  [ ${#jars[@]} -gt 0 ] && printf '  %s\n' "${jars[@]}" >&2
  exit 1
fi
jar="${jars[0]}"

# First line only, CRLF and surrounding whitespace stripped.
verfile() {
  unzip -p "$jar" "META-INF/resources/binaries/$1" \
    | head -1 | tr -d '\r' | awk '{$1=$1; print}'
}

# VersionService.getServerVersion() returns the encoder firmware version verbatim,
# so this is both what the UI reports and what a bulk update actually pushes.
enc=$(verfile E5x_web.ver)
dec=$(verfile D5x_web.ver)

if [ -z "$enc" ]; then
  echo "ERROR: could not read a version from E5x_web.ver in $jar" >&2
  exit 1
fi

if [ "$enc" != "$dec" ]; then
  echo "ERROR: encoder ($enc) and decoder ($dec) firmware versions differ in $jar" >&2
  echo "       refusing to guess which one the tag should claim" >&2
  exit 1
fi

# Cross-check the release filename (VLite_5K_3_19_14.jar -> 3.19.14). Catches the
# case where the wrong jar was dropped in vendor/ under the right name, or vice
# versa. Skipped if Visionary ever changes their naming.
base=$(basename "$jar")
if [[ "$base" =~ ([0-9]+)_([0-9]+)_([0-9]+)\.jar$ ]]; then
  fromname="${BASH_REMATCH[1]}.${BASH_REMATCH[2]}.${BASH_REMATCH[3]}"
  if [ "$fromname" != "$enc" ]; then
    echo "ERROR: $base is named for $fromname but carries firmware $enc" >&2
    exit 1
  fi
else
  echo "NOTE: $base does not match the VLite_5K_x_y_z.jar naming; " \
       "trusting the bundled .ver files alone" >&2
fi

# An unusable tag should fail here, not halfway through a docker push.
if ! [[ "$enc" =~ ^[A-Za-z0-9_][A-Za-z0-9._-]{0,127}$ ]]; then
  echo "ERROR: '$enc' is not a valid container image tag" >&2
  exit 1
fi

echo "jar $base -> version $enc (encoder and decoder agree)" >&2
echo "$enc"

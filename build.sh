#!/usr/bin/env bash
# Build a VLite image tagged with the firmware version it actually carries.
#
# Upgrading VLite: drop the new jar in vendor/, delete the old one, run this.
# The image tag is read out of the jar, not passed in, so the tag cannot drift
# from the firmware the image will push to your endpoints.
set -euo pipefail
cd "$(dirname "$0")"

REGISTRY="${REGISTRY:-}"                       # e.g. ghcr.io/jasonclift
PLATFORMS="${PLATFORMS:-linux/amd64,linux/arm64}"

# Single source of truth, shared with CI.
enc=$(./version.sh)

if [ -n "$REGISTRY" ]; then
  image="$REGISTRY/vlite:$enc"
  echo "building multi-arch $image for $PLATFORMS"
  docker buildx build --platform "$PLATFORMS" -t "$image" --push .
else
  image="vlite:$enc"
  echo "building $image for the local architecture (set REGISTRY= to push multi-arch)"
  docker build -t "$image" .
fi

echo
echo "built $image"
echo "next: kubectl -n vlite set image deploy/vlite vlite=$image"

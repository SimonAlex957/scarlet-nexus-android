#!/bin/sh
# Build Clean-Room Lazy JIT Android APK for Scarlet Nexus in Docker (no PC files needed at build time):
#   ./build.sh --lazy
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
IMAGE=${IMAGE:-snport-build}

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "== building Docker image $IMAGE (first run only)"
  docker build -t "$IMAGE" "$ROOT/docker"
fi

exec docker run --rm \
  -v "$ROOT":/w \
  -w /w \
  -e JOBS="${JOBS:-$(nproc 2>/dev/null || echo 8)}" \
  -e FORCE="${FORCE:-}" \
  -e SNPORT_KEYSTORE="${SNPORT_KEYSTORE:-}" \
  -e SNPORT_KEYSTORE_PASSWORD="${SNPORT_KEYSTORE_PASSWORD:-}" \
  -e SNPORT_KEY_ALIAS="${SNPORT_KEY_ALIAS:-}" \
  -e SNPORT_KEY_PASSWORD="${SNPORT_KEY_PASSWORD:-}" \
  "$IMAGE" sh tools/build.sh --lazy

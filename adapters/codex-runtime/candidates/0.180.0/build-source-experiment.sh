#!/bin/bash
# Stage and validate one release candidate. No publishing credentials or device access.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -P)
case "$(docker info --format '{{.Architecture}}')" in
  x86_64|amd64) arch=x86_64; platform=linux/amd64 ;;
  aarch64|arm64) arch=aarch64; platform=linux/arm64 ;;
  *) echo 'A native x86_64 or ARM64 Docker daemon is required' >&2; exit 1 ;;
esac
work=${1:?Pass a new, absolute working directory outside the repository}
shift
[[ "$work" = /* ]] || { echo 'An absolute path is required' >&2; exit 1; }
python3 -B "$here/prepare.py" "$work" "$arch" "$@"
work=$(cd "$work" && pwd -P)
mkdir "$work/out"
docker run --rm --platform "$platform" \
  --cpus "${TAKU_CODEX_BUILD_CPUS:-6}" --memory "${TAKU_CODEX_BUILD_MEMORY:-6850m}" \
  --env CARGO_BUILD_JOBS="${TAKU_CODEX_BUILD_JOBS:-1}" --env TAKU_CODEX_HOST_ARCH="$arch" \
  --mount "type=bind,src=$work/source,dst=/src" \
  --mount "type=bind,src=$work/artifacts,dst=/artifacts,readonly" \
  --mount "type=bind,src=$work/out,dst=/out" \
  --mount "type=bind,src=$here,dst=/candidate,readonly" \
  --mount "type=bind,src=$here/../../../../examples/codex-plugin-lifecycle,dst=/fixture,readonly" \
  rust@sha256:6258907abe69656e41cd992e0b705cdcfabcbbe3db374f92ed2d47121282d4a1 \
  bash /candidate/source-build-container-experiment.sh

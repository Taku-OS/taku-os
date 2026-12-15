#!/system/bin/sh
# Build and install using a single verified toolchain slot.
set -eu
KIT=$(CDPATH= cd "$(dirname "$0")" && pwd)
. "$KIT/build-environment.sh"
. "$KIT/native-project.sh"
if [ "$#" = 1 ] && [ "$1" = --check-env ]; then
  check_build_environment "$KIT" -n
  report_build_ready
  exit 0
fi
check_build_environment "$KIT"
build_native_project "$@"

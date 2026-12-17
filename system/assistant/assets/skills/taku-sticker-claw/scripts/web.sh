#!/system/bin/sh
# Only trusted Assistant code stages models. Generated JS runs in the isolated preview.
set -eu
umask 077
export PATH=/system/bin LC_ALL=C
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
claw_runtime ClawWeb "$@"

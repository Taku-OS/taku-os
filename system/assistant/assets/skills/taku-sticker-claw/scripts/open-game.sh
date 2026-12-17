#!/system/bin/sh
set -eu
umask 077
export LC_ALL=C PATH=/system/bin
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
[ "$#" = 1 ] || exit 2
case "$1" in /data/local/agentos/work/claw.????????) ;; *) exit 2 ;; esac
[ "$(realpath "$1")" = "$1" ] && [ ! -L "$1/artifact.sha256" ] || exit 1
claw_runtime ClawHandoff "$1" "$(cat "$1/artifact.sha256")"

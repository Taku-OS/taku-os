#!/system/bin/sh
# Return the latest bounded candidates only. Match against chat observations separately.
set -eu
umask 077
export LC_ALL=C
export PATH=/system/bin
[ "$#" -ge 1 ] && [ "$#" -le 2 ] || { echo 'USAGE recent.sh KIND [MAX_FILES]' >&2; exit 1; }
exec sh "$(dirname "$(realpath "$0")")/collect.sh" "$1" latest "${2:-12}"

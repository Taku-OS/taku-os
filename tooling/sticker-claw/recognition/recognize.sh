#!/system/bin/sh
set -eu
umask 077
export PATH=/system/bin LC_ALL=C
jar=$(dirname "$(realpath "$0")")/recognize.jar
[ -f "$jar" ] && [ ! -L "$jar" ] && [ "$(stat -c %a "$jar")" = 444 ] &&
  [ "$(sha256sum <"$jar" | cut -c1-64)" = @SHA256@ ] || { echo RECOGNIZER_CHANGED >&2; exit 1; }
export CLASSPATH="$jar"
exec /system/bin/app_process /system/bin org.agentos.assistant.StickerRecents "$@"

#!/system/bin/sh
# Default: rank matched, authorized originals by the active WhatsApp Recents panel.
set -eu
umask 077
export LC_ALL=C PATH=/system/bin
lib=$(dirname "$(realpath "$0")")
. "$lib/runtime.sh"
if [ "$#" -le 1 ]; then
  # A new selection gets a new job. Never turn an explicit reuse request
  # into a billable job. Recovery below keeps the original workspace.
  mode=${1:-all}
  case "$mode" in
    all|models) ;;
    reuse) echo NEW_SELECTION_REQUIRES_REMAKE >&2; exit 2;;
    *) exit 2;;
  esac
  selection=$(claw_runtime StickerRecents) || exit 1
  ws=$(claw_runtime ClawJobs start "$selection" "$mode") || exit 1
  echo source=whatsapp_recents
elif [ "$#" = 2 ]; then
  ws=$2
  case "$1" in
    resume) ;;
    all|models)
      # A frequency selection initially contains only the indexed PNGs.
      if [ "$1" = models ]; then claw_runtime ClawJobs vinyl-plan "$ws" >/dev/null || exit 1; fi
      ws=$(claw_runtime ClawJobs fork "$ws" "$1") || exit 1;;
    finish)
      claw_runtime ClawJobs verify "$ws" || exit 1
      if [ ! -f "$ws/artifact.sha256" ]; then sh "$lib/game.sh" finish "$ws"; fi
      exec sh "$lib/open-game.sh" "$ws";;
    *) exit 2;;
  esac
else
  exit 2
fi
exec sh "$lib/game.sh" vinyl-plan "$ws"

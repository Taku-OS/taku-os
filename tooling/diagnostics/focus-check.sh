#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Send one `input -d <display>` command to a secondary display and check that display 0 stays focused.
# Host script: needs adb and one authorized development device or emulator. It sends real input,
# so use an isolated emulator or a device you do not depend on.
#
# Exit codes: 0 display 0 kept focus, 1 focus moved off display 0, 2 display 0 was not focused
# before the input (nothing to compare), 3 focus could not be read, 4 the input command failed,
# 64 usage.
set -u
ADB=${ADB:-adb}
SETTLE=${TAKU_FOCUS_SETTLE:-1}
serial=

usage() {
  echo "Usage: focus-check.sh [-s serial] <display-id> <input-args...>" >&2
  echo "Example: focus-check.sh -s <serial> 3 tap 100 100" >&2
  exit 64
}

if [ "${1:-}" = "-s" ]; then
  [ "$#" -ge 2 ] || usage
  serial=$2
  shift 2
fi
[ "$#" -ge 2 ] || usage
display=$1
shift
case "$display" in
  '' | *[!0-9]*) usage ;;
esac
if [ "$display" = 0 ]; then
  echo "focus-check: display 0 is the one being protected; give a secondary display id" >&2
  usage
fi

adbx() {
  if [ -n "$serial" ]; then "$ADB" -s "$serial" "$@"; else "$ADB" "$@"; fi
}

# Global top focus (WindowManager) and the focused display InputDispatcher routes keys to.
top_focus() {
  adbx shell dumpsys window 2>/dev/null | tr -d '\r' | sed -n 's/^ *mTopFocusedDisplayId=\([0-9][0-9]*\).*/\1/p' | head -n 1
}
input_focus() {
  adbx shell dumpsys input 2>/dev/null | tr -d '\r' | sed -n 's/^ *FocusedDisplayId: *\([0-9][0-9]*\).*/\1/p' | head -n 1
}

before_top=$(top_focus)
before_input=$(input_focus)
echo "before: mTopFocusedDisplayId=${before_top:-?} input FocusedDisplayId=${before_input:-?}"
if [ -z "$before_top" ] || [ -z "$before_input" ]; then
  echo "focus-check: could not read focus from dumpsys" >&2
  exit 3
fi
if [ "$before_top" != 0 ] || [ "$before_input" != 0 ]; then
  echo "focus-check: display 0 was not focused before the input; focus it first" >&2
  exit 2
fi

echo "input -d $display $*"
if ! adbx shell input -d "$display" "$@"; then
  echo "focus-check: input command failed" >&2
  exit 4
fi
sleep "$SETTLE"

after_top=$(top_focus)
after_input=$(input_focus)
echo "after:  mTopFocusedDisplayId=${after_top:-?} input FocusedDisplayId=${after_input:-?}"
if [ -z "$after_top" ] || [ -z "$after_input" ]; then
  echo "focus-check: could not read focus from dumpsys" >&2
  exit 3
fi
if [ "$after_top" != 0 ] || [ "$after_input" != 0 ]; then
  echo "FAIL: input to display $display moved focus off display 0" >&2
  exit 1
fi
echo "PASS: display 0 kept focus"

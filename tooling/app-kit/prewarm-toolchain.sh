#!/bin/sh
# Target an explicitly selected development device, using its current adb identity.
set -eu
case $# in 1|2) ;; *) echo "Usage: $0 SERIAL [LOCAL_ARCHIVE]" >&2; exit 2 ;; esac
installer=/system_ext/etc/taku/app-kit/install-toolchain.sh
if [ "$#" -eq 1 ]; then
  exec adb -s "$1" shell -T sh "$installer" --install
fi
# Avoid streaming a large archive to an already prepared phone.
if adb -s "$1" shell -T sh "$installer" --check; then exit 0; fi
exec adb -s "$1" shell -T sh "$installer" --install --archive - < "$2"

#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Usage: verify-webrtc.sh <build-tools directory> <apk>
# The library finds JniZero.init() by name in JNI_OnLoad and aborts the process without it. Check the
# packaged method and library, not the AAR they came from.
set -euo pipefail
export LC_ALL=C
TOOLS="${1:?Android build-tools directory required}"
APK="${2:?APK required}"
unzip -l "$APK" lib/arm64-v8a/libjingle_peerconnection_so.so >/dev/null ||
  { echo 'Missing lib/arm64-v8a/libjingle_peerconnection_so.so' >&2; exit 1; }
"$TOOLS/dexdump" "$APK" | awk '
  /Class descriptor/ { inside = ($0 ~ /Lorg\/jni_zero\/JniZero;/); method = 0; typed = 0 }
  inside && $1 == "name" { method = ($3 == "\047init\047"); typed = 0 }
  inside && method && $1 == "type" { typed = ($3 == "\047()[Ljava/lang/Object;\047") }
  inside && method && typed && $1 == "access" && /STATIC/ { found = 1 }
  END {
    if (!found) {
      print "Missing WebRTC JNI bootstrap org.jni_zero.JniZero.init() in packaged DEX" > "/dev/stderr"
      exit 1
    }
  }'
echo 'WebRTC library and JNI bootstrap are packaged.'

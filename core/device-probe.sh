#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Single source for device-side probes. No agent prompts/results or identifiers.
set -eu
json_string() { printf '"'; printf '%s' "$1" | sed 's/\\/\\\\/g;s/"/\\"/g' | tr '\r\n\t' '   '; printf '"'; }
field() { json_string "$1"; printf ':'; json_string "$2"; }
case "${1:-}" in
 system.info)
  [ -x /system/bin/getprop ] || { printf '{"code":"UNSUPPORTED_PLATFORM","message":"Android system tools missing","retryable":false}\n'; exit 3; }
  printf '{'; field model "$(getprop ro.product.model)"; printf ','
  field manufacturer "$(getprop ro.product.manufacturer)"; printf ','
  field androidRelease "$(getprop ro.build.version.release)"; printf ','
  field apiLevel "$(getprop ro.build.version.sdk)"; printf ','
  field securityPatch "$(getprop ro.build.version.security_patch)"; printf ','
  field abi "$(getprop ro.product.cpu.abi)"; printf ','
  field buildType "$(getprop ro.build.type)"; printf ','
  field selinux "$(getenforce)"; printf ','
  field callerUid "$(id -u)"; printf '}\n';;
 displays.status)
  ids=$(cmd display get-displays --ids-only)
  printf '{"displayIds":['; first=1
  for item in $ids; do
   case "$item" in *[!0-9]*|'') continue;; esac
   [ "$first" = 1 ] || printf ','; printf '%s' "$item"; first=0
  done
  printf '],"background":'
  path=/data/local/agentos/virtual-display/display.id
  if [ -r "$path" ]; then
   item=$(cat "$path")
   case "$item" in *[!0-9]*|'') printf 'null';;
    *) if printf '%s\n' "$ids" | grep -qx "$item"; then printf '{"displayId":%s,"active":true}' "$item"; else printf '{"displayId":%s,"active":false}' "$item"; fi;;
   esac
  else printf 'null'; fi
  printf '}\n';;
 tasks.status)
  caller=$(id -u)
  case "$caller" in 0|1000) :;; *) printf '{"code":"PERMISSION_DENIED","message":"Task metadata requires root or system UID","retryable":false}\n'; exit 4;; esac
  root=/data/local/agentos/runtime/tasks
  printf '{"tasks":['; first=1
  for directory in "$root"/*; do
   [ -d "$directory" ] || continue
   task_id=${directory##*/}
   case "$task_id" in *[!0-9]*|'') continue;; esac
   [ -r "$directory/state.json" ] || continue
   grep -q '"kind":"agent_control"' "$directory/request.json" 2>/dev/null && continue
   state=$(sed -n 's/.*"state"[ ]*:[ ]*"\([a-z_]*\)".*/\1/p' "$directory/state.json")
   case "$state" in queued|running|completed|failed|needs_user|cancelled|error) :;; *) state=unknown;; esac
   [ "$first" = 1 ] || printf ','; first=0
   printf '{"id":'; json_string "$task_id"; printf ',"state":'; json_string "$state"; printf '}'
  done
  printf '],"source":"existing-task-broker","includesPrompts":false,"includesResults":false}\n';;
 device.capabilities)
  # One record per capability: status available|degraded|unavailable, a stable reason code when
  # not available, the source that decided it and a short detail. Read-only; no identifiers.
  first=1
  cap() {
   [ "$first" = 1 ] || printf ','; first=0
   printf '{"id":'; json_string "$1"; printf ',"status":'; json_string "$2"; printf ',"reason":'
   if [ -n "$3" ]; then json_string "$3"; else printf 'null'; fi
   printf ',"source":'; json_string "$4"; printf ',"detail":'; json_string "$5"; printf '}'
  }
  feature() { [ "$(pm has-feature "$1" 2>/dev/null)" = true ]; }
  printf '{"schema":"taku.device-capabilities/1","capabilities":['
  # AEC: the Audio Engine answers with the same check Live Talk and the Taku Audio status screen use.
  audio=$(content call --uri content://org.agentos.audio.open-access --method capabilities 2>/dev/null || true)
  case "$audio" in
   *'"aecAvailable":true'*) aec=1; cap aec available '' audio-engine 'AcousticEchoCanceler.isAvailable()';;
   *'"aecAvailable":false'*) aec=0; cap aec unavailable AEC_UNAVAILABLE audio-engine 'AcousticEchoCanceler.isAvailable() is false';;
   *)
    aec=''
    for f in /vendor/etc/audio_effects.xml /vendor/etc/audio/audio_effects.xml /odm/etc/audio_effects.xml /vendor/etc/audio_effects_config.xml /system/etc/audio_effects.xml; do
     [ -r "$f" ] && grep -qiE 'name="aec"|acoustic_?echo|echo_?cancel' "$f" && { aec=1; src=$f; break; }
    done
    if [ "$aec" = 1 ]; then cap aec degraded AUDIO_ENGINE_UNAVAILABLE audio-effects-config "declared in $src; Taku Audio did not answer"
    else aec=0; cap aec unavailable AEC_UNAVAILABLE audio-effects-config 'no AEC effect declared; Taku Audio did not answer'; fi;;
  esac
  case "$audio" in
   *'"aecAvailable":true'*) cap liveTalk available '' audio-engine 'full-duplex';;
   *'"aecAvailable":false'*) cap liveTalk degraded AEC_UNAVAILABLE audio-engine 'turn-taking: the microphone listens only between replies';;
   *) cap liveTalk unavailable AUDIO_ENGINE_UNAVAILABLE audio-engine 'Taku Audio did not answer';;
  esac
  # Cameras: stream dumpsys media.camera instead of passing it through printf argv;
  # multi-camera dumps regularly exceed Linux's 128 KiB per-argument limit (mksh runs
  # external /system/bin/printf). Lens switching needs a logical multi-camera; two
  # separate devices (typically one rear, one front) only allow switching between faces.
  camera_stats() {
   normal=''; total=''; logical=0; ok=0; cr=$(printf '\r'); tab=$(printf '\t')
   while IFS= read -r line || [ -n "$line" ]; do
    line=${line%"$cr"}
    if [ "$line" = '__TAKU_CAM_RC__=0' ]; then ok=1; continue; fi
    case "$line" in
     __TAKU_CAM_RC__=*) ok=0; continue;;
    esac
    ok=0
    case "$line" in
     *LOGICAL_MULTI_CAMERA*) logical=$((logical + 1));;
    esac
    if [ -z "$normal" ] || [ -z "$total" ]; then
     trimmed=$line
     while :; do
      case "$trimmed" in
       ' '*|"$tab"*) trimmed=${trimmed#?};;
       *) break;;
      esac
     done
     case "$trimmed" in
      'Number of normal camera devices:'*)
       if [ -z "$normal" ]; then
        rest=${trimmed#'Number of normal camera devices:'}
        while :; do
         case "$rest" in
          ' '*|"$tab"*) rest=${rest#?};;
          *) break;;
         esac
        done
        tok=${rest%% *}; tok=${tok%%"$tab"*}
        case "$tok" in ''|*[!0-9]*) ;; *) normal=$tok;; esac
       fi;;
      'Number of camera devices:'*)
       if [ -z "$total" ]; then
        rest=${trimmed#'Number of camera devices:'}
        while :; do
         case "$rest" in
          ' '*|"$tab"*) rest=${rest#?};;
          *) break;;
         esac
        done
        tok=${rest%% *}; tok=${tok%%"$tab"*}
        case "$tok" in ''|*[!0-9]*) ;; *) total=$tok;; esac
       fi;;
     esac
    fi
   done
   if [ "$ok" = 1 ]; then
    printf '%s %s\n' "${normal:-${total:--}}" "$logical"
   else
    printf '%s %s\n' - 0
   fi
  }
  cam_stats=$( (rc=0; dumpsys media.camera 2>/dev/null || rc=$?; printf '\n__TAKU_CAM_RC__=%s\n' "$rc") | grep -E 'Number of (normal )?camera devices:|LOGICAL_MULTI_CAMERA|^__TAKU_CAM_RC__=[0-9]+$' | camera_stats )
  count=${cam_stats% *}; logical=${cam_stats#* }
  [ "$count" = - ] && count=''
  if [ -z "$count" ]; then cap camera.multi unavailable CAMERA_SERVICE_UNREADABLE media.camera 'dumpsys media.camera returned no device count'
  elif [ "$count" -ge 2 ] && [ "$logical" -gt 0 ]; then cap camera.multi available '' media.camera "cameras=$count logicalMultiCameraEntries=$logical"
  elif [ "$count" -ge 2 ]; then cap camera.multi degraded NO_LOGICAL_MULTI_CAMERA media.camera "cameras=$count logicalMultiCameraEntries=0"
  elif [ "$count" = 1 ]; then cap camera.multi degraded SINGLE_CAMERA media.camera 'cameras=1'
  else cap camera.multi unavailable NO_CAMERA media.camera 'cameras=0'; fi
  # Calls and VoLTE: platform features plus SIM state. IMS registration is not readable from shell.
  sim=$(getprop gsm.sim.state)
  case ",$sim," in *,READY,*|*,LOADED,*) simok=1;; *) simok=0;; esac
  if ! feature android.hardware.telephony; then
   cap telephony unavailable NO_TELEPHONY_FEATURE package-manager 'android.hardware.telephony missing'
   cap volte unavailable NO_TELEPHONY_FEATURE package-manager 'android.hardware.telephony missing'
  else
   if [ "$simok" = 1 ]; then cap telephony available '' telephony "sim=$sim"; else cap telephony degraded NO_SIM telephony "sim=${sim:-unknown}"; fi
   if ! feature android.hardware.telephony.ims; then cap volte unavailable NO_IMS_FEATURE package-manager 'android.hardware.telephony.ims missing'
   elif [ "$simok" = 1 ]; then cap volte available '' package-manager 'IMS feature present and SIM ready; registration not checked'
   else cap volte degraded NO_SIM package-manager "IMS feature present; sim=${sim:-unknown}"; fi
  fi
  # Background VirtualDisplay used by the Agent's off-screen tasks.
  if feature android.software.activities_on_secondary_displays; then
   vd=/data/local/agentos/virtual-display/display.id
   if [ -r "$vd" ]; then cap virtualDisplay available '' display-manager "background display id $(cat "$vd")"
   else cap virtualDisplay available '' display-manager 'secondary displays supported; no background display open'; fi
  else cap virtualDisplay unavailable NO_SECONDARY_DISPLAY_FEATURE package-manager 'android.software.activities_on_secondary_displays missing'; fi
  # Root runtime: the Taku broker init service.
  broker=$(getprop init.svc.taku_broker)
  case "$broker" in
   running) cap rootRuntime available '' init 'taku_broker running';;
   '') cap rootRuntime unavailable RUNTIME_NOT_INSTALLED init 'taku_broker service not defined';;
   *) cap rootRuntime degraded RUNTIME_NOT_RUNNING init "taku_broker $broker";;
  esac
  # 16 KB pages: the running kernel's page size, and whether the device can boot a 16 KB kernel.
  page=$(getconf PAGESIZE 2>/dev/null || true); pagemax=$(getprop ro.product.cpu.pagesize.max)
  if [ "$page" = 16384 ]; then cap pageSize16k available '' kernel "PAGESIZE=16384"
  elif [ "$pagemax" = 16384 ]; then cap pageSize16k degraded BOOTED_WITH_4K_PAGES kernel "PAGESIZE=${page:-unknown} ro.product.cpu.pagesize.max=16384"
  else cap pageSize16k unavailable KERNEL_PAGE_SIZE_4K kernel "PAGESIZE=${page:-unknown}"; fi
  # Display cutout: ask SystemUI's IslandPresenter first (it inspects the visible cutoutPath
  # circle, which takes precedence over DisplayCutout's padded exclusion box); fall back to
  # a bounding-box geometry estimate when SystemUI does not answer.
  size=$(wm size 2>/dev/null | sed -n 's/^Override size: *//p'); [ -n "$size" ] || size=$(wm size 2>/dev/null | sed -n 's/^Physical size: *//p')
  width=${size%%x*}; height=${size##*x}
  rotation=$(dumpsys window displays 2>/dev/null | grep -m 1 -o 'mDisplayRotation=ROTATION_[0-9]*' | sed 's/.*_//' || true)
  cut=$(dumpsys display 2>/dev/null | grep -m 1 -o 'boundingRect={Bounds=\[[^]]*\]' || true)
  top=$(printf '%s\n' "$cut" | sed -n 's/.*Bounds=\[Rect([^)]*), Rect(\([-0-9]*\), \([-0-9]*\) - \([-0-9]*\), \([-0-9]*\)).*/\1 \2 \3 \4/p')
  island_kind=$(content call --uri content://com.android.systemui.island --method state 2>/dev/null | sed -n '/"ok":true/s/.*"cutout":"\([a-z-]*\)".*/\1/p' | head -n 1)
  case "$island_kind" in none|center-hole|corner-hole|notch|landscape) ;; *) island_kind='';; esac
  if [ -n "$island_kind" ]; then
   cap displayCutout available '' systemui-island "kind=$island_kind size=${size:-unknown} rotation=${rotation:-unknown} top=${top:-none}"
  else
   case "$width" in ''|*[!0-9]*) cap displayCutout degraded DISPLAY_UNREADABLE window-manager 'wm size unreadable';;
    *)
     set -- $top
     # Landscape means wider than tall as currently shown (Configuration.ORIENTATION_LANDSCAPE in
     # IslandPresenter): wm size is the natural size, so a quarter turn swaps it. This also covers
     # devices whose natural orientation is landscape.
     case "$height" in ''|*[!0-9]*) height=$width;; esac
     case "$rotation" in 90|270) shown=$height; tall=$width;; *) shown=$width; tall=$height;; esac
     if [ "$shown" -gt "$tall" ]; then kind=landscape
     elif [ $# -lt 4 ] || [ "$3" -le "$1" ] || [ "$4" -le "$2" ]; then kind=none
     else
      mid=$(( ($1 + $3) / 2 )); w=$(( $3 - $1 )); h=$(( $4 - $2 ))
      dens=$(wm density 2>/dev/null | sed -n 's/^Override density: *//p'); [ -n "$dens" ] || dens=$(wm density 2>/dev/null | sed -n 's/^Physical density: *//p')
      hole=$(( 64 * ${dens:-160} / 160 ))
      # dumpsys display reports the cutout in natural orientation (measured on the API 36
      # emulator at rotation 90), so it is classified against the natural width.
      if [ "$mid" -lt $(( width / 3 )) ] || [ "$mid" -gt $(( width * 2 / 3 )) ]; then kind=corner-hole
      elif [ "$w" -le "$hole" ] && [ "$w" -le $(( h * 3 / 2 )) ]; then kind=center-hole
      else kind=notch; fi
     fi
     cap displayCutout available '' display-manager-estimate "kind=$kind estimate=bounding-box size=$size rotation=${rotation:-unknown} top=${top:-none}";;
   esac
  fi
  printf ']}\n';;
 *) printf '{"code":"METHOD_NOT_FOUND","message":"Unknown device method","retryable":false}\n'; exit 2;;
esac

# Load the device's verified Assistant package.
claw_runtime() {
  cls=$1; shift
  # Never pass the private GLB on stdin to the package manager over Binder.
  apk=$(cmd package path org.agentos.assistant </dev/null | head -1)
  case "$apk" in package:/*.apk) ;; *) echo ASSISTANT_REQUIRED >&2; return 1;; esac
  CLASSPATH="${apk#package:}" /system/bin/app_process /system/bin "org.agentos.assistant.$cls" "$@"
}

# Sourced by both native builders so preflight and compilation use the same paths.
root=${TAKU_AGENTOS_ROOT:-/data/local/agentos}
LAB=$root/light-app-lab
default_tools=$root/toolchain
if [ ! -e "$default_tools" ] && [ -d "$LAB/toolchain" ]; then default_tools=$LAB/toolchain; fi
export APP_KIT_TOOLCHAIN_DIR="${TOOLCHAIN_DIR:-${APP_KIT_TOOLCHAIN_DIR:-$default_tools}}"
export APP_KIT_NATIVE_DIR="${APP_KIT_NATIVE_DIR:-/system_ext/bin/taku-app-kit}"
if [ "$APP_KIT_NATIVE_DIR" = /system_ext/bin/taku-app-kit ]; then
  APP_KIT_LIB_DIR=/system_ext/lib64/taku-app-kit
else
  APP_KIT_LIB_DIR=$APP_KIT_NATIVE_DIR/lib
fi
export APP_KIT_LIB_DIR
for directory in "$APP_KIT_TOOLCHAIN_DIR" "$APP_KIT_NATIVE_DIR"; do
  case "$directory" in /*) ;; *) echo "Expected absolute app-kit directory: $directory" >&2; exit 2 ;; esac
done

missing=false
missing_path() {
  printf 'APP_KIT_MISSING=%s PATH=%s\n' "$1" "$2" >&2
  missing=true
}

local_app_installer() {
  CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli "$@"
}

check_build_environment() {
  for name in ecj.jar d8.dex android.jar android.classes.jar; do
    path=$APP_KIT_TOOLCHAIN_DIR/$name
    [ -f "$path" ] && [ -r "$path" ] || missing_path toolchain_file "$path"
  done
  for name in aapt aapt2 zipalign; do
    path=$APP_KIT_NATIVE_DIR/$name
    [ -f "$path" ] && [ -x "$path" ] || missing_path executable "$path"
  done
  path=$APP_KIT_LIB_DIR
  [ -d "$path" ] && [ -x "$path" ] || missing_path library_dir "$path"
  if [ "$missing" = false ] && [ "$APP_KIT_TOOLCHAIN_DIR" = "$root/toolchain" ]; then
    sh "$1/install-toolchain.sh" --verify >/dev/null || missing_path invalid_toolchain "$root/toolchain"
  fi
  if [ "$missing" = true ]; then
    echo 'APP_KIT_STATUS=missing_files' >&2
    echo 'Prepare the listed ROM files or run sh /system_ext/etc/taku/app-kit/install-toolchain.sh --install for missing tools.' >&2
    exit 69
  fi
  if ! local_app_installer --check; then
    echo 'APP_KIT_STATUS=installer_unavailable' >&2
    exit 78
  fi
}

# Sourced by the native builders. Tool paths are set only after verification.
missing=false
missing_path() {
  printf 'APP_KIT_MISSING=%s PATH=%s\n' "$1" "$2" >&2
  missing=true
}

local_app_installer() {
  CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli "$@"
}

# Builders use only the toolchain they verify themselves: any directory override is refused.
reject_directory_overrides() {
  if [ -n "${TOOLCHAIN_DIR:-}${APP_KIT_TOOLCHAIN_DIR:-}${APP_KIT_NATIVE_DIR:-}${APP_KIT_LIB_DIR:-}${APP_KIT_SIGNING_DIR:-}" ]; then
    echo 'APP_KIT_STATUS=unsupported_directory' >&2
    exit 2
  fi
}

check_build_environment() {
  kit=$1
  . "$kit/toolchain.sh"
  shift
  reject_directory_overrides
  if [ "$missing" = true ]; then echo 'APP_KIT_STATUS=missing_files' >&2; exit 69; fi
  lock_toolchain "$kit" -s "$@"
  select_toolchain || { echo 'APP_KIT_STATUS=invalid_toolchain' >&2; exit 69; }
  for name in ecj.jar d8.dex android.jar android.classes.jar; do
    path=$toolchain_dir/$name
    [ -f "$path" ] && [ -r "$path" ] || missing_path toolchain_file "$path"
  done
  for name in aapt aapt2 zipalign; do
    path=$native_dir/$name
    [ -f "$path" ] && [ -x "$path" ] || missing_path executable "$path"
  done
  [ -d "$native_lib" ] || missing_path library_dir "$native_lib"
  if [ "$missing" = true ]; then echo 'APP_KIT_STATUS=missing_files' >&2; exit 69; fi
  verify_tree "$toolchain_dir" || { echo 'APP_KIT_STATUS=invalid_toolchain' >&2; exit 69; }
  probe_compiler
  if ! local_app_installer --check; then
    echo 'APP_KIT_STATUS=installer_unavailable' >&2
    exit 78
  fi
}

report_build_ready() {
  printf 'APP_KIT_TOOLCHAIN_SOURCE=verified\nAPP_KIT_TOOLCHAIN_DIR=%s\nAPP_KIT_STATUS=ready\n' "$toolchain_dir"
}

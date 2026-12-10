# Sourced by the native builders. Tool paths are set only after verification.
missing=false
missing_path() {
  printf 'APP_KIT_MISSING=%s PATH=%s\n' "$1" "$2" >&2
  missing=true
}

check_build_environment() {
  kit=$1
  . "$kit/toolchain.sh"
  shift
  signing_dir=$root/app-kit-signing
  if [ "${TOOLCHAIN_DIR:-$active}" != "$active" ] ||
     [ "${APP_KIT_TOOLCHAIN_DIR:-$active}" != "$active" ] ||
     [ "${APP_KIT_NATIVE_DIR:-$active/native}" != "$active/native" ] ||
     [ "${APP_KIT_SIGNING_DIR:-$signing_dir}" != "$signing_dir" ]; then
    echo 'APP_KIT_STATUS=unsupported_directory' >&2
    exit 2
  fi
  if [ "$missing" = true ]; then echo 'APP_KIT_STATUS=missing_files' >&2; exit 69; fi
  # A compiler download cannot provision a device identity. Check this first.
  for name in debug.pk8 debug.x509.pem; do
    path=$signing_dir/$name
    [ ! -L "$signing_dir" ] && [ ! -L "$path" ] && [ -f "$path" ] && [ -r "$path" ] &&
      [ -s "$path" ] && [ "$(stat -c %h "$path")" = 1 ] || missing_path signing_file "$path"
  done
  if [ "$missing" = true ]; then echo 'APP_KIT_STATUS=missing_signing_identity' >&2; exit 78; fi

  lock_toolchain "$kit" -s "$@"
  select_toolchain || { echo 'APP_KIT_STATUS=invalid_toolchain' >&2; exit 69; }
  native_dir=$toolchain_dir/native
  for name in ecj.jar d8.dex android.jar android.classes.jar apksigner.dex; do
    path=$toolchain_dir/$name
    [ -f "$path" ] && [ -r "$path" ] || missing_path toolchain_file "$path"
  done
  for name in aapt aapt2 zipalign; do
    path=$native_dir/$name
    [ -f "$path" ] && [ -x "$path" ] || missing_path executable "$path"
  done
  [ -d "$native_dir/lib" ] || missing_path library_dir "$native_dir/lib"
  if [ "$missing" = true ]; then echo 'APP_KIT_STATUS=missing_files' >&2; exit 69; fi
  verify_tree "$toolchain_dir" || { echo 'APP_KIT_STATUS=invalid_toolchain' >&2; exit 69; }
  probe_compiler "$toolchain_dir"
}

report_build_ready() {
  printf 'APP_KIT_TOOLCHAIN_SOURCE=verified\nAPP_KIT_TOOLCHAIN_DIR=%s\nAPP_KIT_STATUS=ready\n' "$toolchain_dir"
}

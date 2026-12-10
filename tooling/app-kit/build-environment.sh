# Sourced by both native builders so preflight and compilation use the same paths.
root=${TAKU_AGENTOS_ROOT:-/data/local/agentos}
LAB=$root/light-app-lab
default_tools=$root/toolchain
default_native=$default_tools/native
signing_default=$root/app-kit-signing
if [ ! -e "$default_tools" ] && [ ! -L "$default_tools" ] && [ -z "${TOOLCHAIN_DIR:-}" ]; then
  if [ -d "$LAB/toolchain" ]; then
    default_tools=$LAB/toolchain
    signing_default=$LAB/toolchain
  fi
  if [ -d "$LAB/native" ]; then default_native=$LAB/native; fi
fi

# Older explicit compiler directories also contained the local development identity.
if [ -n "${APP_KIT_TOOLCHAIN_DIR:-}" ] && [ "$APP_KIT_TOOLCHAIN_DIR" != "$root/toolchain" ] && [ -z "${TOOLCHAIN_DIR:-}" ]; then
  signing_default=$APP_KIT_TOOLCHAIN_DIR
fi
export APP_KIT_SIGNING_DIR="${APP_KIT_SIGNING_DIR:-$signing_default}"
if [ -n "${TOOLCHAIN_DIR:-}" ]; then default_native=$TOOLCHAIN_DIR/native; fi
export APP_KIT_TOOLCHAIN_DIR="${TOOLCHAIN_DIR:-${APP_KIT_TOOLCHAIN_DIR:-$default_tools}}"
export APP_KIT_NATIVE_DIR="${APP_KIT_NATIVE_DIR:-$default_native}"
for directory in "$APP_KIT_TOOLCHAIN_DIR" "$APP_KIT_NATIVE_DIR" "$APP_KIT_SIGNING_DIR"; do
  case "$directory" in /*) ;; *) echo "Expected absolute app-kit directory: $directory" >&2; exit 2 ;; esac
done

missing=false
missing_path() {
  printf 'APP_KIT_MISSING=%s PATH=%s\n' "$1" "$2" >&2
  missing=true
}

check_build_environment() {
  for name in ecj.jar d8.dex android.jar android.classes.jar apksigner.dex; do
    path=$APP_KIT_TOOLCHAIN_DIR/$name
    [ -f "$path" ] && [ -r "$path" ] || missing_path toolchain_file "$path"
  done
  for name in aapt aapt2 zipalign; do
    path=$APP_KIT_NATIVE_DIR/$name
    [ -f "$path" ] && [ -x "$path" ] || missing_path executable "$path"
  done
  path=$APP_KIT_NATIVE_DIR/lib
  [ -d "$path" ] && [ -x "$path" ] || missing_path library_dir "$path"
  if [ "$missing" = false ] && [ "$APP_KIT_TOOLCHAIN_DIR" = "$root/toolchain" ]; then
    sh "$1/install-toolchain.sh" --verify >/dev/null || missing_path invalid_toolchain "$root/toolchain"
  fi
  if [ "$missing" = true ]; then
    echo 'APP_KIT_STATUS=missing_files' >&2
    echo 'Prepare the listed ROM files or run sh /system_ext/etc/taku/app-kit/install-toolchain.sh --install for missing tools.' >&2
    exit 69
  fi
  for name in debug.pk8 debug.x509.pem; do
    path=$APP_KIT_SIGNING_DIR/$name
    [ -f "$path" ] && [ -r "$path" ] || missing_path signing_file "$path"
  done
  if [ "$missing" = true ]; then
    echo 'APP_KIT_STATUS=missing_signing_identity' >&2
    echo 'This device needs its own signing identity. The toolchain installer provides compiler tools only.' >&2
    exit 78
  fi
}

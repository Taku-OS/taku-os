# Shared by the ROM installer and native builders. Keep fd 9 open until the last tool exits.
export PATH=/apex/com.android.art/bin:/system/bin:/system_ext/bin
root=/data/local/agentos
native_dir=/system_ext/bin/taku-app-kit
native_lib=/system_ext/lib64/taku-app-kit
active=$root/toolchain
export LC_ALL=C

fail() { echo "app-kit: $*" >&2; exit 1; }

lock_toolchain() {
  lock=$1/toolchain.device.lock
  shift
  read -r archive_sha archive_size abi url < "$lock"
  [ "$(getprop ro.product.cpu.abi)" = "$abi" ] || fail "This toolchain requires $abi"
  case "$root" in /*) ;; *) fail "Expected an absolute toolchain root" ;; esac
  [ ! -L "$root" ] && [ -d "$root" ] || fail "Missing trusted install directory: $root"
  exec 9<"$root"
  flock "$@" 9 9>&9 || { echo 'APP_KIT_STATUS=toolchain_lock_unavailable' >&2; exit 75; }
}

# Resolve only links published by the installer. A pre-existing unified directory
# is also usable if its full inventory matches the ROM lock.
select_toolchain() {
  slot=
  toolchain_dir=$active
  if [ -L "$active" ]; then
    slot=$(readlink "$active") || return 1
    case "$slot" in .toolchain-a|.toolchain-b) ;; *) return 1 ;; esac
    toolchain_dir=$root/$slot
  fi
}

# Bind the installed files to the ROM inventory, including the complete tree. Check node
# types before opening any path through a symlink. The slot's native copies are only hashed:
# builders run the ROM's copies, and the worker domain may not execute files under $root.
verify_tree() (
  [ -d "$1" ] && [ ! -L "$1" ] && cd "$1" || exit 1
  invalid=$(find . ! \( -type f -links 1 \) ! \( -type d \( -path . -o -path ./native \
    -o -path ./native/lib -o -path ./notices \) \) -print) || exit 1
  [ -z "$invalid" ] || exit 1
  names=$(find . -type f -print) || exit 1
  actual=$(printf '%s\n' "$names" | sed 's,^\./,,' | sort)
  expected=$(awk 'NR > 1 {print $2}' "$lock")
  [ "$actual" = "$expected" ] || exit 1
  sed '1d' "$lock" | sha256sum -c - >/dev/null
)

probe_native() {
  if diagnostic=$("$@" 2>&1); then return 0; else result=$?; fi
  printf '%s\n' "$diagnostic" >&2
  case "$result:$diagnostic" in
    126:*|*"Permission denied"*|*"Operation not permitted"*)
      echo "APP_KIT_STATUS=native_exec_denied PATH=$1" >&2
      exit 77 ;;
  esac
  echo "APP_KIT_STATUS=native_exec_failed PATH=$1 EXIT=$result" >&2
  exit 70
}

probe_compiler() {
  LD_LIBRARY_PATH="$native_lib" probe_native "$native_dir/aapt2" version
}

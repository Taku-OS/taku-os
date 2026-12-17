# The caller holds the verified toolchain's read lock for both functions.
native_tool() {
  tool="$1"
  shift
  LD_LIBRARY_PATH="$native_lib" "$native_dir/$tool" "$@"
}

# Compiles a generated project into its unsigned, aligned build/aligned.apk without installing it.
package_native_project() (
  PROJECT="${1:?Pass the generated application project directory}"
  export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"
  cd "$PROJECT"
  mkdir -p build/classes build/dex build/resources
  set -- -I "$toolchain_dir/android.jar" --manifest AndroidManifest.xml -o build/unsigned.apk
  if [ -d assets ]; then
    set -- "$@" -A assets
  fi
  if [ -d res ]; then
    native_tool aapt2 compile --dir res -o build/resources.zip
    set -- "$@" build/resources.zip
  fi
  native_tool aapt2 link "$@"
  # Target the device's API level. Play Protect blocks apps "built for an older version of Android"
  # (INSTALL_FAILED_VERIFICATION_FAILURE, BUG-0043), and raising the target silently would change
  # behaviour the app's code was written for, so the manifest must state it. Read from the linked
  # manifest, so any valid XML spelling (quotes, spacing, line breaks) yields the same number.
  DEVICE_SDK=$(getprop ro.build.version.sdk)
  TARGET_SDK=$(native_tool aapt2 dump xmltree --file AndroidManifest.xml build/unsigned.apk |
    sed -n 's/.*android:targetSdkVersion([^)]*)=\([0-9][0-9]*\).*/\1/p' | head -n 1)
  case "$TARGET_SDK" in ''|*[!0-9]*)
    echo "BUILD_STATUS=target_sdk_missing DEVICE_SDK=$DEVICE_SDK: add <uses-sdk android:targetSdkVersion=\"$DEVICE_SDK\"/> to AndroidManifest.xml" >&2; exit 2;;
  esac
  if [ "$TARGET_SDK" -lt "$DEVICE_SDK" ]; then
    echo "BUILD_STATUS=target_sdk_too_old TARGET_SDK=$TARGET_SDK DEVICE_SDK=$DEVICE_SDK: set android:targetSdkVersion=\"$DEVICE_SDK\" and adapt to its permission and foreground-service rules" >&2
    exit 2
  fi
  # The app source is generated on the device; no precompiled business implementation.
  dalvikvm -Xmx512m -Djava.io.tmpdir="$PROJECT/build" -cp "$toolchain_dir/ecj.jar" org.eclipse.jdt.internal.compiler.batch.Main -proc:none -16 -cp "$toolchain_dir/android.classes.jar" -d build/classes $(find src -name '*.java')
  dalvikvm -Xmx512m -cp "$toolchain_dir/d8.dex" com.android.tools.r8.D8 --lib "$toolchain_dir/android.jar" --min-api 30 --output build/dex $(find build/classes -name '*.class')
  cp build/dex/classes.dex build/classes.dex
  (cd build && native_tool aapt add -f unsigned.apk classes.dex)
  native_tool zipalign -f 4 build/unsigned.apk build/aligned.apk
)

# Packages the project, submits it for the user's approval and optionally launches it.
build_native_project() (
  INSTALL_ONLY=false
  if [ "${1:-}" = --install-only ]; then
    INSTALL_ONLY=true
    shift
  fi
  PROJECT="${1:?Pass the generated application project directory}"
  if [ "$INSTALL_ONLY" = false ]; then
    DISPLAY="${TAKU_APP_DISPLAY:?Select the development display explicitly}"
    case "$DISPLAY" in ''|*[!0-9]*) echo 'Invalid display ID' >&2; exit 2;; esac
    cmd display get-displays --ids-only | grep -qx "$DISPLAY" || { echo 'Display unavailable' >&2; exit 1; }
  fi
  package_native_project "$PROJECT"
  export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"
  cd "$PROJECT"
  ACTIVITY=$(native_tool aapt dump badging build/aligned.apk | sed -n "s/^launchable-activity: name='\([^']*\)'.*/\1/p")
  PACKAGE=$(native_tool aapt dump badging build/aligned.apk | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
  test -n "$PACKAGE"
  local_app_installer build/aligned.apk
  if [ "$INSTALL_ONLY" = false ]; then
    test -n "$ACTIVITY"
    am start --display "$DISPLAY" -n "$PACKAGE/$ACTIVITY"
  fi
)

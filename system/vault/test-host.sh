#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Taku Vault store rules on the host JVM: the production VaultStore, models and Autofill matcher
# run against a fake Android host (files in a temporary directory, software AES-GCM in place of
# Android Keystore). Nothing is left behind.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${TAKU_ANDROID_API:=37.0}"
source scripts/android-env.sh
source scripts/compile-jvm.sh

task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-vault-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 scripts/fetch-host-json.py "$task_json"

compile_jvm "$task_out/classes" "$task_json:$ANDROID_JAR" \
  system/vault/src/org/taku/vault/VaultModels.kt \
  system/vault/src/org/taku/vault/VaultTotp.kt \
  system/vault/src/org/taku/vault/VaultCrypto.kt \
  system/vault/src/org/taku/vault/VaultHost.kt \
  system/vault/src/org/taku/vault/VaultAutofill.kt \
  system/vault/src/org/taku/vault/VaultStore.kt \
  system/vault/tests/host/org/taku/vault/VaultStoreHostTest.kt

"$JDK/bin/java" -Djava.io.tmpdir="$task_out" \
  -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" \
  org.taku.vault.VaultStoreHostTest

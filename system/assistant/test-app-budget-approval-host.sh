#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
out=$(mktemp -d "${TMPDIR:-/tmp}/taku-app-budget-approval.XXXXXX")
trap 'rm -rf "$out"' EXIT
jar="$out/json-20240303.jar"
python3 -B scripts/fetch-host-json.py "$jar"
"$JDK/bin/javac" --release 17 -cp "$jar" -d "$out/classes" \
    system/assistant/broker/org/agentos/lab/{PhoneContentWellbeing,ContentWellbeingPolicy,ContentSignals,AppBudgetStore}.java \
    system/assistant/tests/app-budget-approval/org/agentos/lab/AppBudgetApprovalTest.java
"$JDK/bin/java" -cp "$out/classes:$jar" org.agentos.lab.AppBudgetApprovalTest "$out"

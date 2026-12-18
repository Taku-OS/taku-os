#!/bin/bash
# Host tests for the lan_printer tools: the production LanPrinter and LanPrinterTools drive
# tooling/printer-sim (Moonraker and OctoPrint) on free loopback ports. Needs only a JDK 17+, Python 3
# and the pinned org.json jar (or TAKU_TEST_JSON_JAR); CI runs it in the assistant-proactive-events job.
set -euo pipefail
cd "$(dirname "$0")/../.."
JDK="${JAVA_HOME:-}"
if [ -z "$JDK" ] && [ -x /usr/libexec/java_home ]; then JDK=$(/usr/libexec/java_home -v 17+ 2>/dev/null || true); fi
if [ -z "$JDK" ] && command -v brew >/dev/null 2>&1; then
  candidate="$(brew --prefix openjdk@21 2>/dev/null || true)/libexec/openjdk.jdk/Contents/Home"
  [ ! -x "$candidate/bin/javac" ] || JDK="$candidate"
fi
if [ -z "$JDK" ] && command -v javac >/dev/null 2>&1; then
  JDK=$(python3 -c 'import os,shutil;print(os.path.dirname(os.path.dirname(os.path.realpath(shutil.which("javac")))))')
fi
[ -x "$JDK/bin/javac" ] || { echo 'Set JAVA_HOME to JDK 17 or newer.' >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo 'python3 is required to run the printer simulator.' >&2; exit 1; }
task_json="$(python3 scripts/pinned_json_jar.py)"
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-lan-printer.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
"$JDK/bin/javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/ComposerInput.java \
 system/assistant/broker/org/agentos/lab/GeneratedFiles.java \
 system/assistant/broker/org/agentos/lab/PhoneConfirmation.java \
 system/assistant/broker/org/agentos/lab/LanPrinter.java \
 system/assistant/broker/org/agentos/lab/LanPrinterTools.java \
 system/assistant/tests/lan-printer/org/agentos/lab/TaskBroker.java \
 system/assistant/tests/lan-printer/org/agentos/lab/PrinterSim.java \
 system/assistant/tests/lan-printer/org/agentos/lab/LanPrinterHostTest.java
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json" org.agentos.lab.LanPrinterHostTest

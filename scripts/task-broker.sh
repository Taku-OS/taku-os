#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# The task broker as every host build compiles it: the sources and libraries of Android.bp's
# agentos-task-broker. Source it, then compile TASK_BROKER_SOURCES (the whole broker) or, when a
# build takes only some broker files, those plus TASK_BROKER_SHARED_SOURCES (what the broker shares
# with other components). Compile, dex and run against TASK_BROKER_LIBRARIES, a classpath whose
# jars TASK_BROKER_LIBRARY_JARS lists.
task_broker_root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
# The CommonMark parser of the shared app receipt rule, pinned in markdown-dependencies.json.
TASK_BROKER_LIBRARIES=$(python3 "$task_broker_root/scripts/prepare-markdown.py")
IFS=: read -r -a TASK_BROKER_LIBRARY_JARS <<< "$TASK_BROKER_LIBRARIES"
TASK_BROKER_SHARED_SOURCES=(
  "$task_broker_root"/system/agent-app/contract/localapp/org/agentos/localapp/*.kt
  "$task_broker_root"/system/memory/src/org/agentos/memory/RecallRequest.java
)
TASK_BROKER_SOURCES=(
  "$task_broker_root"/system/assistant/broker/org/agentos/lab/*.java
  "$task_broker_root"/system/assistant/broker/org/agentos/lab/*.kt
  "$task_broker_root"/system/assistant/src/org/agentos/assistant/ClawJobs.java
  "$task_broker_root"/system/assistant/src/org/agentos/assistant/ClawIdentity.java
  "$task_broker_root"/system/assistant/src/org/agentos/assistant/QuickActionsLogic.java
  "$task_broker_root"/system/ai/client/org/agentos/ai/NotebookSocialSource.java
  "$task_broker_root"/tooling/app-kit/apk-shell/src/org/agentos/runtime/AppApiClient.java
  "${TASK_BROKER_SHARED_SOURCES[@]}"
)

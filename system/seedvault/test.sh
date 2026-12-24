#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail
cd "$(dirname "$0")"
scratch=$(mktemp -d)
trap 'rm -f "$scratch/progress.jar"; rmdir "$scratch"' EXIT
"${TAKU_KOTLINC:-kotlinc}" src/restore/RestoreProgressCounter.kt tests/RestoreProgressCounterTest.kt \
  src/restore/RestoreAttempt.kt tests/RestoreAttemptTest.kt src/ui/storage/SetupRestoreSources.kt tests/SetupRestoreSourcesTest.kt \
  src/ui/recoverycode/SetupRecoveryWords.kt tests/SetupRecoveryWordsTest.kt \
  -include-runtime -d "$scratch/progress.jar"
java -jar "$scratch/progress.jar"
python3 -B - <<'PY'
import re
import xml.etree.ElementTree as ET
from pathlib import Path

def signatures(file):
    items = ET.parse(file).getroot().findall('string')
    by_name = {i.attrib['name']: sorted(re.findall(r'%\d+\$[sd]', i.text)) for i in items}
    assert len(by_name) == len(items), file
    return by_name

source = signatures('res/values/taku_restore.xml')
for locale in ['de-rDE', 'es-rUS', 'fr-rFR', 'it-rIT', 'pt-rBR', 'zh-rCN']:
    name = Path('res') / ('values-' + locale) / 'taku_restore.xml'
    assert signatures(name) == source, name
# Every Taku string the layer and its patch reference exists, and no string is left unused.
code = ''.join(p.read_text(encoding='utf-8') for p in sorted(Path('src').rglob('*.kt')))
code += Path('seedvault.patch').read_text(encoding='utf-8')
used = set(re.findall(r'R\.string\.(taku_\w+)', code))
assert used == set(source), (sorted(used - set(source)), sorted(set(source) - used))
print(f'Validated all {len(source)} strings and placeholders in six translations')
PY

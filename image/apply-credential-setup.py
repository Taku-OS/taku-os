#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Pinned native Settings hooks for credential-setup."""
from pathlib import Path
import re
import runpy

PACKAGE = 'src/com/android/settings/password/'
HOOK = re.compile(PACKAGE + r'(?:SetupChooseLockGeneric|ChooseLock(?:Password|Pattern|PatternSize|SettingsHelper)'
                   r'|ConfirmLock(?:Password|Pattern))\.java')
ADDITION = re.compile(
    PACKAGE + r'Taku(?:CredentialGate|CredentialLayout|CredentialUi|ConfirmUi|PatternUi|PatternSizes|PasswordUi'
    r'|PinDialog|PinPad)\.java'
    r'|res/values(?:-[a-z]{2}(?:-r[A-Z]{2})?)?/taku_(?:pattern|password)\.xml')
# Uses existing Settings fonts, sky and back label from the preceding fingerprint layer.
ASSETS = {}

adapter = runpy.run_path(str(Path(__file__).with_name('settings-layer.py')), init_globals={
    'PROFILE': {
        'layer': 'credential-setup',
        'hook': HOOK, 'addition': ADDITION, 'assets': ASSETS,
        'required': {'res/values/taku_password.xml', 'res/values/taku_pattern.xml'},
    },
}, run_name=__name__)
apply = adapter['apply']
load_contract = adapter['load_contract']

#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Use the same reversible Settings patch generator with the credential allow-list."""
from pathlib import Path
import runpy

generator = Path(__file__).resolve().parents[1] / 'fingerprint-enrollment/update-patch.py'
generate = runpy.run_path(str(generator), init_globals={'LAYER': 'credential-setup'},
                          run_name=__name__)['generate']

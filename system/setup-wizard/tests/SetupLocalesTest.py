# SPDX-License-Identifier: Apache-2.0
"""Every language offered on the first screen must cover the whole wizard."""
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

RES = Path(__file__).resolve().parents[1] / 'res'
LOCALES = ('zh', 'es-rUS', 'fr-rFR', 'de-rDE', 'it-rIT', 'pt-rBR')


def strings(folder):
    result = {}
    for file in sorted(folder.glob('*.xml')):
        for entry in ET.parse(file).findall('string'):
            if entry.get('translatable') == 'false':
                continue
            name = entry.attrib['name']
            if name in result:
                raise ValueError(f'Duplicate {name} in {file}')
            result[name] = ''.join(entry.itertext()).strip()
    return result


class SetupLocalesTest(unittest.TestCase):
    def test_translations_and_format_arguments(self):
        english = strings(RES / 'values')
        self.assertIn('setup_lang', english)
        for locale in LOCALES:
            with self.subTest(locale=locale):
                translated = strings(RES / ('values-' + locale))
                self.assertSetEqual(set(english), set(translated))
                for key, value in translated.items():
                    self.assertTrue(value, key)
                    self.assertEqual(sorted(re.findall(r'%\d+\$[a-zA-Z]', value)),
                                     sorted(re.findall(r'%\d+\$[a-zA-Z]', english[key])), key)
                for key in ('setup_lang', 'setup_continue', 'network_connect', 'setup_ready'):
                    self.assertNotEqual(translated[key], english[key], key)

    def test_offered_languages_are_supported(self):
        # Taku OS supports English and Chinese end to end; only those are offered on 02.
        source = (RES.parent / 'src/org/agentos/setupwizard/SettingsPages.kt').read_text()
        offered = re.search(r'val languages = listOf\(([^)]*)\)', source).group(1)
        self.assertEqual(re.findall(r'"([^"]+)"', offered), ['en-US', 'en-GB', 'zh-CN'])
        self.assertTrue((RES / 'values-zh').is_dir())

    def test_no_lineage_branding(self):
        # TAKU-591: setup never shows the LineageOS name, in any language.
        for folder in sorted(RES.glob('values*')):
            for key, value in strings(folder).items():
                with self.subTest(folder=folder.name, key=key):
                    self.assertNotIn('lineage', value.lower())


if __name__ == '__main__':
    unittest.main()

#!/usr/bin/env python3
"""Taku Audio's zh resources are Simplified Chinese and complete; the home page has no hardcoded labels."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
RES = ROOT / 'system/audio-engine/res'
# Characters that exist only in Traditional Chinese; values-zh is read on zh-Hans devices.
TRADITIONAL = set('關喚開機錄訊螢畫進階載點實語麥風聽應體電連態這為們來與還後動處說話設鍵詞監暫時間鎖啟圖視覺評會簡單顯據義錯誤選擇儲權網線讀寫')
STRING = re.compile(r'<string name="([^"]+)">(.*?)</string>', re.S)


def strings(path):
    return dict(STRING.findall(path.read_text(encoding='utf-8')))


class AudioStringsTest(unittest.TestCase):
    def test_zh_is_simplified_and_matches_default_resources(self):
        for zh_path in sorted((RES / 'values-zh').glob('strings*.xml')):
            default = RES / 'values' / zh_path.name
            base, zh = strings(default), strings(zh_path)
            self.assertEqual(set(base), set(zh), default.name)
            for name, text in zh.items():
                if name.endswith('_language_ja'):
                    continue  # 日本語 is the language's own name.
                found = sorted(set(text) & TRADITIONAL)
                self.assertFalse(found, f'{zh_path.name}:{name} has Traditional characters {found}')
                self.assertEqual(sorted(re.findall(r'%\d\$[sd]', base[name])), sorted(re.findall(r'%\d\$[sd]', text)), name)

    def test_home_labels_come_from_resources(self):
        home = (ROOT / 'system/audio-engine/src/org/agentos/audio/AudioHomeActivity.kt').read_text(encoding='utf-8')
        # An English phrase such as "Local recording and history" passed straight to a row.
        self.assertNotRegex(home, r'ui\.(section|action|navigation)\([^,]+,\s*"[A-Za-z][a-z]+(?: [a-z]+)+')
        self.assertNotIn('"Recordings"', home)


if __name__ == '__main__':
    unittest.main()

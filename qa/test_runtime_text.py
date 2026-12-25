"""英文界面的静态检查：界面字符串、代码提示译文表和离线城市英文名。"""
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app/src/main/res"
HAN = re.compile(r"[㐀-鿿]")
FORMAT = re.compile(r"%(?:\d+\$)?[sdf]")
PLACEHOLDER = re.compile(r"\{\d+\}")
CHINESE_SIDE = re.compile(r"[\u3000-\u303f\u3400-\u9fff\uff00-\uffef]")
# 手机上真实存在的中文文件夹名，英文说明里照写才找得到。
# 语言入口中英文都写，切错语言时也能找回来。
CHINESE_ALLOWED = {"recording_access_not_found": "录音", "language_title": "语言", "language_row": "语言"}


def strings(folder, edition=None):
    """共用文字，加上指定版本自己的文字。版本里的同名条目覆盖共用的，和打包时一致。"""
    found = {}
    folders = [RES / folder] + ([ROOT / "app/src" / edition / "res" / folder] if edition else [])
    for path in (path for item in folders for path in sorted(item.glob("*.xml"))):
        for node in ET.parse(path).getroot():
            if node.tag == "string":
                found[node.get("name")] = ("".join(node.itertext()), node.get("translatable") != "false")
    return found


class EnglishInterface(unittest.TestCase):
    def test_default_strings_are_english_and_chinese_copy_matches(self):
        for edition in ("full", "lite"):
            with self.subTest(edition):
                self.check_copy(strings("values", edition), strings("values-zh", edition))

    def check_copy(self, english, chinese):
        translatable = {name for name, (_, flag) in english.items() if flag}
        self.assertTrue(translatable)
        self.assertEqual(set(chinese) - set(english), set(), "values-zh 里不应有默认语言没有的条目")
        self.assertEqual(translatable - set(chinese), set(), "每条可翻译的英文都要有中文")
        for name in translatable:
            text, _ = english[name]
            self.assertIsNone(HAN.search(text.replace(CHINESE_ALLOWED.get(name, "\0"), "")), f"英文资源里有中文：{name}")
            self.assertEqual(sorted(FORMAT.findall(text)), sorted(FORMAT.findall(chinese[name][0])), f"占位符不一致：{name}")
            self.assertEqual(text.count("\\n"), chinese[name][0].count("\\n"), f"换行数不一致：{name}")

    def test_runtime_table(self):
        seen = set()
        rows = 0
        for line in (ROOT / "app/src/main/assets/i18n/runtime_en.tsv").read_text(encoding="utf-8").splitlines():
            if not line or line.startswith("#"):
                continue
            rows += 1
            chinese, sep, english = line.partition("\t")
            self.assertEqual(sep, "\t", line)
            self.assertNotIn("\t", english, line)
            self.assertNotIn(chinese, seen, f"重复：{chinese}")
            seen.add(chinese)
            self.assertTrue(CHINESE_SIDE.search(chinese), f"左列应为中文：{line}")
            self.assertIsNone(HAN.search(english), f"右列不应有中文：{line}")
            self.assertEqual(sorted(PLACEHOLDER.findall(chinese)), sorted(PLACEHOLDER.findall(english)), line)
            self.assertIsNone(re.search(r"\{\d+\}\{\d+\}", chinese), f"两个可变内容不能紧挨着：{line}")
        self.assertGreater(rows, 400)

    def test_offline_cities_have_english_names(self):
        for line in (ROOT / "app/src/main/assets/offline_cities.tsv").read_text(encoding="utf-8").splitlines():
            if line.startswith("#"):
                continue
            fields = line.split("\t")
            self.assertEqual(len(fields), 6, line)
            self.assertTrue(fields[5].strip(), line)
            self.assertIsNone(HAN.search(fields[5]), line)

    def test_language_rows_present(self):
        english, chinese = strings("values"), strings("values-zh")
        self.assertEqual(english["language_chinese"], ("简体中文", False))
        self.assertEqual(english["language_english"], ("English", False))
        self.assertEqual(chinese["language_title"][0], "语言 / Language")
        self.assertEqual(english["language_title"][0], "Language / 语言")
        config = (RES / "xml/locales_config.xml").read_text(encoding="utf-8")
        self.assertIn('android:name="en"', config)
        self.assertIn('android:name="zh-CN"', config)


if __name__ == "__main__":
    unittest.main()

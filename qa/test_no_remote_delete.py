"""守住一条产品规则：应用只上传和取回，任何情况下都不删除 Telegram 里的内容。"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# 共用代码、专业版和简洁版都要检查。
SOURCES = [ROOT / "app/src" / part / "java" for part in ("main", "full", "lite")]
# DeleteFile 只清理本机的下载缓存，不影响 Telegram 里的消息，单独放行。
# TDLib 自带的接口清单会列出全部功能，这里只检查应用自己写的代码有没有用到。
GENERATED = "org/drinkless/tdlib"
FORBIDDEN = re.compile(
    r"deleteMessages?\b|deleteChat|deleteForumTopic|deleteBusinessMessages|deleteStory|deleteAllMessages|"
    r"TdApi\.Delete(?!File\()|clearHistory|deleteRevokedBot|editMessageMedia", re.I)


class NoRemoteDelete(unittest.TestCase):
    def test_app_never_deletes_telegram_content(self):
        checked = 0
        names = set()
        for path in (path for source in SOURCES for path in source.rglob("*")):
            if path.suffix not in (".kt", ".java") or GENERATED in path.as_posix():
                continue
            checked += 1
            names.add(path.name)
            found = FORBIDDEN.search(path.read_text(encoding="utf-8"))
            self.assertIsNone(found, f"{path.name} 出现删除 Telegram 内容的调用：{found and found.group()}")
        self.assertGreater(checked, 50)
        self.assertLessEqual({"TelegramSender.kt", "TdlibArchive.kt", "TdlibEngine.kt", "EditionFeatures.kt"}, names)

    def test_rule_catches_known_calls(self):
        for sample in ('"/deleteMessage"', "TdApi.DeleteMessages(", "TdApi.DeleteChatHistory(", '"deleteMessages"'):
            self.assertIsNotNone(FORBIDDEN.search(sample), sample)
        self.assertIsNone(FORBIDDEN.search("TdApi.DeleteFile(id)"))


if __name__ == "__main__":
    unittest.main()

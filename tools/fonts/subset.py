"""从官方字体裁出界面标题和按钮用到的字，改名后放进应用。界面文案有新字时重新运行。

用法：python tools/fonts/subset.py 霞鹜文楷.ttf 得意黑.ttf 站酷快乐体.ttf
需要 fonttools。未收录的字由系统字体补上，不会显示成方框。
"""
from pathlib import Path
import re
import sys

from fontTools import subset
from fontTools.ttLib import TTFont

SRC = Path(__file__).resolve().parents[2] / "app/src"
ROOT = SRC / "main"
NAMES = ("skin_paper", "skin_darkroom", "skin_soda")


def characters():
    text = [p.read_text(encoding="utf-8") for p in SRC.glob("[mfl]*/res/values-zh/*.xml")]
    text += [re.sub(r"//.*|/\*[\s\S]*?\*/", "", p.read_text(encoding="utf-8")) for p in SRC.glob("[mfl]*/java/com/local/tgphotosync/*.kt")]
    return {ord(c) for c in "".join(text) if ord(c) > 32} | set(range(32, 127)) | {ord(c) for c in "，。、；：？！「」（）—…·《》％℃年月日时分秒周星期一二三四五六七八九十上下午晨晚今昨天"}


def main(sources):
    wanted = characters()
    for source, name in zip(sources, NAMES):
        options = subset.Options(layout_features=["kern", "mark", "liga"], hinting=False, notdef_outline=True, name_IDs=[0, 1, 2, 3, 4, 5, 6, 13, 14])
        font = subset.load_font(source, options)
        cutter = subset.Subsetter(options)
        cutter.populate(unicodes=wanted)
        cutter.subset(font)
        # 开源字体许可要求修改后的版本不能沿用保留名称。
        family = "TgPhotoLy " + name.removeprefix("skin_").title()
        for record in font["name"].names:
            if record.nameID in (1, 3, 4):
                record.string = family
            elif record.nameID == 6:
                record.string = family.replace(" ", "")
        target = ROOT / "res/font" / (name + ".ttf")
        font.save(target)
        print(name, len(TTFont(target).getBestCmap()), "字", target.stat().st_size // 1024, "KB")


if __name__ == "__main__":
    main(sys.argv[1:4])

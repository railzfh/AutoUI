"""Rebuild the AutoUI CJK font from the upstream Noto Sans SC variable TTF."""

import argparse
import json
import unicodedata
from pathlib import Path

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont


ASSETS = Path(__file__).resolve().parents[1] / "src/main/resources/assets/autoui"
NEW_NAMES = {
    1: "AutoUI CJK",
    3: "AutoUI CJK Regular",
    4: "AutoUI CJK Regular",
    6: "AutoUICJK-Regular",
    16: "AutoUI CJK",
}


def chinese(character):
    code_point = ord(character)
    return (0x3000 <= code_point <= 0x303F or 0xFF00 <= code_point <= 0xFFEF
            or unicodedata.name(character, "").startswith(("CJK ", "KANGXI RADICAL")))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("upstream_ttf", type=Path)
    args = parser.parse_args()
    labels = json.loads((ASSETS / "lang/zh_cn.json").read_text(encoding="utf-8"))
    required = {ord(char) for label in labels.values() for char in label if chinese(char)}
    with TTFont(args.upstream_ttf, recalcTimestamp=False) as font:
        missing = required - font.getBestCmap().keys()
        if missing:
            parser.error("Upstream font is missing: " + "".join(map(chr, sorted(missing))))
        instantiateVariableFont(font, {"wght": 400}, inplace=True, updateFontNames=True)
        options = subset.Options()
        options.name_IDs = [0, 1, 2, 3, 4, 5, 6, 13, 14, 16, 17]
        builder = subset.Subsetter(options=options)
        builder.populate(unicodes=required)
        builder.subset(font)
        for name in font["name"].names:
            if name.nameID in NEW_NAMES:
                name.string = NEW_NAMES[name.nameID].encode(name.getEncoding())
        font.save(ASSETS / "font/autoui_cjk.ttf")
    print(f"Saved {len(required)} Chinese glyphs to AutoUI CJK")


if __name__ == "__main__":
    main()

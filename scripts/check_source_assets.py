"""Release invariant: no book-source files or embedded rule data in the app."""
from hashlib import sha256
from pathlib import Path
import re
import sys
from zipfile import ZipFile

FONTS = {
    "assets/fonts/LXGWWenKai-Regular.ttf": "39ad71264b588165b469e35e6afb162a378dacd1f95348160240ba9038ac3009",
    "assets/fonts/SourceHanSansSC-Normal.otf": "69a090057ee75936451397c038da6d32194e45bbf878ef674dddc0d5f0621ce5",
}
LICENSES = {"assets/fonts/LXGW-WenKai-OFL.txt": b"LXGW", "assets/fonts/SourceHanSans-OFL.txt": b"Adobe"}

# Only data and static UI resources that belong to the reader are distributed.
# Review additions here, even when the data file uses a non-JSON extension.
READER_DATA = {
    *FONTS, *LICENSES,
    "assets/fonts/LegadoRareHan-NOTICE.txt", "assets/fonts/LegadoRareHan.ttf",
    "assets/lexicon/cedict-NOTICE.txt", "assets/lexicon/cedict.tsv.gz",
    "assets/lexicon/opencc-LICENSE.txt", "assets/lexicon/opencc-t2s.inc",
    "assets/wifi-transfer.html",
    "res/raw/visible_chapter.js", "res/raw/visible_shelf.js",
}
RULE = re.compile(rb'"bookSourceUrl"\s*:\s*"[^"]+"')


def check(name, data):
    if name in FONTS and sha256(data).hexdigest() != FONTS[name]:
        raise SystemExit(f"Unexpected or incomplete font: {name}")
    if name in LICENSES and not (LICENSES[name] in data and b"SIL OPEN FONT LICENSE" in data.upper()):
        raise SystemExit(f"Missing copyright or license: {name}")
    if name.startswith(("assets/", "res/raw/", "res/raw-")) and name not in READER_DATA:
        raise SystemExit(f"Unapproved reader data file: {name}. Do not bundle book sources.")
    if RULE.search(data.replace(b'\\"', b'"')):
        raise SystemExit(f"Bundled book source in {name}")


def check_bundle(bundle):
    if not (FONTS.keys() | LICENSES.keys()).issubset(bundle.namelist()):
        raise SystemExit("Missing bundled reading font or license")
    for name in bundle.namelist():
        if name.endswith("/"):
            continue
        if name.startswith(("assets/", "res/raw/", "res/raw-")) or name.endswith((".dex", ".json", ".arsc")):
            check(name, bundle.read(name))


if __name__ == "__main__":
    if len(sys.argv) > 1:
        with ZipFile(sys.argv[1]) as package:
            check_bundle(package)
    else:
        root = Path(__file__).resolve().parents[1]
        for name in (*FONTS, *LICENSES):
            if not (root / "app/src/main" / name).is_file():
                raise SystemExit(f"Missing reading resource: {name}")
        for module in ("assistant", "app"):
            for build in ("main", "release"):
                base = root / module / "src" / build
                for folder in [base / "assets", *(base / "res").glob("raw*")]:
                    for path in folder.rglob("*"):
                        if path.is_file() and path.name != ".DS_Store":
                            check(path.relative_to(base).as_posix(), path.read_bytes())
    print("PASS no bundled book sources")

"""Check the signed phone build and create the optional mirror feed alongside it."""
from pathlib import Path
import hashlib
import json
import os
import re
import shutil
import sys
import zipfile

work, dest = map(Path, sys.argv[1:3])
abi = sys.argv[3]
apk = work / "phone.apk"
info = (work / "badging.txt").read_text()
match = re.search(r"^package: name='org\.legado\.plus' versionCode='([1-9]\d*)' versionName='(\d+\.\d+\.\d+)'", info)
if not match or "application-debuggable" in info or "android.permission.REQUEST_INSTALL_PACKAGES" not in info:
    sys.exit("Unexpected phone package, permission or version")
version = match[2]
with zipfile.ZipFile(apk) as bundle:
    libs = {f"lib/{abi}/libplus{part}.so" for part in ("mobi", "pages", "reader")}
    if {p for p in bundle.namelist() if p.startswith("lib/")} != libs:
        sys.exit("Unexpected native reader libraries")
    # A release should not contain this builder's absolute paths.
    local_paths = {Path(__file__).resolve().parents[1], Path.home() / ".cargo"}
    for key in ("CARGO_HOME", "KINDLE_ROOT", "PLUS_PARSER_BUILD"):
        if os.environ.get(key):
            local_paths.add(Path(os.environ[key]).resolve())
    for name in libs:
        data = bundle.read(name)
        if any(os.fsencode(path) + b"/" in data for path in local_paths if path.parent != path):
            sys.exit(f"Local build path in {name}")
    if any(p.endswith((".crt", ".key", ".jks", "/local.xml")) for p in bundle.namelist()):
        sys.exit("Unexpected lab assets")
    if any(name.startswith("assets/stories/") for name in bundle.namelist()):
        sys.exit("Bundled story in phone APK")
    excluded = ("DavReplay;", "127.0.0.1:18927", "Lorg/legado/plus/Stories;", "短篇书房", "今日试读",
                "海岛来信", "山野手记", "橘子汽水", "月球旅店", "雨停以前", "风过田野", "春日邮局")
    for name in bundle.namelist():
        if re.fullmatch(r"classes[0-9]*\.dex", name):
            dex = bundle.read(name)
            if any(marker.encode() in dex for marker in excluded):
                sys.exit("Lab code or story in phone APK")
name = f"Legado-plus-for-Android-v{version}-{abi}.apk"
sha = hashlib.sha256(apk.read_bytes()).hexdigest()
feed = {"tag_name": "v"+version, "prerelease": False, "draft": False,
        "body": os.environ.get("PLUS_RELEASE_NOTES", "")[:3000],
        "assets": [{"name": name, "size": apk.stat().st_size, "digest": "sha256:"+sha}]}
shutil.copyfile(apk, dest / name)
(dest / (name + ".sha256")).write_text(f"{sha}  {name}\n")
(dest / f"update-{abi}.json").write_text(json.dumps(feed, ensure_ascii=False, indent=2)+"\n")
print(dest / name, sha)

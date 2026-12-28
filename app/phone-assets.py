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
    if any(p.endswith((".crt", ".key", ".jks", "/local.xml")) for p in bundle.namelist()):
        sys.exit("Unexpected lab assets")
    if b"DavReplay;" in bundle.read("classes.dex") or b"127.0.0.1:18927" in bundle.read("classes.dex"):
        sys.exit("Lab code in phone APK")
name = f"Legado-plus-for-Android-v{version}-{abi}.apk"
sha = hashlib.sha256(apk.read_bytes()).hexdigest()
feed = {"tag_name": "v"+version, "prerelease": False, "draft": False,
        "body": os.environ.get("PLUS_RELEASE_NOTES", "")[:3000],
        "assets": [{"name": name, "size": apk.stat().st_size, "digest": "sha256:"+sha}]}
shutil.copyfile(apk, dest / name)
(dest / (name + ".sha256")).write_text(f"{sha}  {name}\n")
(dest / f"update-{abi}.json").write_text(json.dumps(feed, ensure_ascii=False, indent=2)+"\n")
print(dest / name, sha)

"""Combine the two local manifests for the SDK-only check (no Gradle required)."""
from pathlib import Path
import sys
import re
from xml.etree import ElementTree as ET

root = Path(__file__).resolve().parents[1]
path = Path(sys.argv[1])
lab = sys.argv[2] == "lab"
android = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", android)
a = "{"+android+"}"
template = ET.parse(path)
m = ET.parse(root / "app/src/main/AndroidManifest.xml")
m.getroot().set("package", "org.legado.plus.lab" if lab else "org.legado.plus")
gradle = (root / "app/build.gradle.kts").read_text()
m.getroot().set(a+"versionCode", re.search(r'versionCode\s*=\s*(\d+)', gradle)[1])
m.getroot().set(a+"versionName", re.search(r'versionName\s*=\s*"([^"]+)"', gradle)[1])
for provider in m.findall("application/provider"):
    authority = provider.get(a+"authorities")
    provider.set(a+"authorities", authority.replace("${applicationId}", m.getroot().get("package")))
m.getroot().insert(0, template.find("uses-sdk"))
app = m.find("application")
for node in ET.parse(root / "assistant/src/main/AndroidManifest.xml").getroot():
    if node.tag == "application":
        app.extend(node)
    else:
        m.getroot().insert(1, node)
if lab:
    app.set(a+"debuggable", "true")
    app.set(a+"networkSecurityConfig", template.find("application").attrib[a+"networkSecurityConfig"])
assert [v.get(a+"name") for v in app if v.get(a+"exported") == "true"] == ["org.legado.plus.HomeActivity"]
m.write(path, encoding="utf-8")

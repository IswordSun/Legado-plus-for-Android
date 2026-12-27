"""Combine the two local manifests for the SDK-only check (no Gradle required)."""
from pathlib import Path
import sys
from xml.etree import ElementTree as ET

root = Path(__file__).resolve().parent
path = Path(sys.argv[1])
lab = sys.argv[2] == "lab"
android = "http://schemas.android.com/apk/res/android"
ET.register_namespace("android", android)
a = "{"+android+"}"
template = ET.parse(path)
m = ET.parse(root / "app/src/main/AndroidManifest.xml")
m.getroot().set("package", "org.legado.plus.lab" if lab else "org.legado.plus")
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

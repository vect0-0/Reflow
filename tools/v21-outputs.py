"""A08: independently read back this suite's synthetic conversions. Requires Pillow + pypdfium2."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from html.parser import HTMLParser

import pypdfium2 as pdfium
from PIL import Image

if not __debug__:
    raise RuntimeError("Output verification requires assertions")

adb = Path(os.getenv("ANDROID_HOME",Path.home()/"Library/Android/sdk"))/"platform-tools/adb"
if sys.argv[1] == "--handset-dir":
    directory, output, main_sha, test_sha = sys.argv[2:]
    if not re.fullmatch(r"cache/perf-delivery-[0-9]+/v21-output", directory):
        raise ValueError("Expected an isolated output directory")
    target = ["-d"]
    def shell(*args):
        return subprocess.check_output([adb, *target, "shell", *args], text=True, timeout=30).strip()
    serial = shell("getprop","ro.product.model").replace("_","-")
    if serial != "DVC-AN20":
        raise RuntimeError("Unexpected handset")
    for package, sha in [("cn.yuegou.app",main_sha),("cn.yuegou.app.test",test_sha)]:
        path = re.fullmatch(r"package:(/data/app/[\w/+=.-]+\.apk)",shell("pm","path",package))
        if not path or shell("sha256sum",path[1]).split()[0] != sha:
            raise RuntimeError("Candidate changed")
else:
    serial, output = sys.argv[1:]
    assert re.fullmatch(r"emulator-[0-9]+",serial)
    target = ["-s",serial]
    directory = "cache/v21-output"
root = Path(output)
root.mkdir(exist_ok=False,parents=True)
matrix = {"PDF":"png txt md", "TXT":"pdf md", "WEB":"pdf md txt", "MARKDOWN":"pdf html txt", "IMAGE":"pdf"}
summary = {}
for source, formats in matrix.items():
    for ext in formats.split():
        name = f"{source}.{ext}"
        data = subprocess.check_output([adb,*target,"exec-out","run-as","cn.yuegou.app",
                                        "cat",directory+"/"+name],timeout=20)
        assert data and not data.startswith(b"cat:") and b"DO_NOT_COPY" not in data, name
        path = root/name
        path.write_bytes(data)
        if ext == "pdf":
            doc = pdfium.PdfDocument(data)
            assert len(doc) == (2 if source=="IMAGE" else 1)
            for page in doc:
                raster = page.render(scale=1).to_pil().convert("RGB")
                assert min(channel[0] for channel in raster.getextrema()) < 185
                content = page.get_textpage().get_text_bounded()
                assert "DO_NOT_COPY" not in content, name
                if source != "IMAGE":
                    assert "Latency" in content
            doc.close()
        elif ext == "png":
            image = Image.open(io.BytesIO(data))
            image.load()
            assert image.width==256 and image.convert("RGB").getpixel((128,128))==(255,0,0)
        else:
            text = data.decode("utf-8")
            assert "Latency" in text
            if ext=="html":
                parser = HTMLParser()
                parser.feed(text)
                parser.close()
                assert "<h1>Latency</h1>" in text
        summary[name] = hashlib.sha256(data).hexdigest()
assert len(summary) == 12
(root/"verified.json").write_text(json.dumps(summary,indent=2)+"\n")
print(serial,len(summary),"outputs verified")

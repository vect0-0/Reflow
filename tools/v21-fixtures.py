"""A00 corpus, reportlab 4.4.10 + Pillow. Run from repository root."""
import hashlib
import json
import random
from pathlib import Path

from PIL import Image
from reportlab.lib.pdfencrypt import StandardEncryption
from reportlab.pdfgen.canvas import Canvas

root = Path("build/a00")
root.mkdir(parents=True, exist_ok=True)
rng = random.Random(21)


def corpus(name, pages, mixed=False, scan=False, image=False, encrypted=False):
    protection = StandardEncryption("test21", canCopy=0, strength=128) if encrypted else None
    output = Canvas(str(root / name), invariant=1, pageCompression=1, encrypt=protection)
    for n in range(1, pages + 1):
        w, h = (792, 612) if mixed and n % 2 == 0 else (612, 792)
        output.setPageSize((w, h))
        if image or scan:
            raster = Image.frombytes("RGB", (1024, 1024), rng.randbytes(3 * 1024**2))
            output.drawInlineImage(raster, 30, 60, w - 60, h - 120)
        if not scan:
            output.drawString(35, h - 40, f"Search latency | Evaluation | {n}/{pages}")
            output.drawRightString(w - 35, h / 2, f"P{n} : E = mc^2")
            if not image:
                for i in range(24):
                    line = "Compare latency." if n == 7 and i in (5, 16) else (
                        f"{n}.{i}  Throughput {n*i}  |  search accuracy {100 - i / 4:.2f}%"
                    )
                    output.drawString(35, h - 80 - 18 * i, line)
        output.showPage()
    output.save()


def repeat(name, pattern, size):
    data = pattern.encode()
    with (root / name).open("wb") as f:
        group = data * max(1, 65536 // len(data))
        while f.tell() + len(group) <= size:
            f.write(group)
        f.write(data * ((size - f.tell()) // len(data)))
        f.write(b" " * (size - f.tell()))


corpus("paper.pdf", 68)
corpus("mixed.pdf", 48, mixed=True)
corpus("scan.pdf", 1, scan=True)
corpus("pages.pdf", 10000)
repeat("long.txt", "跨界定位x", 10_000_000)
repeat("record.txt", "精度 / 速度 0.875, 延迟 21ms\r\n" * 32, 500_000_000)
repeat("readme.md", "# 延迟\n~~~kt\nval t = 21\n~~~\n$$E=mc^2$$\n|x|y|\n|---|---|\n|1|2|\n", 100_000_000)
for index in range(8):
    Image.frombytes("RGB", (2048, 2048), rng.randbytes(2048**2*3)).save(root / f"{index}.png")
(root / "article.html").write_text(
    "<!doctype html><meta charset=utf-8><article><h1>延迟测试</h1><p>比较不同配置的延迟与召回率。</p>"
    "<pre><code>print(21)</code></pre>" +
    "".join(f'<img alt="图{n}" src="{n}.png">' for n in range(8)) + "</article>", encoding="utf-8")
corpus("protected.pdf", 65, encrypted=True, image=True)
corpus("large.pdf", 254, image=True)
for path in sorted(root.iterdir()):
    if not path.is_file():
        continue
    with path.open("rb") as stream:
        print(json.dumps([path.name, path.stat().st_size, hashlib.file_digest(stream, "sha256").hexdigest()]))

import sys, os, base64, pathlib
sys.path.insert(0, str(pathlib.Path.home() / ".aki/tmp/mishi-toolchain/python-libs"))
from playwright.sync_api import sync_playwright
from PIL import Image
import io

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "icons"
RES = ROOT / "android" / "res"

with sync_playwright() as p:
    b = p.chromium.launch(channel="chrome", headless=True, args=["--allow-file-access-from-files"])
    pg = b.new_page(viewport={"width": 600, "height": 600})
    errs = []
    pg.on("pageerror", lambda e: errs.append(str(e)))
    pg.goto((OUT / "icon.html").as_uri())
    pg.wait_for_timeout(1200)
    data = {m: pg.evaluate(f"window.render('{m}')") for m in ("square", "round", "bare")}
    print("errors", errs)
    b.close()

def img(mode):
    return Image.open(io.BytesIO(base64.b64decode(data[mode].split(",", 1)[1]))).convert("RGBA")

sq, rnd, bare = img("square"), img("round"), img("bare")
for n in (512, 192, 144, 96, 72, 48):
    sq.resize((n, n), Image.LANCZOS).save(OUT / f"icon-{n}.png")
print("web icons ok")

mip = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
for k, n in mip.items():
    d = RES / f"mipmap-{k}"
    d.mkdir(parents=True, exist_ok=True)
    sq.resize((n, n), Image.LANCZOS).save(d / "ic_launcher.png")
    rnd.resize((n, n), Image.LANCZOS).save(d / "ic_launcher_round.png")
    # icono adaptativo: primer plano con margen seguro (66%)
    fg = Image.new("RGBA", (n, n), (0, 0, 0, 0))
    inner = bare.resize((int(n * 0.66), int(n * 0.66)), Image.LANCZOS)
    fg.paste(inner, ((n - inner.width) // 2, (n - inner.height) // 2), inner)
    fg.save(d / "ic_launcher_foreground.png")
print("mipmaps ok")

import sys, os, pathlib
sys.path.insert(0, str(pathlib.Path(__file__).parent / "python-libs"))
from playwright.sync_api import sync_playwright
ROOT = pathlib.Path(os.path.expanduser("~/Desktop/APK/BlueTalkie"))
OUT = pathlib.Path(os.path.expanduser("~/.aki/tmp/bt")); OUT.mkdir(exist_ok=True)
scenes = sys.argv[1:] or ["main","tx","rx","radar","group","menu","gate","call"]
with sync_playwright() as p:
    b = p.chromium.launch(channel="chrome", headless=True, args=["--allow-file-access-from-files"])
    ctx = b.new_context(viewport={"width":412,"height":915}, device_scale_factor=2, locale="es-ES", has_touch=True, is_mobile=True)
    logs=[]
    for s in scenes:
        pg = ctx.new_page()
        pg.on("console", lambda m: logs.append(s+" "+m.type+": "+m.text))
        pg.on("pageerror", lambda e: logs.append(s+" PAGEERROR: "+str(e)))
        qs = {"rx":"?scene=rx","group":"?scene=group","gate":"?perms=no","radar2":"?scene=radar2"}.get(s,"")
        pg.goto((ROOT/"index.html").as_uri()+qs); pg.wait_for_timeout(1200)
        if s=="tx":
            box=pg.locator("#ptt").bounding_box(); pg.mouse.move(box["x"]+box["width"]/2, box["y"]+box["height"]/2); pg.mouse.down(); pg.wait_for_timeout(700)
        elif s=="rx": pg.wait_for_timeout(800)
        elif s in ("radar","radar2"): pg.click("#kRadar"); pg.wait_for_timeout(1800)
        elif s=="group": pg.click("#kGroup"); pg.wait_for_timeout(900)
        elif s=="menu": pg.click("#kMenu"); pg.wait_for_timeout(900)
        elif s=="call": pg.evaluate("MOCK.call('Marta')"); pg.wait_for_timeout(500)
        pg.screenshot(path=str(OUT/f"{s}.png")); print("shot", s)
        pg.close()
    print("\n".join(logs) or "no console output")

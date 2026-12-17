"""Play local HTML and immutable Site paths in isolated mobile Chrome. No real network, accounts or shares."""
import argparse
from collections import Counter
from hashlib import sha256
import json
import re
from pathlib import Path
import subprocess
import textwrap
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit, parse_qs

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parent.parent
ORIGIN = "https://offline-test.taku.site"
UA = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 Chrome/133.0.0.0 Mobile Safari/537.36"


def inspect_release(folder):
    report = json.loads((folder / "report.json").read_text())
    routes = {}
    for row in report["files"]:
        path = row["logicalPath"]
        src = folder / "sites/dist/assets" / path.lstrip("/")
        assert sha256(src.read_bytes()).hexdigest() == row["sha256"]
        kind = src.suffix
        if kind == ".html":
            path = path.removesuffix("index.html")
        if kind == ".png":
            path = "/__taku/assets/by-path" + path
        mime = {".glb": "model/gltf-binary", ".png": "image/png", ".html": "text/html"}[kind]
        routes[path] = (src, mime)
    return report, routes


def app_document(html, assets):
    # Exercise the real pre-handler in the same position as GameView.openGame.
    source = (ROOT.parent / "app/src/GameView.java").read_text()
    hook = textwrap.dedent(source.split('String HOOK = """', 1)[1].split('"""', 1)[0]).lstrip("\n")
    data = html.read_bytes()
    for fmt in json.loads((assets / "preview-formats.json").read_text()):
        start, end = fmt["headSize"], len(data) - fmt["tail"]["size"]
        digest = sha256(data[:start]).hexdigest()
        if digest in fmt["heads"]:
            assert sha256(data[end:]).hexdigest() == fmt["tail"]["hash"]
            n = str(fmt["heads"].index(digest) + 1)
            head = (assets / "preview-head.html").read_text().replace("@@COUNT@@", n).replace("<head>", "<head>" + hook)
            return head.encode() + data[start:end] + (assets / "preview-tail.html").read_bytes()
    raise AssertionError("Unexpected preview format")


def exercise(browser, routes, path, count, name, args, outage=False, all_toys=False, local=False):
    context = browser.new_context(viewport={"width": 390, "height": 844}, is_mobile=True,
                                  has_touch=True, user_agent=UA, service_workers="block")
    blocked, errors = [], []
    unavailable = outage
    requests = Counter()
    actions = []
    share_action = "https://claw.invalid/share"
    origin = "https://" + "a" * 40 + ".claw.invalid" if local else ("https://x.taku.site" if name == "old-link" else ORIGIN)
    url = origin + path

    def local_response(route):
        req = route.request
        u = urlsplit(req.url)
        if local and req.url == share_action and req.method == "GET" and req.is_navigation_request():
            actions.append(req.url)
            return route.fulfill(status=204)
        if req.method != "GET" or u.scheme + "://" + u.netloc != origin or u.path not in routes:
            blocked.append(u.path[:80])
            return route.abort()
        src, mime = routes[u.path]
        requests[u.path] += 1
        if local:
            return route.fulfill(body=app_document(src, args.assets), content_type=mime)
        if unavailable and mime == "image/png":
            return route.fulfill(status=503, json={"error":"site_quota_unavailable"},
                                 headers={"Retry-After":"1", "Cache-Control":"private, no-store"})
        return route.fulfill(path=src, content_type=mime)

    context.route("**/*", local_response)
    context.add_init_script("""window.shares=[];
      Object.defineProperty(navigator, 'share', {value: async data=>{
        shares.push({url:data.url, active:navigator.userActivation.isActive});
      }});""")
    page = context.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.set_default_timeout(60000)
    loc = page.locator

    def shot(stage):
        assert not re.search(r"[\u3400-\u9fff]", loc("body").inner_text()), stage
        assert page.evaluate("document.documentElement.lang==='en' && document.title==='Claw Club'")
        assert page.evaluate("['.brand b','#hint','#share'].every(s=>{let el=document.querySelector(s);return el.scrollWidth<=el.clientWidth+1})"), stage
        if args.proof:
            page.screenshot(path=args.proof / f"{name}-{stage}.png")

    def share(selector):
        if local:
            with page.expect_response(lambda r: r.url == share_action, timeout=6000):
                loc(selector).tap()
            assert page.url == url
        else:
            loc(selector).tap()

    try:
        assert not context.cookies()
        assert page.goto(url if local else url + "?ignored=secret&set=87654321#fragment", wait_until="networkidle").ok
        loc("#loader").wait_for(state="hidden")
        assert loc("#count").inner_text() == f"0/{count}"
        assert page.evaluate("document.body.scrollWidth<=innerWidth && !!document.querySelector('#game').getContext('webgl2')")
        assert loc("#share").inner_text().strip() == "Share"
        assert "Tap a toy" in loc("#hint").inner_text()
        shot("ready")
        if local:
            loc("#share").evaluate("el=>el.click()")
            assert not actions and not loc("#panel").is_visible()
        share("#share")
        assert page.evaluate("shares") == ([] if local else [{"url": url, "active": True}])
        loc("#closet").tap()
        assert loc(".piece").count() == count
        if outage:
            loc("#grid canvas[data-model-thumb]").first.wait_for()
        share("#invite")
        if local:
            assert not loc("#whatsapp,#copy").count()
        else:
            href = loc("#whatsapp").get_attribute("href")
            assert href.startswith("whatsapp://send?text=")
            assert parse_qs(urlsplit(href).query)["text"][0].splitlines()[-1] == url
        loc("#closePanel").tap()
        total = count if all_toys else 1
        for i in range(total):
            loc("#closet").tap()
            loc(f'.piece[data-k="{i}"]').tap()
            loc("#go").tap()
            loc("#again").wait_for()
            assert loc("#count").inner_text() == f"{i + 1}/{count}"
            if i == 0:
                # Restore the mock while automatic retries are still active. Rotating and
                # taking screenshots can outlast the retry budget on a software GPU.
                if outage:
                    assert not loc("#flip").is_visible()
                    loc("#retryOriginal").wait_for()
                    unavailable = False
                    # Retry automatically after an outage. Older pages required a tap here.
                    loc("#flip").wait_for(state="visible", timeout=8000)
                assert loc("#caption").inner_text() == "Toy #1"
                assert loc("#again").inner_text() == "Play again"
                assert "Share on WhatsApp" in loc("#whatsapp").inner_text()
                shot("grab")
                prize = loc("#prize")
                b = prize.bounding_box()
                before = prize.screenshot()
                page.mouse.move(b["x"] + b["width"] * .3, b["y"] + b["height"] * .42)
                page.mouse.down()
                page.mouse.move(b["x"] + b["width"] * .58, b["y"] + b["height"] * .42, steps=3)
                page.mouse.up()
                assert prize.screenshot() != before
                shot("rotate")
                loc("#flip").tap()
                assert loc("#sticker").evaluate("el=>!el.hidden && el.naturalWidth>0")
                shot("original")
                loc("#flip").tap()
                assert prize.is_visible()
                if local:
                    assert loc("#whatsapp").get_attribute("href") == share_action
                    share("#whatsapp")
                    assert actions == [share_action] * 3
                else:
                    href = loc("#whatsapp").get_attribute("href")
                    assert parse_qs(urlsplit(href).query)["text"][0].splitlines()[-1] == url
            loc("#again").tap()
        loc("#closet").tap()
        assert loc(".piece:not(.locked)").count() == total
        shot("collection")
        if not local:
            models = [n for path,n in requests.items() if path.endswith(".glb")]
            assert len(models) == count and all(n == 1 for n in models), requests
            if not outage:
                assert all(n == 1 for path,n in requests.items() if path.endswith(".png")), requests
        assert not blocked and not errors, (blocked, errors)
        print(json.dumps(dict(test=name, count=count, collected=total, mockedShares=not local,
                              mockedMaterialsOutage=outage, gameViewHook=len(actions), offSite=blocked)), flush=True)
    finally:
        context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--proof", type=Path, help="new directory for screenshots")
    parser.add_argument("--release", type=Path, help="optional additional pack.mjs output directory to play")
    parser.add_argument("--all", action="store_true", help="grab all eight synthetic toys")
    args = parser.parse_args()
    if args.proof:
        args.proof.mkdir(parents=True, exist_ok=False)
    with TemporaryDirectory() as tmp, sync_playwright() as pw:
        subprocess.run(["node", str(ROOT / "test/fixture.mjs"), tmp], cwd=ROOT, check=True)
        args.assets = Path(tmp)
        subprocess.run(["node", "build.mjs", "--preview-dir", tmp], cwd=ROOT, check=True)
        first, _ = inspect_release(Path(tmp) / "first")
        second, routes = inspect_release(Path(tmp) / "second")
        browser = pw.chromium.launch(channel="chrome", headless=True, args=[
            "--enable-unsafe-swiftshader", "--use-angle=swiftshader", "--disable-background-networking",
            "--host-resolver-rules=MAP * ~NOTFOUND"])
        try:
            local = {"/": (Path(tmp) / "eight/game.html", "text/html")}
            exercise(browser, local, "/", 8, "offline", args, local=True)
            exercise(browser, routes, first["workPath"], 1, "old-link", args)
            exercise(browser, routes, second["workPath"], 8, "new-link", args, all_toys=args.all)
            exercise(browser, routes, second["workPath"], 8, "outage", args, outage=True)
            if args.release:
                current, files = inspect_release(args.release)
                exercise(browser, files, current["workPath"], len(current["models"]), "provided", args)
        finally:
            browser.close()


if __name__ == "__main__":
    main()

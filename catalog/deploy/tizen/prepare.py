#!/usr/bin/env python3
"""Stage a standalone OpenIPTV widget or a directory that opens from file://."""
import argparse
import base64
import os
import re
from pathlib import Path
import shutil

HERE = Path(__file__).resolve().parent
APP = HERE / "app"
STATIC = HERE.parents[1] / "internal/webapp/static"
ASSETS = ("config.xml", "icon.png", "index.html", "config.js", "boot.js", "brand-ring.webp", "brand-loader.js", "state.js", "daypart.js", "format.js", "provider.js",
          "playlist.js", "catalog-cache.js", "startup.js", "qrcode-1.4.4.js", "qrcode.LICENSE", "account.js", "account-storage.js", "account-screen.js",
          "profile-feed.js", "viewing-context.js", "profile-activity.js", "sports.js", "match-mode.js", "home-rows.js", "search-wasm.js", "search.js", "focus.js", "ui.js", "memory.js", "live-directory.js", "editions.js", "favorites.js", "library.js",
          "guide-grid.js", "guide-grid.css", "platform.js", "native.js", "ambient.js", "remote-commands.js", "smart-hub.js", "service/preview.js",
          "player.js", "player-log.js", "live-pause.js", "rating-prompt.js", "settings.js", "launch.js", "launch.css", "library.css", "player.css", "archivo.LICENSE",
          "subtitles.js", "media-tracks.js", "subtitle-feed.js", "subtitle-policy.js", "subtitle-align.js", "subtitle-online.js", "subtitles.css", "settings.css", "artwork.js", "artwork-worker.js", "artwork-gl.js")


def prepare(destination, fixture_services=False):
    destination.mkdir(parents=True, exist_ok=True)
    if any(destination.iterdir()):
        raise ValueError("choose a new or empty staging directory")
    # Keep config.js independently replaceable. Join only adjacent deferred
    # classic scripts, in document order, so future intervening tags stay put.
    html = (APP / "index.html").read_text(encoding="utf-8")
    bundled = []
    if os.environ.get("OPENIPTV_SPLIT_SCRIPTS") != "1":
        tags = [m for m in re.finditer(r'<script defer src="([\w.-]+\.js)"></script>', html)
                if m.group(1) != "config.js"]
        if tags and all(not html[a.end():b.start()].strip() for a, b in zip(tags, tags[1:])):
            bundled = [m.group(1) for m in tags]
            if any(name not in ASSETS for name in bundled):
                raise ValueError("unknown startup asset")
            code = "\n;\n".join((APP / name).read_text(encoding="utf-8") for name in bundled)
            (destination / "startup-bundle.js").write_text(code, encoding="utf-8")
            html = html[:tags[0].start()] + '<script defer src="startup-bundle.js"></script>' + html[tags[-1].end():]
    version = re.search(r'<widget\b[^>]*\bversion="([0-9][0-9A-Za-z.+-]{0,31})"', (APP / "config.xml").read_text(encoding="utf-8"))
    if version:
        html = html.replace("<title>", '<meta name="openiptv-version" content="' + version.group(1) + '">\n  <title>', 1)
    sources = re.findall(r'<script defer src="([\w.-]+\.js)"></script>', html)
    preloads = "".join(f'  <link rel="preload" as="script" href="{name}">\n' for name in sources)
    (destination / "index.html").write_text(html.replace("</head>", preloads + "</head>"), encoding="utf-8")
    for name in ASSETS:
        if name != "index.html" and name not in bundled:
            (destination / name).parent.mkdir(exist_ok=True)
            shutil.copyfile(APP / name, destination / name)
    # Widgets open from file://, where Chromium treats font files as cross-origin.
    # Inline the variable font so the TV and a desktop browser render the same type.
    font = base64.b64encode((APP / "archivo.woff2").read_bytes()).decode("ascii")
    (destination / "fonts.css").write_text(
        '@font-face{font-family:"Archivo";font-style:normal;font-weight:100 900;font-stretch:62% 125%;'
        'font-display:block;src:url(data:font/woff2;base64,' + font + ') format("woff2")}\n', encoding="utf-8")
    vendor = destination / "vendor"
    vendor.mkdir()
    shutil.copyfile(STATIC / "hls.light-1.7.2.min.js", vendor / "hls.js")
    shutil.copyfile(STATIC / "hls.LICENSE", vendor / "hls.LICENSE")
    shutil.copyfile(STATIC / "Apache-2.0.txt", vendor / "Apache-2.0.txt")
    if fixture_services:
        shutil.copyfile(HERE / "tests/fixtures/services.js", destination / "config.js")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--fixture-services", action="store_true", help="use synthetic account endpoints for browser tests")
    args = parser.parse_args()
    try:
        prepare(args.destination, args.fixture_services)
    except (ValueError, OSError):
        raise SystemExit("Could not stage the app. Check file access and choose an empty destination.") from None

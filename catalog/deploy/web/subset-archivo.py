"""Rebuild the two web font subsets with fonttools==4.69.1 and brotli==1.2.1.

Keep the original /static/archivo.woff2 for old stylesheets and as the source.
The matching license is in /static/archivo.LICENSE. No build-time dependency
is needed when deploying the checked-in fonts.
"""

from hashlib import sha256
from pathlib import Path

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont


STATIC = Path(__file__).resolve().parents[2] / "internal" / "webapp" / "static"
SOURCE = STATIC / "archivo.woff2"


def write_face(name, characters):
    font = TTFont(SOURCE, recalcTimestamp=False)
    options = subset.Options()
    options.hinting = False
    cutter = subset.Subsetter(options=options)
    cutter.populate(unicodes=characters)
    cutter.subset(font)
    # Keep the full range used by the web stylesheet, including stretched
    # display titles and intermediate weights like 620 and 750.
    instantiateVariableFont(font, {"wght": (400, 900), "wdth": (100, 125)}, inplace=True)
    target = STATIC / name
    font.save(target)
    assert set(TTFont(target).getBestCmap()) == characters
    print(f"{name}?v={sha256(target.read_bytes()).hexdigest()[:12]}")


if __name__ == "__main__":
    available = set(TTFont(SOURCE).getBestCmap())
    common = {c for c in available if c <= 0xFF or 0x2000 <= c <= 0x22FF}
    extended = {c for c in available if 0x100 <= c <= 0x36F or 0x1E00 <= c <= 0x1EFF}
    assert common | extended == available, "Update the CSS unicode ranges for new glyphs"
    write_face("archivo-latin.woff2", common)
    write_face("archivo-latin-ext.woff2", extended)

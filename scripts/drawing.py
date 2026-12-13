#!/usr/bin/env python3
# Makes the two pictures of Uraniborg the app shows (day and night) from the website's drawing, cut at ground level.
# The app draws the ground line itself. Needs rsvg-convert and ImageMagick. Run: python3 scripts/drawing.py
import subprocess
from pathlib import Path

ROOT = Path(__file__).parent.parent
SOURCE = ROOT.parent / "site/uraniborg.svg"
RES = ROOT / "app/src/main/res"
WIDTH = 1200

DAY = {
    "#2a2119": "#43352a", "#c96a55": "#c8806a", "#b4533f": "#b4644f", "#6485a0": "#6f8da5", "#e6d7b6": "#eadfc4",
    "#35414f": "#4a5866",
}
# Lit windows, and cream lines instead of ink.
NIGHT = {
    "#2a2119": "#d8c9a8", "#c96a55": "#6f4038", "#b4533f": "#5f342e", "#8f3d2f": "#b98a78", "#6485a0": "#36506a",
    "#3b526a": "#2a4058", "#e6d7b6": "#8c8069", "#35414f": "#e3b261", "#c9973a": "#e0b25a",
}


def draw(colors, folder):
    svg = SOURCE.read_text().replace('viewBox="150 14 900 676"', 'viewBox="150 14 900 525"')
    for old, new in colors.items():
        svg = svg.replace(old, new.upper())  # upper case: a new color is never replaced again
    svg = svg.replace("stroke-width: 2.4", "stroke-width: 1.9")
    (RES / folder).mkdir(parents=True, exist_ok=True)
    png = subprocess.run(["rsvg-convert", "-w", str(WIDTH)], input=svg.encode(), stdout=subprocess.PIPE, check=True).stdout
    subprocess.run(["magick", "png:-", "-quality", "92", "-define", "webp:alpha-quality=100", str(RES / folder / "uraniborg.webp")], input=png, check=True)


draw(DAY, "drawable-nodpi")
draw(NIGHT, "drawable-night-nodpi")

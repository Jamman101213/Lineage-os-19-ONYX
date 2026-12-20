#!/usr/bin/env python3
"""Render the flasher's text into flasher/glyphs.bin.

  python tools/render-flasher-text.py FONT.ttf [OUT]

FONT is Roboto-Regular.ttf (Apache 2.0), e.g. pulled from the tablet:
  adb pull /system/fonts/Roboto-Regular.ttf

Format: b"OGLY", u16 count, then per entry: u8 key length, key, u16 width,
u16 height, width*height 8-bit alpha values. Message lines are whole
bitmaps; the percentage is drawn from single characters ("c0".."c9", "c%").
Sizes suit the 800x1280 screen. Roboto on the tablet is a variable font;
the weight axis gives the bold titles.
"""
import os
import struct
import sys

from PIL import Image, ImageDraw, ImageFont

TITLE = 44          # bold, all caps
NOTE = 25
PERCENT = 120
SMALL = 22          # version line, all caps

# key: (text, size, weight, letter spacing in px)
MESSAGES = {
    "preparing": ("GETTING READY\u2026", TITLE, 700, 3),
    "flashing": ("FLASHING\u2026", TITLE, 700, 3),
    "verifying": ("VERIFYING\u2026", TITLE, 700, 3),
    "restarting": ("DONE. RESTARTING\u2026", TITLE, 700, 3),
    "failed": ("UPDATE FAILED", TITLE, 700, 3),
    "restoring": ("RESTORING OLD VERSION\u2026", TITLE, 700, 3),
    "note_keep_on": ("Installing a LineageOS update. Don't turn off your tablet.", NOTE, 400, 0),
    "note_error": ("Your tablet will restart in a moment.", NOTE, 400, 0),
}
# Single characters: "c" + char for the percentage, "s" + char for the
# version line under the title (drawn letter by letter, so any version fits).
PERCENT_CHARS = "0123456789%"
SMALL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-_+ "


def load(font_path, size, weight):
    font = ImageFont.truetype(font_path, size)
    try:
        axes = font.get_variation_axes()
        font.set_variation_by_axes([weight if a["name"] == b"Weight" else a["default"] for a in axes])
    except (OSError, AttributeError):
        pass  # not a variable font: use it as it is
    return font


def render(font_path, text, size, weight=400, spacing=0):
    font = load(font_path, size, weight)
    ascent, descent = font.getmetrics()
    h = ascent + descent
    # Lay out letter by letter so spacing can be added between them.
    xs, x = [], 1
    for c in text:
        xs.append(x)
        x += font.getlength(c) + spacing
    w = int(x - spacing + 2) if text.strip() else int(font.getlength(" ")) + spacing
    img = Image.new("L", (max(w, 1), h), 0)
    d = ImageDraw.Draw(img)
    for c, cx in zip(text, xs):
        d.text((cx, 0), c, font=font, fill=255)
    return img.width, h, img.tobytes()


def main(font_path, out):
    entries = []
    for key, (text, size, weight, spacing) in MESSAGES.items():
        entries.append((key, render(font_path, text, size, weight, spacing)))
    for c in PERCENT_CHARS:
        entries.append(("c" + c, render(font_path, c, PERCENT, 300)))
    for c in SMALL_CHARS:
        entries.append(("s" + c, render(font_path, c, SMALL, 500, 2)))
    blob = bytearray(b"OGLY" + struct.pack("<H", len(entries)))
    for key, (w, h, data) in entries:
        k = key.encode()
        blob += struct.pack("<B", len(k)) + k + struct.pack("<HH", w, h) + data
    with open(out, "wb") as f:
        f.write(blob)
    print("wrote", out, len(blob), "bytes")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    here = os.path.dirname(os.path.abspath(__file__))
    main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else os.path.join(here, "..", "flasher", "glyphs.bin"))

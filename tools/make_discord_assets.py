"""Discord art assets for the Rich Presence card (uploaded once to the Discord application):

* ``app-icon.png`` (1024 px): the application icon, shown next to «Слушает YouTube Music»;
* ``focus.png`` (512 px): the small badge on the cover corner while Focus mode is on;
* ``playing.png`` / ``paused.png`` (512 px): the badge otherwise.

Monochrome, like the app; drawn with Pillow (dev-only dependency).
"""
from __future__ import annotations

from pathlib import Path

from PIL import Image, ImageDraw

OUT = Path(__file__).resolve().parent / "discord_assets"
INK, PAPER = (237, 237, 237, 255), (22, 22, 22, 255)


def disc(size: int, bg) -> tuple[Image.Image, ImageDraw.ImageDraw]:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse((0, 0, size - 1, size - 1), fill=bg)
    return img, d


def focus_mark(d: ImageDraw.ImageDraw, s: float, cx: float, cy: float, color) -> None:
    """Concentric focus ring + bold center core (matches #i-focus-on in desktop/mobile UI)."""
    r_out = 0.34 * s
    t = max(2, int(0.068 * s))
    d.ellipse((cx - r_out, cy - r_out, cx + r_out, cy + r_out), outline=color, width=t)
    r_in = 0.17 * s
    d.ellipse((cx - r_in, cy - r_in, cx + r_in, cy + r_in), fill=color)


def main() -> None:
    OUT.mkdir(exist_ok=True)
    ico = Image.open(Path(__file__).resolve().parent.parent / "xmusic" / "ui" / "xmusic.ico")
    ico.size = max(ico.ico.sizes())
    img = ico.convert("RGBA").resize((1024, 1024), Image.LANCZOS)
    img.save(OUT / "app-icon.png")

    s = 512
    img, d = disc(s, INK)
    focus_mark(d, s, s / 2, s / 2, PAPER)
    img.save(OUT / "focus.png")

    img, d = disc(s, INK)
    tri = [(s * 0.38, s * 0.28), (s * 0.38, s * 0.72), (s * 0.74, s * 0.5)]
    d.polygon(tri, fill=PAPER)
    img.save(OUT / "playing.png")

    img, d = disc(s, INK)
    d.rounded_rectangle((s * 0.32, s * 0.28, s * 0.45, s * 0.72), radius=s * 0.03, fill=PAPER)
    d.rounded_rectangle((s * 0.55, s * 0.28, s * 0.68, s * 0.72), radius=s * 0.03, fill=PAPER)
    img.save(OUT / "paused.png")
    print("written to", OUT)


if __name__ == "__main__":
    main()

"""Generate xMusic's transparent wavy play mark for Windows, Discord and Android."""
from __future__ import annotations

import argparse
import math
from pathlib import Path

from PIL import Image, ImageDraw

SIZE = 1024
SCALE = 4
CENTER = (SIZE / 2, SIZE / 2)
RING_RADIUS = 346
RING_WAVE = 18
RING_WIDTH = 64
RING_LOBES = 6
SAMPLES = 1440
PAPER = (242, 241, 237, 255)
TRIANGLE = ((382.0, 306.0), (382.0, 718.0), (744.0, 512.0))
CORNER_CUT = 24.0


def ring_points(radius_offset: float = 0.0) -> list[tuple[float, float]]:
    cx, cy = CENTER
    points = []
    for i in range(SAMPLES):
        angle = math.tau * i / SAMPLES
        radius = RING_RADIUS + RING_WAVE * math.cos(RING_LOBES * angle + math.pi) + radius_offset
        points.append((cx + radius * math.cos(angle), cy + radius * math.sin(angle)))
    return points


def rounded_triangle_points() -> list[tuple[float, float]]:
    result: list[tuple[float, float]] = []
    count = len(TRIANGLE)
    steps = 18
    for i, vertex in enumerate(TRIANGLE):
        previous = TRIANGLE[(i - 1) % count]
        following = TRIANGLE[(i + 1) % count]
        p_len = math.dist(vertex, previous)
        n_len = math.dist(vertex, following)
        p_dir = ((previous[0] - vertex[0]) / p_len, (previous[1] - vertex[1]) / p_len)
        n_dir = ((following[0] - vertex[0]) / n_len, (following[1] - vertex[1]) / n_len)
        start = (vertex[0] + p_dir[0] * CORNER_CUT, vertex[1] + p_dir[1] * CORNER_CUT)
        end = (vertex[0] + n_dir[0] * CORNER_CUT, vertex[1] + n_dir[1] * CORNER_CUT)
        for step in range(steps + 1):
            t = step / steps
            omt = 1.0 - t
            result.append((omt * omt * start[0] + 2 * omt * t * vertex[0] + t * t * end[0],
                           omt * omt * start[1] + 2 * omt * t * vertex[1] + t * t * end[1]))
    return result


def qpath_rounded_triangle() -> str:
    parts: list[str] = []
    curves = []
    count = len(TRIANGLE)
    for i, vertex in enumerate(TRIANGLE):
        previous = TRIANGLE[(i - 1) % count]
        following = TRIANGLE[(i + 1) % count]
        p_len = math.dist(vertex, previous)
        n_len = math.dist(vertex, following)
        p_dir = ((previous[0] - vertex[0]) / p_len, (previous[1] - vertex[1]) / p_len)
        n_dir = ((following[0] - vertex[0]) / n_len, (following[1] - vertex[1]) / n_len)
        start = (vertex[0] + p_dir[0] * CORNER_CUT, vertex[1] + p_dir[1] * CORNER_CUT)
        end = (vertex[0] + n_dir[0] * CORNER_CUT, vertex[1] + n_dir[1] * CORNER_CUT)
        curves.append((start, vertex, end))
    first = curves[0][0]
    parts.append(f"M {first[0]:.2f},{first[1]:.2f}")
    for i, (_, vertex, end) in enumerate(curves):
        next_start = curves[(i + 1) % count][0]
        parts.append(f"Q {vertex[0]:.2f},{vertex[1]:.2f} {end[0]:.2f},{end[1]:.2f}")
        if i + 1 < count:
            parts.append(f"L {next_start[0]:.2f},{next_start[1]:.2f}")
    parts.append("Z")
    return " ".join(parts)


def sampled_ring_path() -> str:
    points = ring_points()
    return "M " + " L ".join(f"{x:.2f},{y:.2f}" for x, y in points) + " Z"


def android_vector(foreground: bool) -> str:
    ring = sampled_ring_path()
    face = qpath_rounded_triangle()
    header = ('<?xml version="1.0" encoding="utf-8"?>\n'
              '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
              '    android:width="108dp" android:height="108dp"\n'
              f'    android:viewportWidth="{SIZE}" android:viewportHeight="{SIZE}">\n')
    group = ('    <group android:scaleX="0.82" android:scaleY="0.82" '
             f'android:pivotX="{SIZE / 2:.0f}" android:pivotY="{SIZE / 2:.0f}">\n')
    ring_node = (f'    <path android:pathData="{ring}" android:strokeColor="#FFF2F1ED" '
                 f'android:strokeWidth="{RING_WIDTH}" android:strokeLineCap="round" '
                 'android:strokeLineJoin="round" />\n')
    if foreground:
        return (header + group + ring_node
                + f'    <path android:fillColor="#FFF2F1ED" android:pathData="{face}" />\n'
                + '    </group>\n</vector>\n')
    return (header + group + ring_node
            + f'    <path android:fillColor="#FFFFFFFF" android:pathData="{face}" />\n'
            + '    </group>\n</vector>\n')


def build(root: Path) -> None:
    ui = root / "xmusic" / "ui"
    ui.mkdir(parents=True, exist_ok=True)
    icon_png = root / "tools" / "discord_assets" / "app-icon.png"
    icon_png.parent.mkdir(parents=True, exist_ok=True)
    android_res = root / "mobile" / "androidApp" / "src" / "main" / "res"
    (android_res / "drawable").mkdir(parents=True, exist_ok=True)
    (android_res / "mipmap-anydpi-v26").mkdir(parents=True, exist_ok=True)

    high = Image.new("RGBA", (SIZE * SCALE, SIZE * SCALE), (0, 0, 0, 0))
    draw = ImageDraw.Draw(high)
    ring = [(round(x * SCALE), round(y * SCALE)) for x, y in ring_points()]
    ring.append(ring[0])
    draw.line(ring, fill=PAPER, width=RING_WIDTH * SCALE, joint="curve")
    face = [(round(x * SCALE), round(y * SCALE)) for x, y in rounded_triangle_points()]
    draw.polygon(face, fill=PAPER)
    # Resample premultiplied RGBA so transparent black outside the mark cannot
    # bleed into its antialiased white edge as a dark fringe.
    image = high.convert("RGBa").resize((SIZE, SIZE), Image.Resampling.LANCZOS).convert("RGBA")
    px = image.load()
    for y in range(SIZE):
        for x in range(SIZE):
            r, g, b, a = px[x, y]
            if 0 < a < 16:
                px[x, y] = (PAPER[0], PAPER[1], PAPER[2], a)
    image.save(ui / "xmusic-logo.png", optimize=True)
    image.save(icon_png, optimize=True)
    ico_sizes = [(16, 16), (20, 20), (24, 24), (32, 32), (40, 40), (48, 48), (64, 64), (128, 128), (256, 256)]
    image.save(ui / "xmusic.ico", format="ICO", sizes=ico_sizes)

    ring_svg = sampled_ring_path()
    face_svg = qpath_rounded_triangle()
    (ui / "xmusic-logo.svg").write_text(
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{SIZE}" height="{SIZE}" viewBox="0 0 {SIZE} {SIZE}">\n'
        '  <title>xMusic wavy play logo</title>\n'
        f'  <path d="{ring_svg}" fill="none" stroke="#f2f1ed" stroke-width="{RING_WIDTH}" '
        'stroke-linecap="round" stroke-linejoin="round"/>\n'
        f'  <path d="{face_svg}" fill="#f2f1ed"/>\n</svg>\n', encoding="utf-8")

    (android_res / "drawable" / "ic_launcher_foreground.xml").write_text(android_vector(True), encoding="utf-8")
    (android_res / "drawable" / "ic_launcher_monochrome.xml").write_text(android_vector(False), encoding="utf-8")
    (android_res / "mipmap-anydpi-v26" / "ic_launcher.xml").write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
        '    <background android:drawable="@android:color/transparent" />\n'
        '    <foreground android:drawable="@drawable/ic_launcher_foreground" />\n'
        '    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />\n'
        '</adaptive-icon>\n', encoding="utf-8")

    print(f"Wrote transparent xMusic logo assets under {root}")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parent.parent)
    args = parser.parse_args()
    build(args.root.resolve())


if __name__ == "__main__":
    main()

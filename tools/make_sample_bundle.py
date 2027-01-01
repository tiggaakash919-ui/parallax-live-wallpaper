#!/usr/bin/env python3
"""Generate a procedural sample scene and app icon so the repo builds out of the box."""

import json
import math
import random
import sys
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter


def make_icon(out_path: Path, size: int = 192) -> None:
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    # Rounded dark indigo background
    draw.rounded_rectangle([0, 0, size - 1, size - 1], radius=size // 4, fill=(18, 22, 42, 255))

    # Layered parallax cards inside icon
    cx, cy = size // 2, size // 2
    draw.rounded_rectangle(
        [cx - 52, cy - 58, cx + 36, cy + 42],
        radius=16,
        fill=(30, 58, 138, 220),
        outline=(56, 189, 248, 200),
        width=3,
    )
    draw.rounded_rectangle(
        [cx - 32, cy - 38, cx + 56, cy + 60],
        radius=16,
        fill=(79, 70, 229, 245),
        outline=(165, 180, 252, 255),
        width=3,
    )
    # Glowing prism diamond on top layer
    pts = [(cx + 12, cy - 16), (cx + 36, cy + 12), (cx + 12, cy + 40), (cx - 12, cy + 12)]
    draw.polygon(pts, fill=(56, 189, 248, 255))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    img.save(out_path, "PNG")


def _ridge(width: int, base: float, waves, step: int = 4):
    points = [(0, 10 ** 5)]
    for x in range(0, width + step, step):
        y = base + sum(a * math.sin(x / p + o) for a, p, o in waves)
        points.append((x, y))
    points.append((width, 10 ** 5))
    return points


def _sky(width: int, height: int) -> Image.Image:
    stops = [(0.0, (7, 9, 30)), (0.30, (25, 27, 72)), (0.50, (82, 57, 112)),
             (0.62, (190, 102, 118)), (0.70, (246, 168, 112)), (1.0, (60, 45, 80))]
    column = Image.new("RGB", (1, height))
    for y in range(height):
        t = y / (height - 1)
        for (t0, c0), (t1, c1) in zip(stops, stops[1:]):
            if t0 <= t <= t1:
                f = (t - t0) / (t1 - t0)
                column.putpixel((0, y), tuple(round(a + (b - a) * f) for a, b in zip(c0, c1)))
                break
    return column.resize((width, height))


def _glow(size, box, color, radius) -> Image.Image:
    layer = Image.new("RGBA", size, color[:3] + (0,))
    ImageDraw.Draw(layer).ellipse(box, fill=color)
    return layer.filter(ImageFilter.GaussianBlur(radius))


def _pine(draw, x: float, base: float, h: float, color) -> None:
    draw.rectangle([x - h * 0.018, base - h * 0.15, x + h * 0.018, base + h * 0.05], fill=color)
    for i in range(6):
        top = base - h + i * h * 0.13
        half = h * (0.07 + i * 0.035)
        draw.polygon([(x, top), (x + half, top + h * 0.24), (x - half, top + h * 0.24)], fill=color)


def make_sample_bundle(out_dir: Path, width: int = 1080, height: int = 2340) -> None:
    """Original procedural scene: twilight mountains, a pine ridge and a floating crystal above a ledge."""
    out_dir.mkdir(parents=True, exist_ok=True)
    rng = random.Random(11)
    size = (width, height)

    # Background: sky, moon, stars and two far ranges.
    bg = _sky(width, height).convert("RGBA")
    moon = (int(width * 0.70), int(height * 0.22))
    bg.alpha_composite(_glow(size, [moon[0] - 230, moon[1] - 230, moon[0] + 230, moon[1] + 230],
                             (170, 190, 255, 80), 90))
    d = ImageDraw.Draw(bg)
    for _ in range(420):
        x, y = rng.randrange(width), int(rng.random() ** 1.6 * height * 0.50)
        r = rng.choice((1, 1, 1, 2, 2, 3))
        shade = rng.randrange(150, 256)
        d.ellipse([x - r, y - r, x + r, y + r], fill=(shade, shade, 255, 255))
    d.ellipse([moon[0] - 92, moon[1] - 92, moon[0] + 92, moon[1] + 92], fill=(238, 240, 255, 255))
    for cx, cy, r in ((-30, -20, 22), (28, 30, 15), (34, -38, 10)):
        d.ellipse([moon[0] + cx - r, moon[1] + cy - r, moon[0] + cx + r, moon[1] + cy + r],
                  fill=(218, 222, 245, 255))
    d.polygon(_ridge(width, height * 0.635, [(95, 190, 0.4), (45, 71, 2.0), (14, 23, 1.0)]),
              fill=(103, 78, 128, 255))
    bg.alpha_composite(_glow(size, [-200, int(height * 0.63), width + 200, int(height * 0.74)],
                             (235, 150, 140, 90), 70))
    d = ImageDraw.Draw(bg)
    d.polygon(_ridge(width, height * 0.70, [(70, 150, 2.6), (32, 53, 0.3), (9, 17, 0.0)]),
              fill=(58, 48, 92, 255))
    bg.convert("RGB").save(out_dir / "bg.jpg", "JPEG", quality=93)

    # Midground: mist and a pine-covered ridge.
    mid = Image.new("RGBA", size, (0, 0, 0, 0))
    mid.alpha_composite(_glow(size, [-250, int(height * 0.72), width + 250, int(height * 0.80)],
                              (190, 160, 205, 110), 55))
    d = ImageDraw.Draw(mid)
    ridge_waves = [(55, 210, 4.0), (22, 63, 1.2)]
    d.polygon(_ridge(width, height * 0.795, ridge_waves), fill=(30, 30, 60, 255))
    for x in range(-20, width + 40, 34):
        jitter = x + rng.randrange(-14, 15)
        base = height * 0.795 + sum(a * math.sin(jitter / p + o) for a, p, o in ridge_waves) + 14
        _pine(d, jitter, base, rng.randrange(80, 190), (30, 30, 60, 255))
    mid.save(out_dir / "mid.webp", "WEBP", quality=92, method=4)

    # Foreground: floating crystal with halo, rock ledge and grass.
    fg = Image.new("RGBA", size, (0, 0, 0, 0))
    cx, cy = width // 2, int(height * 0.46)
    fg.alpha_composite(_glow(size, [cx - 290, cy - 380, cx + 290, cy + 380], (80, 200, 255, 75), 85))
    d = ImageDraw.Draw(fg)
    top, bottom = (cx, cy - 350), (cx, cy + 370)
    left, right = (cx - 215, cy - 20), (cx + 215, cy + 5)
    front = (cx + 25, cy + 35)
    upper_left, upper_right = (cx - 120, cy - 190), (cx + 125, cy - 180)
    facets = [
        ([top, upper_left, front], (132, 222, 255)), ([top, front, upper_right], (196, 242, 255)),
        ([upper_left, left, front], (62, 160, 235)), ([upper_right, front, right], (118, 174, 252)),
        ([left, bottom, front], (48, 72, 176)), ([front, bottom, right], (92, 82, 214)),
    ]
    for points, color in facets:
        d.polygon(points, fill=color + (246,))
    for points, _ in facets:
        d.line(points + [points[0]], fill=(225, 246, 255, 190), width=3)
    for ox, oy, s in ((-330, -230, 46), (320, 150, 60), (-300, 260, 30), (285, -310, 26)):
        x, y = cx + ox, cy + oy
        d.polygon([(x, y - s), (x + s * 0.55, y), (x, y + s * 1.2), (x - s * 0.55, y)], fill=(120, 205, 255, 235))
        d.line([(x, y - s), (x, y + s * 1.2)], fill=(230, 248, 255, 200), width=3)

    ledge_y = height * 0.885
    ledge = _ridge(width, ledge_y, [(34, 170, 0.9), (17, 47, 2.4), (7, 13, 0.6)])
    d.polygon(ledge, fill=(13, 13, 27, 255))

    sway = Image.new("L", size, 0)
    sd = ImageDraw.Draw(sway)
    for _ in range(520):
        x = rng.randrange(width)
        base = ledge_y + 34 * math.sin(x / 170 + 0.9) + 17 * math.sin(x / 47 + 2.4) + 18
        h = rng.randrange(35, 125)
        lean = rng.randrange(-30, 31)
        blade = [(x - 5, base), (x + lean, base - h), (x + 5, base)]
        d.polygon(blade, fill=(16, 18, 34, 255))
        # Weight rises from the root to the tip so the roots stay put.
        for k in range(1, 6):
            f0, f1 = (k - 1) / 5, k / 5
            sd.line([(x + lean * f0, base - h * f0), (x + lean * f1, base - h * f1)], fill=int(230 * f1), width=16)
    fg.save(out_dir / "fg.webp", "WEBP", quality=93, method=4)
    sway.resize((width // 4, height // 4), Image.Resampling.BILINEAR).filter(
        ImageFilter.GaussianBlur(2)).save(out_dir / "sway.png", "PNG")

    # Depth maps: 128 is the layer plane, brighter is nearer.
    small = (180, 390)
    sx, sy = small[0] / width, small[1] / height
    depth_bg = Image.new("L", small)
    for y in range(small[1]):
        v = y / (small[1] - 1)
        value = 70 if v < 0.55 else min(205, int(70 + (v - 0.55) * 420))
        depth_bg.paste(value, (0, y, small[0], y + 1))
    depth_bg.save(out_dir / "depth_bg.png", "PNG")

    # Each facet is a plane rising towards the front vertex, so the crystal is a solid in depth.
    depth_fg = Image.new("L", small, 128)
    px = depth_fg.load()
    heights = {front: 250, top: 140, bottom: 140, left: 105, right: 105, upper_left: 160, upper_right: 160}
    for points, _ in facets:
        (x0, y0), (x1, y1), (x2, y2) = points
        det = (y1 - y2) * (x0 - x2) + (x2 - x1) * (y0 - y2)
        for j in range(small[1]):
            for i in range(small[0]):
                x, y = (i + 0.5) / sx, (j + 0.5) / sy
                a = ((y1 - y2) * (x - x2) + (x2 - x1) * (y - y2)) / det
                b = ((y2 - y0) * (x - x2) + (x0 - x2) * (y - y2)) / det
                c = 1 - a - b
                if min(a, b, c) >= -0.01:
                    px[i, j] = int(a * heights[points[0]] + b * heights[points[1]] + c * heights[points[2]])
    for j in range(int(small[1] * 0.85), small[1]):
        for i in range(small[0]):
            px[i, j] = min(220, 128 + int((j / small[1] - 0.85) * 600))
    depth_fg.filter(ImageFilter.GaussianBlur(1)).save(out_dir / "depth_fg.png", "PNG")

    thumb = bg.copy()
    thumb.alpha_composite(mid)
    thumb.alpha_composite(fg)
    thumb = thumb.convert("RGB")
    thumb.thumbnail((360, 780), Image.Resampling.LANCZOS)
    thumb.save(out_dir / "thumb.png", "PNG")

    meta = {
        "version": 2,
        "character": "Twilight Crystal",
        "style": "Built-in Scene",
        "width": width,
        "height": height,
        "tint": [186, 230, 253],
        "relief": True,
        "scene": {
            "layers": {"bg": {"z": -1.5, "relief": 0.18}, "mid": {"z": -0.6, "relief": 0.0},
                       "fg": {"z": 0.3, "relief": 0.17}},
            "camera": {"fov": 40, "parallax": 1.0},
            "atmosphere": {"fogColor": [128, 104, 160], "fog": 0.14, "vignette": 0.24},
            "light": {"strength": 0.24, "rim": 0.22, "color": [190, 225, 255]},
            "shadow": 0.28,
        },
    }
    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print("usage: make_sample_bundle.py OUT_BUNDLE_DIR [OUT_ICON_PNG]", file=sys.stderr)
        sys.exit(2)
    make_sample_bundle(Path(sys.argv[1]))
    if len(sys.argv) >= 3:
        make_icon(Path(sys.argv[2]))
    print(f"Generated sample bundle in {sys.argv[1]}")

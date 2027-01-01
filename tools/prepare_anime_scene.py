#!/usr/bin/env python3
"""Prepare the built-in Anime Energy Warrior 4-layer 3D scene from staged source images.

Uses the exact uploaded artwork pixels for the character foreground (fg.webp) masked through a
cleaned silhouette, reconstructs additive-ready energy/FX layers on transparent alpha, and builds
smooth depth, emissive, sway, thumbnail, and meta.json v2 files.

Usage:
  python3 tools/prepare_anime_scene.py SCENES_ANIME_SRC_DIR OUT_ASSETS_ANIME_DIR
"""

import argparse
import json
import math
import sys
from collections import deque
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageEnhance, ImageFilter


def clean_black_to_rgba(img: Image.Image, noise_floor: int = 14, boost: float = 1.0) -> Image.Image:
    """Convert an effect layer on solid #000000 black into clean RGBA for additive/alpha compositing."""
    rgb = img.convert("RGB")
    px = rgb.load()
    w, h = rgb.size
    out = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    opx = out.load()
    denom = max(1, 255 - noise_floor)
    for y in range(h):
        for x in range(w):
            r, g, b = px[x, y]
            mx = max(r, g, b)
            if mx <= noise_floor:
                continue
            scale = min(1.0, (mx - noise_floor) / denom)
            # Soft curve suppresses JPEG dark-block ringing while keeping vibrant edges
            gain = (scale ** 1.15) * boost
            rr = min(255, int(r * gain))
            gg = min(255, int(g * gain))
            bb = min(255, int(b * gain))
            aa = min(255, int(mx * (scale ** 0.55)))
            opx[x, y] = (rr, gg, bb, aa)
    return out


def clean_black_to_crystal_rgba(img: Image.Image, noise_floor: int = 16) -> Image.Image:
    """Convert crystal shards on solid #000000 black into crisp translucent premult-safe RGBA."""
    rgb = img.convert("RGB")
    px = rgb.load()
    w, h = rgb.size
    out = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    opx = out.load()
    for y in range(h):
        for x in range(w):
            r, g, b = px[x, y]
            mx = max(r, g, b)
            if mx <= noise_floor:
                continue
            t = min(1.0, (mx - noise_floor) / 88.0)
            a = min(245, int((t ** 0.72) * 245))
            # Slightly richer edge alpha prevents chalky washed-out glass
            opx[x, y] = (r, g, b, a)
    return out


def extract_fx_shards(fx_raw: Image.Image, noise_floor: int = 24, max_shards: int = 14) -> list:
    """Detect individual floating crystal shards in fx_crystals.jpg as normalized UV rects."""
    w, h = fx_raw.size
    sw, sh = max(1, w // 4), max(1, h // 4)
    small = fx_raw.convert("L").resize((sw, sh), Image.Resampling.BILINEAR)
    spx = small.load()
    visited = bytearray(sw * sh)
    boxes = []
    min_area = 28  # ignores tiny micro-sparks while capturing every real shard

    for sy in range(sh):
        for sx in range(sw):
            idx = sy * sw + sx
            if visited[idx] or spx[sx, sy] < noise_floor:
                continue
            x0 = x1 = sx
            y0 = y1 = sy
            area = 0
            q = deque([(sx, sy)])
            visited[idx] = 1
            while q:
                cx, cy = q.popleft()
                area += 1
                if cx < x0: x0 = cx
                if cx > x1: x1 = cx
                if cy < y0: y0 = cy
                if cy > y1: y1 = cy
                for nx, ny in ((cx - 1, cy), (cx + 1, cy), (cx, cy - 1), (cx, cy + 1)):
                    if 0 <= nx < sw and 0 <= ny < sh:
                        nidx = ny * sw + nx
                        if not visited[nidx] and spx[nx, ny] >= noise_floor:
                            visited[nidx] = 1
                            q.append((nx, ny))
            if area >= min_area:
                boxes.append((area, x0 / sw, y0 / sh, (x1 + 1) / sw, (y1 + 1) / sh))

    boxes.sort(reverse=True)
    shards = []
    pad_u = 10.0 / w
    pad_v = 10.0 / h
    for i, (area, x0, y0, x1, y1) in enumerate(boxes[:max_shards]):
        u = max(0.0, x0 - pad_u)
        v = max(0.0, y0 - pad_v)
        rw = min(1.0 - u, (x1 - x0) + 2.0 * pad_u)
        rh = min(1.0 - v, (y1 - y0) + 2.0 * pad_v)
        # Larger shards sit closer and drift/rotate more calmly than small ones
        is_big = area > 260
        z = 0.68 if is_big else (0.50 + (i % 4) * 0.045)
        shards.append({
            "u": round(u, 4),
            "v": round(v, 4),
            "w": round(rw, 4),
            "h": round(rh, 4),
            "z": round(min(0.76, z), 3),
            "speed": round(0.48 + (i % 5) * 0.11, 3),
            "amp": round(0.014 if is_big else 0.024, 4),
            "rot": round((2.4 if is_big else 5.8) * (1 if i % 2 == 0 else -1), 2),
            "phase": round(i * 1.37, 3),
        })
    return shards


def find_enclosed_hole_mask(mask_l: Image.Image, max_hole_frac: float = 0.025) -> tuple:
    """Returns (sealed_mask, holes_only_mask) so holes can be patched from fg_robe_clean without touching original."""
    # Seal thin 1-3 px internal lines via morphological closing
    closed = mask_l.point(lambda v: 255 if v >= 120 else 0)
    closed = closed.filter(ImageFilter.MaxFilter(7)).filter(ImageFilter.MinFilter(7))

    w, h = closed.size
    sw, sh = max(1, w // 2), max(1, h // 2)
    small = closed.resize((sw, sh), Image.Resampling.NEAREST)
    spx = small.load()
    visited = bytearray(sw * sh)
    max_area = int(sw * sh * max_hole_frac)
    fill_img = Image.new("L", (sw, sh), 0)
    fpx = fill_img.load()

    for sy in range(sh):
        row_off = sy * sw
        for sx in range(sw):
            idx = row_off + sx
            if visited[idx] or spx[sx, sy] >= 128:
                continue
            comp = []
            touches_border = False
            q = deque([(sx, sy)])
            visited[idx] = 1
            while q:
                cx, cy = q.popleft()
                comp.append((cx, cy))
                if cx == 0 or cy == 0 or cx == sw - 1 or cy == sh - 1:
                    touches_border = True
                for nx, ny in ((cx - 1, cy), (cx + 1, cy), (cx, cy - 1), (cx, cy + 1)):
                    if 0 <= nx < sw and 0 <= ny < sh:
                        nidx = ny * sw + nx
                        if not visited[nidx] and spx[nx, ny] < 128:
                            visited[nidx] = 1
                            q.append((nx, ny))
            if not touches_border and len(comp) <= max_area:
                for cx, cy in comp:
                    fpx[cx, cy] = 255

    fill_up = fill_img.resize((w, h), Image.Resampling.NEAREST).filter(ImageFilter.MaxFilter(5))
    sealed = ImageChops.lighter(closed, fill_up).filter(ImageFilter.GaussianBlur(1.2))
    holes = fill_up.filter(ImageFilter.MaxFilter(7)).filter(ImageFilter.GaussianBlur(3.0))
    return sealed, holes


def build_depth_bg(bg_img: Image.Image, size: tuple[int, int]) -> Image.Image:
    """Nebula-aware cosmic depth: combines actual cloud luminance with a smooth receding radial bowl."""
    w, h = size
    lum = bg_img.convert("L").resize(size, Image.Resampling.BILINEAR).filter(ImageFilter.GaussianBlur(3.0))
    lpx = lum.load()
    img = Image.new("L", (w, h), 128)
    px = img.load()
    for y in range(h):
        ny = (y / max(1, h - 1)) * 2.0 - 1.0
        for x in range(w):
            nx = (x / max(1, w - 1)) * 2.0 - 1.0
            r = min(1.0, math.sqrt(nx * nx * 0.85 + ny * ny * 0.65))
            bowl = 90 + (r ** 1.35) * 72
            nebula = (lpx[x, y] / 255.0 - 0.35) * 48.0
            px[x, y] = max(48, min(210, int(round(bowl + nebula))))
    return img


def build_depth_from_luminance(img: Image.Image, size: tuple[int, int], lo: int, hi: int,
                               edge_bias: float = 0.0, blur: float = 3.0) -> Image.Image:
    """Derive a smooth grayscale depth map from effect intensity + optional radial edge proximity."""
    lum = img.convert("L").resize(size, Image.Resampling.BILINEAR)
    if blur > 0:
        lum = lum.filter(ImageFilter.GaussianBlur(blur))
    w, h = size
    lpx = lum.load()
    out = Image.new("L", (w, h), 128)
    opx = out.load()
    for y in range(h):
        ny = (y / max(1, h - 1)) * 2.0 - 1.0
        for x in range(w):
            nx = (x / max(1, w - 1)) * 2.0 - 1.0
            rad = min(1.0, math.sqrt(nx * nx + ny * ny) / 1.414)
            t = (lpx[x, y] / 255.0) * (1.0 - edge_bias) + rad * edge_bias
            opx[x, y] = max(0, min(255, int(round(lo + (hi - lo) * t))))
    return out


def build_emissive(fg_rgb: Image.Image, mask_l: Image.Image, size: tuple[int, int]) -> Image.Image:
    """Tightly isolated emissive map built from patched fg_rgb (no ghost crystals, no skin flash).

    Only includes:
      - The two glowing crimson iris/eye highlights.
      - Thin saturated neon cyan/magenta energy edges strictly near the silhouette / sleeve arcs.
    """
    rgb = fg_rgb.resize(size, Image.Resampling.LANCZOS)
    mask = mask_l.resize(size, Image.Resampling.BILINEAR)
    # Build thin inner rim zone (mask minus eroded mask) so hair/face skin never flashes
    eroded = mask.point(lambda v: 255 if v >= 160 else 0).filter(ImageFilter.MinFilter(13))
    rim_zone = ImageChops.subtract(mask, eroded).filter(ImageFilter.GaussianBlur(1.5))

    w, h = size
    px = rgb.load()
    mpx = mask.load()
    rpx = rim_zone.load()
    out = Image.new("RGB", (w, h), (0, 0, 0))
    opx = out.load()

    # Tight normalized ellipses for the character's two glowing crimson eyes
    eye_a = (0.402, 0.296, 0.042, 0.022)  # viewer-left eye (cx, cy, rx, ry)
    eye_b = (0.492, 0.264, 0.036, 0.020)  # viewer-right eye

    for y in range(h):
        ny = y / max(1, h - 1)
        for x in range(w):
            m = mpx[x, y] / 255.0
            if m < 0.15:
                continue
            nx = x / max(1, w - 1)
            r, g, b = px[x, y]

            # 1. Piercing crimson eye glow (strictly inside eye ellipses where red peaks)
            in_a = ((nx - eye_a[0]) / eye_a[2]) ** 2 + ((ny - eye_a[1]) / eye_a[3]) ** 2
            in_b = ((nx - eye_b[0]) / eye_b[2]) ** 2 + ((ny - eye_b[1]) / eye_b[3]) ** 2
            eye_w = 0.0
            if in_a < 1.2:
                eye_w = max(eye_w, max(0.0, 1.0 - in_a / 1.2))
            if in_b < 1.2:
                eye_w = max(eye_w, max(0.0, 1.0 - in_b / 1.2))

            if eye_w > 0.0 and r > 155 and (r - g) > 40:
                gain = min(1.0, ((r - 125) / 130.0) * eye_w * 1.35)
                opx[x, y] = (int(r * gain), int(g * gain * 0.45), int(b * gain * 0.55))
                continue

            # 2. Strictly exclude face/neck/hand skin interior from pulsing
            if 0.18 <= nx <= 0.64 and 0.18 <= ny <= 0.48:
                continue

            # 3. Thin neon hair-tip rims and strong blue/magenta energy arcs on lower robe
            mx = max(r, g, b)
            mn = min(r, g, b)
            sat = (mx - mn) / max(1.0, float(mx))
            rim = rpx[x, y] / 255.0
            if rim > 0.15 and mx > 165 and sat > 0.42:
                f = min(0.85, ((mx - 150) / 105.0) * rim * sat)
                opx[x, y] = (int(r * f), int(g * f), int(b * f))
            elif ny > 0.48 and b > 175 and (b - r * 0.45) > 70 and sat > 0.50:
                # Subtle cyan/electric-blue arc veins on lower robe folds only
                f = min(0.60, ((b - 160) / 95.0) * sat * 0.65 * m)
                opx[x, y] = (int(r * f), int(g * f), int(b * f))
    return out.filter(ImageFilter.GaussianBlur(1.2))


def dehalo_edges(fg_rgba: Image.Image) -> Image.Image:
    """Suppress pale/gray alpha-edge halos around spiky hair and fingers over dark cosmic space."""
    w, h = fg_rgba.size
    px = fg_rgba.load()
    for y in range(h):
        for x in range(w):
            r, g, b, a = px[x, y]
            if 0 < a < 215:
                # Gently tighten soft fringe transparency & keep edge tint deep and clean
                t = a / 215.0
                na = int(max(0, min(255, (t ** 1.15) * 215)))
                shade = 0.72 + 0.28 * t
                px[x, y] = (int(r * shade), int(g * shade), int(b * shade), na)
    return fg_rgba


def grade_cosmic_bg(bg_raw: Image.Image) -> Image.Image:
    """Deepen cosmic void anchor behind the warrior's head/torso for crisp OLED-like contrast."""
    w, h = bg_raw.size
    base = ImageEnhance.Contrast(ImageEnhance.Brightness(bg_raw).enhance(0.82)).enhance(1.12)
    # Build smooth elliptical focus darkening mask at small size for speed
    sw, sh = 96, max(1, round(96 * h / w))
    mask = Image.new("L", (sw, sh), 255)
    mpx = mask.load()
    for y in range(sh):
        ny = (y / max(1, sh - 1) - 0.36) / 0.42
        for x in range(sw):
            nx = (x / max(1, sw - 1) - 0.50) / 0.48
            d = nx * nx + ny * ny
            # Darken center softly to ~72%, keep outer nebula vivid at 100%
            factor = 0.72 + 0.28 * (1.0 - math.exp(-d * 1.1))
            mpx[x, y] = max(0, min(255, int(round(factor * 255))))
    mask = mask.resize((w, h), Image.Resampling.BILINEAR)
    dark = Image.new("RGB", (w, h), (4, 5, 16))
    return Image.composite(base, dark, mask)


def draw_sigil_preview(bg_rgb: Image.Image) -> Image.Image:
    """Draw a subtle rotating hex/ring preview onto thumb.png matching the live GLSL arcane sigil."""
    w, h = bg_rgb.size
    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(overlay)
    cx, cy = w * 0.50, h * 0.34
    rad = min(w, h) * 0.44
    cyan = (72, 232, 255, 85)
    pink = (255, 58, 152, 72)
    d.ellipse([cx - rad, cy - rad, cx + rad, cy + rad], outline=cyan, width=2)
    d.ellipse([cx - rad * 0.90, cy - rad * 0.90, cx + rad * 0.90, cy + rad * 0.90], outline=pink, width=1)
    for rot_off, col in ((0.0, cyan), (math.pi / 6.0, pink)):
        pts = [(cx + math.cos(rot_off + i * math.pi / 3.0) * rad * 0.72,
                cy + math.sin(rot_off + i * math.pi / 3.0) * rad * 0.72) for i in range(6)]
        d.polygon(pts, outline=col, width=2)
    overlay = overlay.filter(ImageFilter.GaussianBlur(0.8))
    return ImageChops.add(bg_rgb, overlay.convert("RGB"))


def build_sway(mask_l: Image.Image, size: tuple[int, int]) -> Image.Image:
    """Gentle wind-sway mask targeting only outer hair tips and lower energy cloak edges."""
    w, h = size
    mask = mask_l.resize(size, Image.Resampling.BILINEAR)
    mpx = mask.load()
    out = Image.new("L", (w, h), 0)
    opx = out.load()
    for y in range(h):
        ny = y / max(1, h - 1)
        for x in range(w):
            if mpx[x, y] < 100:
                continue
            nx = x / max(1, w - 1)
            # Rigid core around face, markings, eyes, neck, and outstretched hand
            if 0.12 <= nx <= 0.85 and 0.18 <= ny <= 0.54:
                continue
            weight = 0.0
            # Spiky upper crown tips sway subtly
            if ny < 0.17:
                weight = max(weight, (0.17 - ny) / 0.17 * 0.65)
            # Far outer edges of sleeve/aura sway slightly
            edge_dist = min(nx, 1.0 - nx)
            if ny > 0.50 and edge_dist < 0.18:
                weight = max(weight, (0.18 - edge_dist) / 0.18 * 0.45)
            if weight > 0.0:
                opx[x, y] = max(0, min(255, int(round(weight * 255))))
    return out.filter(ImageFilter.GaussianBlur(3.0))


def composite_additive(dst_rgb: Image.Image, layer_rgba: Image.Image) -> Image.Image:
    """Preview helper matching GL_ONE, GL_ONE additive blending for thumb.png."""
    rgb = layer_rgba.convert("RGB")
    return ImageChops.add(dst_rgb, rgb)


def prepare(src_dir: Path, out_dir: Path, max_side: int = 2160) -> None:
    """Build assets/anime/ from src_dir. Supports native 2160x3840 master inputs cleanly,
    downscaling proportionally only when longest side exceeds max_side (Moto G45 optimal cap: 2160).
    Never upscales smaller sources beyond their true native resolution.
    """
    out_dir.mkdir(parents=True, exist_ok=True)

    orig = Image.open(src_dir / "original.jpg").convert("RGB")
    w, h = orig.size
    if max_side > 0 and max(w, h) > max_side:
        scale = max_side / float(max(w, h))
        w, h = max(1, round(w * scale)), max(1, round(h * scale))
        orig = orig.resize((w, h), Image.Resampling.LANCZOS)

    # 1. Clean cosmic background graded for deep void focal contrast
    bg_raw = Image.open(src_dir / "bg_clean.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    bg = grade_cosmic_bg(bg_raw)
    bg.save(out_dir / "bg.jpg", "JPEG", quality=91)

    # 2. Midground energy ribbons (additive-friendly on transparent alpha)
    mid_raw = Image.open(src_dir / "mid_energy.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    mid = clean_black_to_rgba(mid_raw, noise_floor=16, boost=0.92)
    mid.save(out_dir / "mid.webp", "WEBP", quality=90, method=4)

    # 3. Foreground character: 100% original uploaded pixels everywhere EXCEPT the exact enclosed
    #    crystal-cutout holes on the torso/robe, patched from derived fg_robe_clean.jpg so there
    #    are ZERO duplicate baked-in crystals and ZERO holes when foreground crystals float/tilt.
    mask_raw = Image.open(src_dir / "fg_mask.jpg").convert("L").resize((w, h), Image.Resampling.LANCZOS)
    fg_mask, hole_patch_mask = find_enclosed_hole_mask(mask_raw, max_hole_frac=0.025)
    fg_rgb = orig.copy()
    robe_clean_path = src_dir / "fg_robe_clean.jpg"
    if robe_clean_path.exists():
        robe_clean = Image.open(robe_clean_path).convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
        # Also cover the small bottom-left crystal region (~x=25%, y=95%) cleanly if near edge
        extra = Image.new("L", (w, h), 0)
        ex_px = extra.load()
        for yy in range(int(h * 0.87), h):
            for xx in range(int(w * 0.16), int(w * 0.34)):
                ex_px[xx, yy] = 255
        patch_mask = ImageChops.lighter(hole_patch_mask, extra.filter(ImageFilter.GaussianBlur(8.0)))
        fg_rgb = Image.composite(robe_clean, orig, patch_mask)
    fg = fg_rgb.convert("RGBA")
    fg.putalpha(fg_mask)
    fg = dehalo_edges(fg)
    fg.save(out_dir / "fg.webp", "WEBP", quality=92, method=4)

    # 4. Foreground floating crystals & sparks FX overlay (curated top 9 hero shards)
    fx_raw = Image.open(src_dir / "fx_crystals.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    fx = clean_black_to_crystal_rgba(fx_raw, noise_floor=16)
    fx.save(out_dir / "fx.webp", "WEBP", quality=90, method=4)
    fx_shards = extract_fx_shards(fx_raw, noise_floor=24, max_shards=9)

    # 5. Depth maps (<= 512 cap, smooth gradients to prevent mesh folding)
    depth_size = (256, max(1, round(256 * h / w)))
    fx_depth_size = (192, max(1, round(192 * h / w)))
    build_depth_bg(bg_raw, depth_size).save(out_dir / "depth_bg.png", "PNG")
    build_depth_from_luminance(mid_raw, depth_size, lo=104, hi=190, edge_bias=0.25, blur=4.0).save(
        out_dir / "depth_mid.png", "PNG"
    )
    depth_fg = Image.open(src_dir / "depth_fg.jpg").convert("L").resize(depth_size, Image.Resampling.BILINEAR)
    # Center neutral background around 128 so outer edges align with the z = fg plane
    small_mask = fg_mask.resize(depth_size, Image.Resampling.NEAREST)
    df_px, sm_px = depth_fg.load(), small_mask.load()
    bg_vals = [df_px[x, y] for y in range(depth_size[1]) for x in range(depth_size[0]) if sm_px[x, y] < 32]
    if bg_vals:
        bg_vals.sort()
        shift = 128 - bg_vals[len(bg_vals) // 2]
        depth_fg = depth_fg.point(lambda v: max(0, min(255, v + shift)))
    depth_fg = depth_fg.filter(ImageFilter.GaussianBlur(1.4))
    depth_fg.save(out_dir / "depth_fg.png", "PNG")
    build_depth_from_luminance(fx_raw, fx_depth_size, lo=128, hi=235, edge_bias=0.45, blur=3.0).save(
        out_dir / "depth_fx.png", "PNG"
    )

    # 6. Fixed emissive glow mask built from PATCHED fg_rgb (ZERO ghost crystal, eyes + rims only!)
    em_size = (384, max(1, round(384 * h / w)))
    build_emissive(fg_rgb, fg_mask, em_size).save(out_dir / "emissive.png", "PNG")
    build_sway(fg_mask, depth_size).save(out_dir / "sway.png", "PNG")

    # 7. Upgraded 540x960 composite thumbnail including subtle arcane sigil preview
    thumb_bg = draw_sigil_preview(bg)
    thumb = composite_additive(thumb_bg, mid).convert("RGBA")
    thumb.alpha_composite(fg)
    thumb.alpha_composite(fx)
    thumb = thumb.convert("RGB")
    thumb.thumbnail((540, 960), Image.Resampling.LANCZOS)
    thumb.save(out_dir / "thumb.png", "PNG")

    # 8. Scene metadata (redesign: split dual-tone rim, filmic shoulder, procedural sigil, crystal glint)
    meta = {
        "version": 2,
        "character": "Crimson Energy Warrior",
        "style": "Astral Rift 3D",
        "width": w,
        "height": h,
        "tint": [72, 224, 255],
        "relief": True,
        "scene": {
            "layers": {
                "bg": {"z": -1.80, "relief": 0.14},
                "mid": {"z": -0.65, "relief": 0.10},
                "fg": {"z": 0.20, "relief": 0.18},
                "fx": {"z": 0.58, "relief": 0.08},
            },
            "camera": {"fov": 40, "parallax": 1.08},
            "atmosphere": {
                "fogColor": [22, 12, 52],
                "fog": 0.07,
                "vignette": 0.28,
            },
            "light": {
                "strength": 0.20,
                "rim": 0.34,
                "color": [88, 228, 255],
                "rimLeft": [255, 58, 148],
            },
            "filmic": 0.55,
            "crystalGlint": 0.78,
            "sigil": {
                "strength": 0.42,
                "z": -1.18,
                "cx": 0.50,
                "cy": 0.34,
                "colorA": [72, 232, 255],
                "colorB": [255, 58, 152],
            },
            "shadow": 0.0,
            "midBlend": "additive",
            "midFlow": 0.011,
            "midPulse": 0.22,
            "fxBlend": "normal",
            "emissive": 0.48,
            "pulseSpeed": 0.85,
            "sparkColors": [[165, 110, 255], [72, 224, 255], [255, 92, 196]],
            "fxShards": fx_shards,
        },
    }
    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(f"Prepared Astral Rift Anime scene ({w}x{h}, shards={len(fx_shards)}, max_side={max_side}) in {out_dir}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Build assets/anime/ from staged source artwork.")
    parser.add_argument("src_dir", type=Path)
    parser.add_argument("out_dir", type=Path)
    parser.add_argument("--max-side", type=int, default=2160,
                        help="Downscale master artwork above this longest side (0 = keep original; default 2160 for Moto G45).")
    args = parser.parse_args()
    prepare(args.src_dir, args.out_dir, max_side=args.max_side)

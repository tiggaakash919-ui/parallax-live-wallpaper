#!/usr/bin/env python3
"""Prepare the built-in Anime Energy Warrior 4-layer 3D scene from staged source images.

Uses the exact uploaded artwork pixels for the character foreground (fg.webp) masked through a
cleaned silhouette, reconstructs additive-ready energy/FX layers on transparent alpha, and builds
smooth depth, emissive, sway, thumbnail, and meta.json v2 files.

Usage:
  python3 tools/prepare_anime_scene.py SCENES_ANIME_SRC_DIR OUT_ASSETS_ANIME_DIR
"""

import json
import math
import sys
from collections import deque
from pathlib import Path

from PIL import Image, ImageChops, ImageEnhance, ImageFilter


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


def build_depth_bg(size: tuple[int, int]) -> Image.Image:
    """Smooth cosmic bowl: center recedes gently, outer nebula edges curve slightly nearer."""
    w, h = size
    img = Image.new("L", (w, h), 128)
    px = img.load()
    for y in range(h):
        ny = (y / max(1, h - 1)) * 2.0 - 1.0
        for x in range(w):
            nx = (x / max(1, w - 1)) * 2.0 - 1.0
            r = min(1.0, math.sqrt(nx * nx * 0.85 + ny * ny * 0.65))
            v = 96 + (r ** 1.4) * 68
            px[x, y] = max(0, min(255, int(round(v))))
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


def build_emissive(orig_rgb: Image.Image, mask_l: Image.Image, size: tuple[int, int]) -> Image.Image:
    """Extract bright glowing eyes, cyan/magenta energy rims, and charged highlights from original."""
    rgb = orig_rgb.resize(size, Image.Resampling.LANCZOS)
    mask = mask_l.resize(size, Image.Resampling.BILINEAR)
    w, h = size
    px = rgb.load()
    mpx = mask.load()
    out = Image.new("RGB", (w, h), (0, 0, 0))
    opx = out.load()
    for y in range(h):
        ny = y / max(1, h - 1)
        for x in range(w):
            nx = x / max(1, w - 1)
            m = mpx[x, y] / 255.0
            if m < 0.1:
                continue
            r, g, b = px[x, y]
            mx = max(r, g, b)
            mn = min(r, g, b)
            sat = (mx - mn) / max(1.0, float(mx))
            # Boost glowing eye zone softly where red/crimson/pink luminance peaks
            eye_zone = 1.0 if (0.30 <= nx <= 0.62 and 0.19 <= ny <= 0.34) else 0.0
            em_gain = 0.0
            if mx > 155 and sat > 0.32:
                em_gain = ((mx - 155) / 100.0) * (0.45 + 0.55 * sat)
            if eye_zone > 0.0 and r > 175 and (r - g) > 45:
                em_gain = max(em_gain, min(1.0, (r - 140) / 115.0) * 1.15)
            # Keep outer spiky hair/energy rim glow tasteful, avoid glowing dark clothing
            if em_gain > 0.02:
                f = min(1.0, em_gain * m)
                opx[x, y] = (int(r * f), int(g * f), int(b * f))
    return out.filter(ImageFilter.GaussianBlur(1.5))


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


def prepare(src_dir: Path, out_dir: Path) -> None:
    out_dir.mkdir(parents=True, exist_ok=True)

    orig = Image.open(src_dir / "original.jpg").convert("RGB")
    w, h = orig.size  # 941x1672 exact uploaded resolution

    # 1. Clean cosmic background (deepened slightly so glowing ribbons & character pop)
    bg_raw = Image.open(src_dir / "bg_clean.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    bg = ImageEnhance.Brightness(bg_raw).enhance(0.86)
    bg = ImageEnhance.Contrast(bg).enhance(1.08)
    bg.save(out_dir / "bg.jpg", "JPEG", quality=90)

    # 2. Midground energy ribbons (additive-friendly on transparent alpha)
    mid_raw = Image.open(src_dir / "mid_energy.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    mid = clean_black_to_rgba(mid_raw, noise_floor=16, boost=0.90)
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
    fg.save(out_dir / "fg.webp", "WEBP", quality=92, method=4)

    # 4. Foreground floating crystals & sparks FX overlay (crisp premultiplied glass + per-shard UV boxes)
    fx_raw = Image.open(src_dir / "fx_crystals.jpg").convert("RGB").resize((w, h), Image.Resampling.LANCZOS)
    fx = clean_black_to_crystal_rgba(fx_raw, noise_floor=16)
    fx.save(out_dir / "fx.webp", "WEBP", quality=90, method=4)
    fx_shards = extract_fx_shards(fx_raw, noise_floor=24, max_shards=14)

    # 5. Depth maps (<= 512 cap, smooth gradients to prevent mesh folding)
    depth_size = (256, max(1, round(256 * h / w)))
    fx_depth_size = (192, max(1, round(192 * h / w)))
    build_depth_bg(depth_size).save(out_dir / "depth_bg.png", "PNG")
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

    # 6. Optional emissive glow mask & gentle sway mask
    em_size = (384, max(1, round(384 * h / w)))
    build_emissive(orig, fg_mask, em_size).save(out_dir / "emissive.png", "PNG")
    build_sway(fg_mask, depth_size).save(out_dir / "sway.png", "PNG")

    # 7. Composite thumbnail for MainActivity library card
    thumb = composite_additive(bg, mid).convert("RGBA")
    thumb.alpha_composite(fg)
    thumb.alpha_composite(fx)
    thumb = thumb.convert("RGB")
    thumb.thumbnail((360, 780), Image.Resampling.LANCZOS)
    thumb.save(out_dir / "thumb.png", "PNG")

    # 8. Scene metadata (version 2 with flowing energy, emissive pulse, and individual crystal shards)
    meta = {
        "version": 2,
        "character": "Crimson Energy Warrior",
        "style": "Anime Energy 3D",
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
                "fogColor": [38, 22, 76],
                "fog": 0.08,
                "vignette": 0.24,
            },
            "light": {
                "strength": 0.22,
                "rim": 0.34,
                "color": [96, 224, 255],
            },
            "shadow": 0.0,
            "midBlend": "additive",
            "midFlow": 0.011,
            "midPulse": 0.24,
            "fxBlend": "normal",
            "emissive": 0.38,
            "pulseSpeed": 0.85,
            "sparkColors": [[165, 110, 255], [72, 224, 255], [255, 108, 208]],
            "fxShards": fx_shards,
        },
    }
    (out_dir / "meta.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    print(f"Prepared Anime Energy scene ({w}x{h}, shards={len(fx_shards)}) in {out_dir}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("usage: prepare_anime_scene.py SCENES_ANIME_SRC_DIR OUT_ASSETS_ANIME_DIR", file=sys.stderr)
        sys.exit(2)
    prepare(Path(sys.argv[1]), Path(sys.argv[2]))

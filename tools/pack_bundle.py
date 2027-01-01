#!/usr/bin/env python3
"""Pack a background, foreground cutout, and optional grayscale depth map into a .wpbundle archive.

Example:
  python3 tools/pack_bundle.py \
    --bg background_inpainted.png \
    --fg subject_cutout.png \
    --depth depth_anything.png \
    --title "Cyberpunk Rain" \
    --out cyberpunk_rain.wpbundle
"""

import argparse
import io
import json
import zipfile
from pathlib import Path

from PIL import Image, ImageFilter


def build_relief_map(depth_path: Path, fg_img: Image.Image, rw: int = 160, rh: int = 340) -> bytes:
    """Convert a standard grayscale depth map (bright = near, dark = far) into a border-zeroed 2-channel relief.png.

    R channel = foreground depth relief (centered at 128)
    G channel = background depth relief (centered at 128)
    """
    depth = Image.open(depth_path).convert("L").resize((rw, rh), Image.Resampling.BILINEAR)
    # Smooth slightly to avoid sharp depth discontinuities folding the mesh
    depth = depth.filter(ImageFilter.GaussianBlur(radius=2.0))
    alpha = fg_img.split()[-1].resize((rw, rh), Image.Resampling.BILINEAR)

    dpx = depth.load()
    apx = alpha.load()

    # Compute mean depth on foreground vs background for zero-centering each layer
    fg_sum, fg_cnt = 0.0, 0
    bg_sum, bg_cnt = 0.0, 0
    for y in range(rh):
        for x in range(rw):
            val = dpx[x, y] / 255.0
            if apx[x, y] >= 128:
                fg_sum += val
                fg_cnt += 1
            else:
                bg_sum += val
                bg_cnt += 1

    fg_mean = fg_sum / fg_cnt if fg_cnt else 0.5
    bg_mean = bg_sum / bg_cnt if bg_cnt else 0.5

    relief = Image.new("RGB", (rw, rh))
    rpx = relief.load()
    for y in range(rh):
        v = y / max(1, rh - 1)
        edge_y = min(1.0, min(v, 1.0 - v) / 0.10)
        for x in range(rw):
            u = x / max(1, rw - 1)
            edge_x = min(1.0, min(u, 1.0 - u) / 0.10)
            edge = edge_x * edge_y

            val = dpx[x, y] / 255.0
            r_fg = max(-1.0, min(1.0, (val - fg_mean) * 2.2)) * edge
            r_bg = max(-1.0, min(1.0, (val - bg_mean) * 1.8)) * edge

            rc = max(0, min(255, int(round(128 + r_fg * 127))))
            gc = max(0, min(255, int(round(128 + r_bg * 127))))
            rpx[x, y] = (rc, gc, 128)

    buf = io.BytesIO()
    relief.save(buf, "PNG")
    return buf.getvalue()


def centred_depth(depth_path: Path, layer: Image.Image) -> bytes:
    """Resize a grayscale depth map (bright = near) and shift it so the layer's mean depth is 128."""
    depth = Image.open(depth_path).convert("L").resize((192, 416), Image.Resampling.BILINEAR)
    depth = depth.filter(ImageFilter.GaussianBlur(radius=2.0))
    alpha = layer.convert("RGBA").split()[-1].resize(depth.size, Image.Resampling.BILINEAR)
    histogram = depth.histogram(alpha.point(lambda a: 255 if a >= 128 else 0))
    count = sum(histogram)
    mean = sum(i * n for i, n in enumerate(histogram)) / count if count else 128.0
    depth = depth.point(lambda v: max(0, min(255, round(128 + (v - mean) * 1.6))))
    buf = io.BytesIO()
    depth.save(buf, "PNG")
    return buf.getvalue()


def main() -> None:
    parser = argparse.ArgumentParser(description="Pack layered assets into a .wpbundle for Parallax Live.")
    parser.add_argument("--bg", required=True, type=Path, help="Clean background plate (JPG or PNG)")
    parser.add_argument("--fg", required=True, type=Path, help="Foreground subject cutout with alpha (PNG or WebP)")
    parser.add_argument("--depth", type=Path, help="Optional grayscale depth map (bright=near, dark=far)")
    parser.add_argument("--mid", type=Path, help="Optional midground cutout with alpha (PNG or WebP)")
    parser.add_argument("--depth-bg", type=Path, help="Optional depth map for the background")
    parser.add_argument("--depth-mid", type=Path, help="Optional depth map for the midground")
    parser.add_argument("--depth-fg", type=Path, help="Optional depth map for the foreground")
    parser.add_argument("--fx", type=Path, help="Optional foreground overlay cutout (floating crystals/sparks)")
    parser.add_argument("--depth-fx", type=Path, help="Optional depth map for the FX overlay")
    parser.add_argument("--emissive", type=Path, help="Optional RGB emissive glow mask for the foreground")
    parser.add_argument("--mid-blend", choices=("normal", "additive"), default="normal", help="Midground blend mode")
    parser.add_argument("--fx-blend", choices=("normal", "additive"), default="normal", help="FX overlay blend mode")
    parser.add_argument("--mid-spin", type=float, default=0.0, help="Optional midground slow rotation (deg/sec)")
    parser.add_argument("--emissive-strength", type=float, default=0.0, help="Optional emissive glow strength (0..0.8)")
    parser.add_argument("--fog", type=float, default=0.12, help="Haze on far layers, 0..0.5")
    parser.add_argument("--sway", type=Path, help="Optional grayscale wind-sway weight map")
    parser.add_argument("--swing", type=Path, help="Optional RGB wind direction/lag map")
    parser.add_argument("--title", default="", help="Display label stored in meta.json")
    parser.add_argument("--style", default="", help="Style tag stored in meta.json")
    parser.add_argument("--tint", default="255,247,232", help="RGB tint for ambient motes (e.g. 186,230,253)")
    parser.add_argument("--max-side", type=int, default=2160,
                        help="Downscale master artwork (e.g. 2160x3840) so longest side is at most this many pixels (0 = keep size). "
                             "Default 2160 matches Moto G45 runtime cap cleanly; engine also caps to 4096.")
    parser.add_argument("--out", required=True, type=Path, help="Output .wpbundle path")
    args = parser.parse_args()

    try:
        tint = [int(c.strip()) for c in args.tint.split(",")]
    except ValueError:
        parser.error("--tint must be 3 comma-separated integers (R,G,B)")
    if len(tint) != 3 or any(not 0 <= c <= 255 for c in tint):
        parser.error("--tint must be 3 comma-separated integers in 0..255 (R,G,B)")

    if args.sway and args.swing and Image.open(args.sway).size != Image.open(args.swing).size:
        parser.error("--sway and --swing must have the same dimensions")

    bg = Image.open(args.bg).convert("RGB")
    longest = max(bg.size)
    if args.max_side and longest > args.max_side:
        scale = args.max_side / longest
        bg = bg.resize((round(bg.width * scale), round(bg.height * scale)), Image.Resampling.LANCZOS)
    fg = Image.open(args.fg).convert("RGBA")
    if fg.size != bg.size:
        fg = fg.resize(bg.size, Image.Resampling.LANCZOS)

    bg_buf = io.BytesIO()
    bg.save(bg_buf, "JPEG", quality=92)

    fg_buf = io.BytesIO()
    fg.save(fg_buf, "WEBP", quality=92, method=4)

    mid = None
    if args.mid:
        mid = Image.open(args.mid).convert("RGBA")
        if mid.size != bg.size:
            mid = mid.resize(bg.size, Image.Resampling.LANCZOS)
    if args.depth_mid and mid is None:
        parser.error("--depth-mid needs --mid")
    fx = None
    if args.fx:
        fx = Image.open(args.fx).convert("RGBA")
        if fx.size != bg.size:
            fx = fx.resize(bg.size, Image.Resampling.LANCZOS)
    if args.depth_fx and fx is None:
        parser.error("--depth-fx needs --fx")
    if not 0.0 <= args.fog <= 0.5:
        parser.error("--fog must be between 0 and 0.5")

    thumb = bg.convert("RGBA")
    if mid is not None:
        thumb.alpha_composite(mid)
    thumb.alpha_composite(fg)
    if fx is not None:
        thumb.alpha_composite(fx)
    thumb = thumb.convert("RGB")
    thumb.thumbnail((360, 780), Image.Resampling.LANCZOS)
    thumb_buf = io.BytesIO()
    thumb.save(thumb_buf, "PNG")

    has_relief = any((args.depth, args.depth_bg, args.depth_mid, args.depth_fg, args.depth_fx))
    scene_cfg = {"atmosphere": {"fog": args.fog}}
    if args.mid_blend == "additive":
        scene_cfg["midBlend"] = "additive"
    if args.fx_blend == "additive":
        scene_cfg["fxBlend"] = "additive"
    if args.mid_spin:
        scene_cfg["midSpin"] = max(-12.0, min(12.0, args.mid_spin))
    if args.emissive and args.emissive_strength > 0.0:
        scene_cfg["emissive"] = max(0.0, min(0.8, args.emissive_strength))
    meta = {
        "version": 2,
        "character": args.title or args.out.stem,
        "style": args.style,
        "width": bg.width,
        "height": bg.height,
        "tint": tint,
        "relief": has_relief,
        "scene": scene_cfg,
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.out, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("bg.jpg", bg_buf.getvalue())
        zf.writestr("fg.webp", fg_buf.getvalue())
        zf.writestr("thumb.png", thumb_buf.getvalue())
        zf.writestr("meta.json", json.dumps(meta, indent=2) + "\n")
        if args.depth:
            zf.writestr("relief.png", build_relief_map(args.depth, fg))
        if mid is not None:
            mid_buf = io.BytesIO()
            mid.save(mid_buf, "WEBP", quality=92, method=4)
            zf.writestr("mid.webp", mid_buf.getvalue())
        if fx is not None:
            fx_buf = io.BytesIO()
            fx.save(fx_buf, "WEBP", quality=92, method=4)
            zf.writestr("fx.webp", fx_buf.getvalue())
        for path, layer, name in ((args.depth_bg, bg, "depth_bg.png"),
                                  (args.depth_mid, mid, "depth_mid.png"),
                                  (args.depth_fg, fg, "depth_fg.png"),
                                  (args.depth_fx, fx, "depth_fx.png")):
            if path:
                zf.writestr(name, centred_depth(path, layer))
        if args.emissive:
            em = Image.open(args.emissive).convert("RGB")
            em.thumbnail((512, 512), Image.Resampling.LANCZOS)
            em_buf = io.BytesIO()
            em.save(em_buf, "PNG")
            zf.writestr("emissive.png", em_buf.getvalue())
        if args.sway:
            zf.write(args.sway, "sway.png")
        if args.swing:
            zf.write(args.swing, "swing.png")

    print(f"Packed {args.out} ({args.out.stat().st_size / 1024:.1f} KiB, relief={has_relief})")


if __name__ == "__main__":
    main()

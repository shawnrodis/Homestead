#!/usr/bin/env python3
"""Regenerate the Companion launcher icons from assets/icon3.png.

The unified icon is a finished square tile (house artwork baked onto
a charcoal background with its own rounded corners). Shipping that
tile as a plain mipmap makes Android show it square and unmasked,
unlike adaptive-icon apps. So the house artwork is lifted off the
tile and rebuilt as a proper adaptive icon:

  * background layer: full-bleed dark charcoal (warm radial glow,
    matching the tile), opaque to every edge of the 108dp canvas;
  * foreground layer: the house artwork only, solid part 59.5dp
    wide and centred, so every solid pixel sits inside the 66dp
    safe-zone circle (centre 33dp radius) and no launcher mask
    (circle, squircle, rounded square) can clip it;
  * legacy ic_launcher / ic_launcher_round mipmaps precomposed
    from the central 72dp the adaptive mask would show.

Needs Pillow and numpy. Run from anywhere:
    python3 android/tools/make_launcher_icons.py
"""

from collections import deque
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parents[2]
RES = ROOT / "android/app/src/main/res"
SOURCE = ROOT / "assets/icon3.png"

# density -> (adaptive layer px for 108dp, legacy icon px for 48dp)
DENSITIES = {
    "mdpi": (108, 48),
    "hdpi": (162, 72),
    "xhdpi": (216, 96),
    "xxhdpi": (324, 144),
    "xxxhdpi": (432, 192),
}
# Solid artwork width as a fraction of the 108dp adaptive canvas:
# 59.5dp, inside the 66dp safe zone with margin for the hill tips.
ARTWORK_FRACTION = 59.5 / 108


def extract_artwork():
    """House artwork from the square tile, on transparency."""
    rgb = np.asarray(Image.open(SOURCE).convert("RGB")).astype(np.float32)
    mx, mn = rgb.max(2), rgb.min(2)
    sat = mx - mn
    # Bright or saturated pixels are artwork; the charcoal tile
    # background is neither. Restrict to the artwork's neighbourhood
    # so tile-edge specks cannot join in.
    core = (mx > 145) | ((sat > 62) & (mx > 72))
    core[:58, :] = core[456:, :] = False
    core[:, :40] = core[:, 476:] = False
    core_img = Image.fromarray((core * 255).astype(np.uint8))
    core_img = core_img.filter(ImageFilter.MaxFilter(5))
    core_img = core_img.filter(ImageFilter.MinFilter(5))
    core = np.asarray(core_img) > 0

    # Fill interior holes (dark door/window paint) by flooding the
    # non-core background in from the border; whatever the flood
    # cannot reach is solid artwork.
    seen = np.zeros(core.shape, bool)
    queue = deque()
    border = ([(0, x) for x in range(512)] + [(511, x) for x in range(512)]
              + [(y, 0) for y in range(512)] + [(y, 511) for y in range(512)])
    for y, x in border:
        if not core[y, x] and not seen[y, x]:
            seen[y, x] = True
            queue.append((y, x))
    while queue:
        y, x = queue.popleft()
        for dy, dx in ((1, 0), (-1, 0), (0, 1), (0, -1)):
            ny, nx = y + dy, x + dx
            if 0 <= ny < 512 and 0 <= nx < 512 \
                    and not core[ny, nx] and not seen[ny, nx]:
                seen[ny, nx] = True
                queue.append((ny, nx))
    solid = ~seen
    # The door's dark paint reaches the dark ground at the base, so
    # the flood leaks into it; the house body is solid regardless.
    house = Image.new("L", (512, 512), 0)
    ImageDraw.Draw(house).polygon(
        [(256, 148), (390, 262), (390, 370), (122, 370), (122, 262)],
        fill=255)
    solid |= np.asarray(house) > 0

    # Soft alpha falloff outside the solid artwork keeps a hint of
    # the tile's painted glow without its hard-edged dome.
    mask = Image.fromarray((solid * 255).astype(np.uint8))
    blurred = np.asarray(mask.filter(ImageFilter.GaussianBlur(2.4)))
    alpha = np.clip(blurred.astype(np.float32) / 255 * 1.85, 0, 1)
    # Fade the hill tips so they end inside the safe zone instead
    # of running to the tile edges as painted.
    yy, xx = np.mgrid[0:512, 0:512]
    fade = np.ones_like(alpha)
    hills = yy > 360
    fade[hills] = (np.clip((xx[hills] - 52) / 48, 0, 1)
                   * np.clip((460 - xx[hills]) / 48, 0, 1))
    alpha = (alpha * fade * 255).astype(np.uint8)
    return Image.fromarray(np.dstack([rgb, alpha]).astype(np.uint8), "RGBA")


def background(size):
    """Full-bleed dark charcoal with the tile's warm centre glow."""
    yy, xx = np.mgrid[0:size, 0:size]
    dist = np.sqrt(((xx - size / 2) / (size * 0.72)) ** 2
                   + ((yy - size / 2) / (size * 0.72)) ** 2)
    dist = np.clip(dist, 0, 1)
    centre = np.array([62, 56, 48], float)
    edge = np.array([34, 35, 39], float)
    rgb = centre * (1 - dist[:, :, None]) + edge * dist[:, :, None]
    rgba = np.dstack([rgb, np.full((size, size), 255)])
    return Image.fromarray(rgba.astype(np.uint8), "RGBA")


def foreground(artwork, size):
    """Artwork centred on a transparent 108dp canvas, safe-zoned."""
    alpha = np.asarray(artwork.getchannel("A"))
    ys, xs = np.where(alpha > 10)
    crop = artwork.crop((xs.min(), ys.min(), xs.max() + 1, ys.max() + 1))
    solid_ys, solid_xs = np.where(alpha > 128)
    scale = size * ARTWORK_FRACTION / (solid_xs.max() - solid_xs.min() + 1)
    art = crop.resize((round(crop.width * scale),
                       round(crop.height * scale)), Image.LANCZOS)
    solid_cx = ((solid_xs.min() + solid_xs.max()) / 2 - xs.min()) * scale
    solid_cy = ((solid_ys.min() + solid_ys.max()) / 2 - ys.min()) * scale
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    canvas.alpha_composite(art, (round(size / 2 - solid_cx),
                                 round(size / 2 - solid_cy)))
    return canvas


def check_safe_zone(fg, size):
    """Assert solid artwork stays in the central 66dp safe circle."""
    alpha = np.asarray(fg.getchannel("A"))
    ys, xs = np.where(alpha > 128)
    radius = np.sqrt((xs - size / 2) ** 2 + (ys - size / 2) ** 2)
    safe_radius = size * 33 / 108
    assert radius.max() <= safe_radius + 1, \
        f"artwork radius {radius.max():.1f}px exceeds safe {safe_radius:.1f}px"
    return xs.min(), ys.min(), xs.max(), ys.max(), radius.max()


def main():
    artwork = extract_artwork()
    composed = None
    for density, (layer_px, legacy_px) in DENSITIES.items():
        out = RES / f"mipmap-{density}"
        out.mkdir(parents=True, exist_ok=True)
        bg = background(layer_px)
        fg = foreground(artwork, layer_px)
        bbox = check_safe_zone(fg, layer_px)
        bg.save(out / "ic_launcher_background.png")
        fg.save(out / "ic_launcher_foreground.png")
        print(f"{density}: layers {layer_px}px, solid bbox "
              f"{bbox[:4]}, max radius {bbox[4]:.1f}px "
              f"(safe {layer_px * 33 / 108:.1f}px)")

        if composed is None:
            composed = background(432)
            composed.alpha_composite(foreground(artwork, 432))
            # The central 72dp of 108dp is what a launcher mask shows.
            composed = composed.crop((72, 72, 360, 360))
        legacy = composed.resize((legacy_px, legacy_px), Image.LANCZOS)
        legacy.save(out / "ic_launcher.png")
        # Round legacy icon: same art, circular mask, clear corners.
        supersample = 4
        mask = Image.new("L", (legacy_px * supersample,) * 2, 0)
        ImageDraw.Draw(mask).ellipse(
            [0, 0, legacy_px * supersample - 1,
             legacy_px * supersample - 1], fill=255)
        mask = mask.resize((legacy_px, legacy_px), Image.LANCZOS)
        round_icon = legacy.copy()
        round_icon.putalpha(mask)
        round_icon.save(out / "ic_launcher_round.png")
        print(f"{density}: legacy + round {legacy_px}px")


if __name__ == "__main__":
    main()

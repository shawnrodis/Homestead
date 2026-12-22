#!/usr/bin/env python3
"""Regenerate the Companion launcher icons from assets/icon5-win.png.

Proper adaptive icon, same artwork as desktop:
  * background: full-bleed dark charcoal, opaque to every edge;
  * foreground: house artwork scaled so every solid pixel sits inside
    the 66dp safe-zone circle of the 108dp canvas (no mask clips it);
  * monochrome: house silhouette for Android 13+ themed icons;
  * legacy + round mipmaps precomposed from the central 72dp.

Needs Pillow and numpy. Run from anywhere:
    python3 android/tools/make_launcher_icons.py
"""
from pathlib import Path
import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
RES = ROOT / "android/app/src/main/res"
DENSITIES = {"mdpi": (108,48), "hdpi": (162,72), "xhdpi": (216,96),
             "xxhdpi": (324,144), "xxxhdpi": (432,192)}

def background(size):
    yy, xx = np.mgrid[0:size, 0:size]
    d = np.clip(np.sqrt(((xx-size/2)/(size*.72))**2 + ((yy-size/2)/(size*.72))**2), 0, 1)
    centre, edge = np.array([42,42,50],float), np.array([29,29,36],float)
    rgb = centre*(1-d[...,None]) + edge*d[...,None]
    return Image.fromarray(np.dstack([rgb, np.full((size,size),255)]).astype(np.uint8))

def foreground(source, size):
    """Artwork centred, scaled to fit the 66dp safe circle (r=32.5dp)."""
    art = Image.open(source).convert("RGBA")
    a = np.asarray(art.getchannel("A")); ys, xs = np.where(a > 128)
    crop = art.crop((xs.min(), ys.min(), xs.max()+1, ys.max()+1))
    # Farthest solid pixel from the crop centre sets the scale.
    cy, cx = (ys.min()+ys.max())/2 - ys.min(), (xs.min()+xs.max())/2 - xs.min()
    solid = np.asarray(crop.getchannel("A")) > 128
    sy, sx = np.where(solid)
    max_r = np.sqrt((sx-cx)**2 + (sy-cy)**2).max()
    scale = (size * 32.5/108) / max_r
    w, h = round(crop.width*scale), round(crop.height*scale)
    canvas = Image.new("RGBA", (size,size), (0,0,0,0))
    canvas.alpha_composite(crop.resize((w,h), Image.LANCZOS),
                           (round(size/2 - cx*scale), round(size/2 - cy*scale)))
    alpha = np.asarray(canvas.getchannel("A")); fy, fx = np.where(alpha > 128)
    r = np.sqrt((fx-size/2)**2 + (fy-size/2)**2).max()
    assert r <= size*33/108 + 1, f"solid radius {r:.1f} exceeds safe {size*33/108:.1f}"
    return canvas

def main():
    composed = None
    for density, (layer_px, legacy_px) in DENSITIES.items():
        out = RES / f"mipmap-{density}"; out.mkdir(parents=True, exist_ok=True)
        background(layer_px).save(out/"ic_launcher_background.png")
        foreground(ROOT/"assets/icon5-win.png", layer_px).save(out/"ic_launcher_foreground.png")
        # Themed-icon silhouette (assets/icon-mono.png, window cut out).
        foreground(ROOT/"assets/icon-mono.png", layer_px).save(out/"ic_launcher_monochrome.png")
        if composed is None:
            composed = background(432)
            composed.alpha_composite(foreground(ROOT/"assets/icon5-win.png", 432))
            composed = composed.crop((72,72,360,360))  # central 72dp
        legacy = composed.resize((legacy_px,legacy_px), Image.LANCZOS)
        legacy.save(out/"ic_launcher.png")
        ss = 4
        mask = Image.new("L", (legacy_px*ss,)*2, 0)
        ImageDraw.Draw(mask).ellipse([0,0,legacy_px*ss-1,legacy_px*ss-1], fill=255)
        rnd = legacy.copy(); rnd.putalpha(mask.resize((legacy_px,legacy_px), Image.LANCZOS))
        rnd.save(out/"ic_launcher_round.png")
        print(density, "ok")

if __name__ == "__main__":
    main()

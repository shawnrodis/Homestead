#!/usr/bin/env python3
"""Regenerate every Homestead icon from the flat geometric house artwork.

One artwork, adapted per environment:
  icon5.png       full charcoal tile, rounded transparent corners (1024)
  icon5-mac.png   same tile inset to Apple's template (824 body on 1024)
  icon5-win.png   house artwork only on transparency (512, Windows)
  Homestead5.ico  Windows exe/installer/shortcut icon (backgroundless)
  tray_icon5.rgba Windows tray, 64x64 raw RGBA (backgroundless)
  tray_template.* macOS menu-bar monochrome template silhouette, 64x64
  icon-mono.png   monochrome silhouette (Android themed icon source)
  icon-readme.png GitHub README tile, smooth transparent rounded edges
  AppIcon5.icon/   Tahoe adaptive layers: light charcoal, dark near-black,
                  tinted grayscale (full-bleed; Icon Composer masks)

Companion launcher icons are built by android/tools/make_launcher_icons.py
from icon5-win.png. Needs Pillow + numpy:
    python3 assets/make_icons.py
"""
from pathlib import Path
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

ROOT = Path(__file__).resolve().parent
S, SS = 1024, 2

def hgrad(c1, c2, size=1024):
    x = np.linspace(0, 1, size)[None, :].repeat(size, 0)
    a, b = np.array(c1, float), np.array(c2, float)
    rgb = a * (1 - x[..., None]) + b * x[..., None]
    return Image.fromarray(np.dstack([rgb, np.full((size, size), 255)]).astype(np.uint8))

def radial(centre, edge, size=1024):
    yy, xx = np.mgrid[0:size, 0:size]
    d = np.clip(np.sqrt(((xx - size/2)/(size*.72))**2 + ((yy - size/2)/(size*.72))**2), 0, 1)
    a, b = np.array(centre, float), np.array(edge, float)
    rgb = a * (1 - d[..., None]) + b * d[..., None]
    return Image.fromarray(np.dstack([rgb, np.full((size, size), 255)]).astype(np.uint8))

def scaled(img, size):
    return img.resize((size, size), Image.LANCZOS)

def artwork(mode="color"):
    """House only, on transparency, 1024 canvas."""
    size = S * SS
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    if mode == "tinted":
        roof = scaled(hgrad((155,155,155), (105,105,105)), size)
        body_c, facet, mull = (238,238,238), (172,172,172), (92,92,92)
        win = scaled(hgrad((255,255,255), (212,212,212)), size)
        bar = scaled(hgrad((145,145,145), (100,100,100)), size)
    elif mode == "mono":
        roof = win = bar = None
        body_c = facet = (0,0,0); mull = None
    else:
        roof = scaled(hgrad((56,165,255), (124,58,237)), size)
        body_c, facet, mull = (240,243,247), (163,174,191), (122,84,58)
        win = scaled(hgrad((255,222,168), (255,154,64)), size)
        bar = scaled(hgrad((56,165,255), (124,58,237)), size)
    if mode == "color":
        glow = Image.new("RGBA", (size, size), (0,0,0,0))
        ImageDraw.Draw(glow).ellipse([520*SS,470*SS,905*SS,795*SS], fill=(255,150,60,85))
        im.alpha_composite(glow.filter(ImageFilter.GaussianBlur(65*SS)))
    d = ImageDraw.Draw(im)
    body = [(512,400),(792,578),(792,788),(232,788),(232,578)]
    # Soft shadow so the white body keeps an edge on light backgrounds
    # (Windows backgroundless icon on a light taskbar/desktop).
    if mode == "color":
        sh = Image.new("RGBA", (size, size), (0,0,0,0))
        sd = ImageDraw.Draw(sh)
        sd.polygon([(x*SS,(y+12)*SS) for x,y in body], fill=(15,18,28,70))
        sd.polygon([(x*SS,(y+12)*SS) for x,y in [(150,468),(512,238),(874,468),(874,572),(512,368),(150,572)]], fill=(15,18,28,55))
        im.alpha_composite(sh.filter(ImageFilter.GaussianBlur(14*SS)))
        d = ImageDraw.Draw(im)
    d.polygon([(x*SS,y*SS) for x,y in body], fill=body_c+(255,))
    d.polygon([(x*SS,y*SS) for x,y in [(232,578),(362,495),(362,788),(232,788)]], fill=facet+(255,))
    if mode != "mono":
        wm = Image.new("L", (size,size), 0)
        ImageDraw.Draw(wm).rounded_rectangle([525*SS,532*SS,792*SS,702*SS], radius=20*SS, fill=255)
        im.paste(win, (0,0), wm); d = ImageDraw.Draw(im)
        d.rectangle([652*SS,532*SS,668*SS,702*SS], fill=mull+(255,))
        d.rectangle([668*SS,610*SS,792*SS,624*SS], fill=mull+(255,))
    roof_pts = [(150,468),(512,238),(874,468),(874,572),(512,368),(150,572)]
    if mode == "mono":
        d.polygon([(x*SS,y*SS) for x,y in roof_pts], fill=(0,0,0,255))
    else:
        m = Image.new("L", (size,size), 0)
        ImageDraw.Draw(m).polygon([(x*SS,y*SS) for x,y in roof_pts], fill=255)
        im.paste(roof, (0,0), m)
    bm = Image.new("L", (size,size), 0)
    ImageDraw.Draw(bm).rounded_rectangle([150*SS,784*SS,874*SS,830*SS], radius=23*SS, fill=255)
    if mode == "mono":
        im.paste((0,0,0,255), (0,0), bm)
        cut = Image.new("L", (size,size), 0)
        ImageDraw.Draw(cut).rounded_rectangle([525*SS,532*SS,758*SS,702*SS], radius=20*SS, fill=255)
        a = np.array(im); a[...,3] = np.where(np.array(cut) > 0, 0, a[...,3])
        im = Image.fromarray(a)
    else:
        im.paste(bar, (0,0), bm)
    return im.resize((S,S), Image.LANCZOS)

def tile(centre, edge, mode="color", rounded=True):
    size = S * SS
    bg = scaled(radial(centre, edge), size)
    if rounded:
        m = Image.new("L", (size,size), 0)
        ImageDraw.Draw(m).rounded_rectangle([0,0,size-1,size-1], radius=228*SS, fill=255)
        out = Image.new("RGBA", (size,size), (0,0,0,0)); out.paste(bg, (0,0), m)
    else:
        out = bg
    out.alpha_composite(scaled(artwork(mode), size))
    return out.resize((S,S), Image.LANCZOS)

def fit(art, canvas, width_frac):
    """Artwork cropped to its solid bbox, centred at width_frac of canvas."""
    a = np.asarray(art.getchannel("A"))
    ys, xs = np.where(a > 40)
    crop = art.crop((xs.min(), ys.min(), xs.max()+1, ys.max()+1))
    w = round(canvas * width_frac); h = round(crop.height * w / crop.width)
    if h > canvas * width_frac:
        h = round(canvas * width_frac); w = round(crop.width * h / crop.height)
    out = Image.new("RGBA", (canvas,canvas), (0,0,0,0))
    out.alpha_composite(crop.resize((w,h), Image.LANCZOS), ((canvas-w)//2, (canvas-h)//2))
    return out

def main():
    light = tile((42,42,50), (29,29,36))                    # charcoal
    dark = tile((23,23,25), (16,16,19))                     # near-black
    tinted = tile((40,40,40), (26,26,26), mode="tinted")
    art = artwork()
    light.save(ROOT/"icon5.png")
    light.save(ROOT/"icon-readme.png")
    # Mac fallback: 824x824 body centred on a transparent 1024 canvas.
    mac = Image.new("RGBA", (S,S), (0,0,0,0))
    mac.alpha_composite(light.resize((824,824), Image.LANCZOS), (100,100))
    mac.save(ROOT/"icon5-mac.png")
    # Tahoe adaptive layers are full-bleed; Icon Composer applies the mask.
    layers = ROOT/"AppIcon5.icon"/"Assets"; layers.mkdir(parents=True, exist_ok=True)
    tile((42,42,50), (29,29,36), rounded=False).save(layers/"light.png")
    tile((23,23,25), (16,16,19), rounded=False).save(layers/"dark.png")
    tile((40,40,40), (26,26,26), mode="tinted", rounded=False).save(layers/"tinted.png")
    # Windows: backgroundless artwork.
    fit(art, 512, 0.94).save(ROOT/"icon5-win.png")
    fit(artwork("mono"), 512, 0.94).save(ROOT/"icon-mono.png")
    ico = fit(art, 256, 0.96)
    ico.save(ROOT/"Homestead5.ico", sizes=[(16,16),(24,24),(32,32),(48,48),(64,64),(128,128),(256,256)])
    tray = fit(art, 64, 0.96)
    (ROOT/"tray_icon5.rgba").write_bytes(tray.tobytes())
    tmpl = fit(artwork("mono"), 64, 0.92)
    tmpl.save(ROOT/"tray_template.png")
    (ROOT/"tray_template.rgba").write_bytes(tmpl.tobytes())
    print("icons regenerated")

if __name__ == "__main__":
    main()

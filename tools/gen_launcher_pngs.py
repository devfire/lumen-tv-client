"""Rasterize the Lumen mascot into the legacy mipmap PNGs (API 24-25) and build/*-preview.png. Run from the project root; mirrors the vectors in app/src/main/res/drawable/ic_launcher_*.xml."""
import os
from PIL import Image, ImageDraw
CREAM, DARK, AMBER, PINK, BASE = (232, 228, 216), (27, 27, 31), (255, 200, 87), (255, 138, 128), (168, 163, 151)
SS = 4  # supersample


def mascot(d, s):
    """Draw at scale s (1 unit = s px)."""
    def E(cx, cy, rx, ry, fill): d.ellipse([(cx - rx) * s, (cy - ry) * s, (cx + rx) * s, (cy + ry) * s], fill=fill)
    def R(x0, y0, x1, y1, r, fill): d.rounded_rectangle([x0 * s, y0 * s, x1 * s, y1 * s], radius=r * s, fill=fill)
    R(46.5, 71, 61.5, 82, 3, BASE + (255,))
    for y in (75, 78.5):
        d.line([(48 * s, y * s), (60 * s, y * s)], fill=DARK + (90,), width=round(1.5 * s))
    E(54, 48, 24, 24, CREAM + (255,))
    hl = Image.new("RGBA", d._image.size, (0, 0, 0, 0))
    hd = ImageDraw.Draw(hl)
    hd.ellipse([(45 - 4) * s, (37 - 2.5) * s, (45 + 4) * s, (37 + 2.5) * s], fill=(255, 255, 255, 178))
    hl = hl.rotate(35, center=(45 * s, 37 * s), resample=Image.BICUBIC)
    d._image.alpha_composite(hl)
    E(41.5, 52, 3.2, 2, PINK + (153,))
    E(66.5, 52, 3.2, 2, PINK + (153,))
    E(45.5, 47, 2.6, 2.6, DARK + (255,))
    E(62.5, 47, 2.6, 2.6, DARK + (255,))
    # smile: quadratic (48.5,53)->(54,58.5)->(59.5,53) ≈ arc of radius 6.87 centred (54,48.88)
    r = 6.87 * s
    d.arc([54 * s - r, 48.88 * s - r, 54 * s + r, 48.88 * s + r], 37, 143, fill=DARK + (255,), width=round(2.2 * s))
    for x in (48.5, 59.5):
        E(x, 53, 1.1, 1.1, DARK + (255,))


def background(w, h, cx, cy, stars):
    r = 50 * w / 108
    img = Image.new("RGBA", (w, h), DARK + (255,))
    glow = Image.new("L", (w, h))
    rows = []
    for y in range(h):
        dy2 = (y - cy) ** 2
        rows.append(bytes(round(102 * max(0.0, 1 - ((x - cx) ** 2 + dy2) ** 0.5 / r)) for x in range(w)))
    glow.frombytes(b"".join(rows))
    img.paste(Image.new("RGBA", (w, h), AMBER + (255,)), (0, 0), glow)
    d = ImageDraw.Draw(img)
    for sx, sy in stars:
        u = w / 108
        d.ellipse([(sx - 1.5) * u, (sy - 1.5) * u, (sx + 1.5) * u, (sy + 1.5) * u], fill=CREAM + (128,))
    return img


def icon(size):
    """Full adaptive icon as the launcher masks it (centre 72/108), rounded corners, `size` px."""
    full = size * 108 // 72
    s = full / 108 * SS
    img = background(full * SS, full * SS, 54 * s, 48 * s, [(27, 33), (81, 33), (27, 75), (81, 75)])
    mascot(ImageDraw.Draw(img), s)
    img = img.resize((full, full), Image.LANCZOS).crop(((full - size) // 2,) * 2 + ((full + size) // 2,) * 2)
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size, size], radius=size // 5, fill=255)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out


if __name__ == "__main__":
    res = "app/src/main/res"
    for name, px in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
        os.makedirs(f"{res}/mipmap-{name}", exist_ok=True)
        icon(px).save(f"{res}/mipmap-{name}/ic_launcher.png")
    icon(432).save("build/icon-preview.png")
    # banner preview (320x180 units, mascot scaled 1.6 about its centre, centred at 160,88)
    s = 2 * SS
    img = background(320 * s, 180 * s, 160 * s, 88 * s, [])
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    mascot(ImageDraw.Draw(layer), s * 1.6)
    ox, oy = round(160 * s - 54 * s * 1.6), round(88 * s - 53 * s * 1.6)
    img.alpha_composite(layer.crop((max(0, -ox), max(0, -oy), img.width, img.height)), (max(0, ox), max(0, oy)))
    img.resize((640, 360), Image.LANCZOS).save("build/banner-preview.png")

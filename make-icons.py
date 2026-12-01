# Runs inside GitHub Actions: puts the Pocketly icon (stacked coins) into the Android project.
import glob, os
from PIL import Image, ImageDraw

RES = "android/app/src/main/res"
IVORY = (244, 234, 210)
COINS = [(26, 56, (138, 106, 47)), (30, 43, (184, 147, 90)), (26, 30, (217, 188, 132))]


def coins(draw, n, scale):
    u = n / 96.0
    cx = cy = n / 2.0
    for x, y, col in COINS:
        x0 = cx + (x - 48) * u * scale
        y0 = cy + (y - 48.5) * u * scale
        x1 = cx + (x + 42 - 48) * u * scale
        y1 = cy + (y + 11 - 48.5) * u * scale
        draw.rounded_rectangle([x0, y0, x1, y1], radius=5.5 * u * scale, fill=col)


def background(n):
    img = Image.new("RGB", (n, n))
    px = img.load()
    c0, c1 = (255, 252, 244), (232, 214, 172)
    for y in range(n):
        for x in range(n):
            t = (x + y) / (2.0 * n)
            px[x, y] = tuple(int(c0[i] + (c1[i] - c0[i]) * t) for i in range(3))
    return img


def legacy(size, round_):
    S = 4
    n = size * S
    img = background(n).convert("RGBA")
    coins(ImageDraw.Draw(img), n, 1.0)
    if round_:
        mask = Image.new("L", (n, n), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, n - 1, n - 1], fill=255)
        img.putalpha(mask)
    return img.resize((size, size), Image.LANCZOS)


def foreground(size):
    S = 4
    n = size * S
    img = Image.new("RGBA", (n, n), (0, 0, 0, 0))
    coins(ImageDraw.Draw(img), n, 0.95)
    return img.resize((size, size), Image.LANCZOS)


dens = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
for d, px in dens.items():
    folder = os.path.join(RES, "mipmap-" + d)
    os.makedirs(folder, exist_ok=True)
    legacy(px, False).save(os.path.join(folder, "ic_launcher.png"))
    legacy(px, True).save(os.path.join(folder, "ic_launcher_round.png"))
    foreground(int(px * 108 / 48)).save(os.path.join(folder, "ic_launcher_foreground.png"))

os.makedirs(os.path.join(RES, "values"), exist_ok=True)
with open(os.path.join(RES, "values", "ic_launcher_background.xml"), "w") as f:
    f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">#F4EAD2</color>\n</resources>\n')

# plain ivory splash (replaces the default Capacitor splash image)
for path in glob.glob(os.path.join(RES, "drawable*", "splash.png")):
    w, h = Image.open(path).size
    Image.new("RGB", (w, h), IVORY).save(path)

print("icons done")

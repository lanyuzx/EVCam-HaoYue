#!/usr/bin/env python3
"""Generate EVCam launcher/splash icons from a vector-style red lens drawing.

The design mirrors the supplied reference: gray background, thin white outer
ring, red gradient lens ring with white swooshes, red center dome and a small
white highlight. Generated at 2x and downsampled for clean edges.
"""

from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent.parent
RES = ROOT / "app" / "src" / "main" / "res"

S = 2048  # supersampled canvas
C = S // 2
BG = (110, 120, 133, 255)       # #6E7885
WHITE = (255, 255, 255, 255)
RED_LIGHT = (255, 92, 92)
RED_DARK = (214, 0, 0)


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def diagonal_gradient(size, c1, c2):
    img = Image.new("RGB", (512, 512))
    px = img.load()
    for y in range(512):
        for x in range(512):
            t = (x + y) / 1022.0
            px[x, y] = lerp(c1, c2, max(0.0, min(1.0, t)))
    return img.resize((size, size), Image.LANCZOS)


def radial_gradient(size, c1, c2):
    img = Image.new("RGB", (512, 512))
    px = img.load()
    center = 255.5
    maxd = 255.5 * 1.414
    for y in range(512):
        for x in range(512):
            d = ((x - center) ** 2 + (y - center) ** 2) ** 0.5
            t = min(1.0, d / maxd)
            px[x, y] = lerp(c1, c2, t)
    return img.resize((size, size), Image.LANCZOS)


def ring_mask(size, outer_r, inner_r):
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    d.ellipse((C - outer_r, C - outer_r, C + outer_r, C + outer_r), fill=255)
    d.ellipse((C - inner_r, C - inner_r, C + inner_r, C + inner_r), fill=0)
    return mask


def rounded_arc(draw, bbox, start, end, width):
    draw.arc(bbox, start=start, end=end, fill=WHITE, width=width)
    # Pillow 的 arc 没有圆角端点，用两个圆补上。
    import math
    cx = (bbox[0] + bbox[2]) / 2
    cy = (bbox[1] + bbox[3]) / 2
    rx = (bbox[2] - bbox[0]) / 2
    ry = (bbox[3] - bbox[1]) / 2
    r = width / 2
    for ang in (start, end):
        a = math.radians(ang)
        x = cx + rx * math.cos(a)
        y = cy + ry * math.sin(a)
        draw.ellipse((x - r, y - r, x + r, y + r), fill=WHITE)


def make_lens():
    """Transparent lens artwork at S x S."""
    lens = Image.new("RGBA", (S, S), (0, 0, 0, 0))

    # 红色渐变环
    grad = diagonal_gradient(S, RED_LIGHT, RED_DARK).convert("RGBA")
    mask = ring_mask(S, 660, 500)
    lens.paste(grad, (0, 0), mask)

    # 白色弧形高光（覆盖在红环上，形成镜头反光）
    d = ImageDraw.Draw(lens)
    arc_box = (C - 590, C - 590, C + 590, C + 590)
    rounded_arc(d, arc_box, 195, 345, 140)   # 上方
    rounded_arc(d, arc_box, 100, 160, 140)   # 左下
    rounded_arc(d, arc_box, 15, 75, 140)     # 右下

    # 中央红色圆顶
    dome = radial_gradient(760, RED_LIGHT, RED_DARK).convert("RGBA")
    dome_mask = Image.new("L", (760, 760), 0)
    ImageDraw.Draw(dome_mask).ellipse((0, 0, 759, 759), fill=255)
    lens.paste(dome, (C - 380, C - 380), dome_mask)

    # 中央白色高光点
    d.ellipse((C + 100, C - 170, C + 212, C - 58), fill=WHITE)

    # 最外圈细白环
    d.ellipse((C - 950, C - 950, C + 950, C + 950), outline=WHITE, width=20)
    return lens


def circle_mask(size, radius):
    mask = Image.new("L", (size, size), 0)
    ImageDraw.Draw(mask).ellipse(
        (C - radius, C - radius, C + radius, C + radius), fill=255)
    return mask


def save_webp(img, path, size):
    img.resize((size, size), Image.LANCZOS).save(path, "WEBP", quality=92)


def main():
    lens = make_lens()
    master = Image.new("RGBA", (S, S), BG)
    master.alpha_composite(lens)
    master_1024 = master.resize((1024, 1024), Image.LANCZOS)

    round_master = master.copy()
    round_master.putalpha(circle_mask(S, 990))
    round_1024 = round_master.resize((1024, 1024), Image.LANCZOS)

    # 自适应图标前景：透明底，内容缩到安全区约 63%
    fg = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    inner = lens.resize((int(S * 0.63), int(S * 0.63)), Image.LANCZOS)
    fg.alpha_composite(inner, ((S - inner.width) // 2, (S - inner.height) // 2))

    bg = Image.new("RGBA", (S, S), BG)

    # 1024 主图与文档 logo
    master_1024.save(ROOT / "assets" / "logo.png")
    master_1024.resize((512, 512), Image.LANCZOS).save(
        ROOT / "app" / "src" / "main" / "ic_launcher-playstore.png")
    nav_icon = round_1024.resize((256, 256), Image.LANCZOS)
    nav_icon.save(RES / "drawable" / "nav_logo.png")
    nav_icon.save(RES / "drawable" / "splash_logo.png")

    densities = {
        "mdpi": (48, 108),
        "hdpi": (72, 162),
        "xhdpi": (96, 216),
        "xxhdpi": (144, 324),
        "xxxhdpi": (192, 432),
    }
    for name, (legacy, adaptive) in densities.items():
        folder = RES / f"mipmap-{name}"
        folder.mkdir(parents=True, exist_ok=True)
        save_webp(master, folder / "ic_launcher.webp", legacy)
        save_webp(round_master, folder / "ic_launcher_round.webp", legacy)
        save_webp(fg, folder / "ic_launcher_foreground.webp", adaptive)
        save_webp(bg, folder / "ic_launcher_background.webp", adaptive)

    print("icons written")
    print("preview:", ROOT / "assets" / "logo.png")


if __name__ == "__main__":
    main()

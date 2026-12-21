#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""开机自启 App 图标：紫色渐变底 + 时钟表盘 + 循环箭头（定时重复执行）。

HD 1024 源图，输出 96/144/192/288/384，与车机 native-hook 的 2x 密度一致。
"""
import math
import os
from PIL import Image, ImageDraw

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "res")
S = 1024


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def make():
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))

    # 紫色渐变圆角底
    top = (112, 70, 172)
    bot = (74, 42, 126)
    pad, radius = 52, 224
    grad = Image.new("RGBA", (S, S))
    gd = ImageDraw.Draw(grad)
    for y in range(S):
        gd.line([(0, y), (S, y)], fill=lerp(top, bot, y / S) + (255,))
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [pad, pad, S - pad, S - pad], radius=radius, fill=255)
    img.paste(grad, (0, 0), mask)

    d = ImageDraw.Draw(img)
    W = (255, 255, 255, 255)
    HINT = (255, 255, 255, 150)
    cx = cy = 512

    # 外圈循环弧（留一个缺口），半透明白
    r = 250
    d.arc([cx - r, cy - r, cx + r, cy + r],
          start=110, end=70, fill=HINT, width=16)

    # 循环弧末端箭头
    ang = math.radians(70)
    tipx = cx + r * math.cos(ang)
    tipy = cy + r * math.sin(ang)
    d.polygon([(tipx + 4, tipy - 34), (tipx + 40, tipy + 4), (tipx - 30, tipy + 8)],
              fill=HINT)

    # 时钟表盘
    r2 = 190
    d.ellipse([cx - r2, cy - r2, cx + r2, cy + r2], outline=W, width=36)

    # 指针（约 12:15）
    d.line([cx, cy, cx, cy - 116], fill=W, width=30)
    d.line([cx, cy, cx + 84, cy], fill=W, width=26)
    d.ellipse([cx - 22, cy - 22, cx + 22, cy + 22], fill=W)

    return img


def main():
    base = make()
    sizes = {
        "mipmap-mdpi": 96,
        "mipmap-hdpi": 144,
        "mipmap-xhdpi": 192,
        "mipmap-xxhdpi": 288,
        "mipmap-xxxhdpi": 384,
    }
    for folder, px in sizes.items():
        p = os.path.join(OUT, folder)
        os.makedirs(p, exist_ok=True)
        base.resize((px, px), Image.LANCZOS).save(
            os.path.join(p, "ic_launcher.png"), "PNG", optimize=True)
        print("{}/ic_launcher.png {}x{}".format(folder, px, px))

    base.resize((512, 512), Image.LANCZOS).save(
        os.path.join(OUT, "..", "icon-preview.png"), "PNG")
    print("preview -> app/icon-preview.png (512x512)")


if __name__ == "__main__":
    main()

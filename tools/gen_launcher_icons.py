#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
从 App 内的 logo（res/drawable-nodpi/oplayer_logo.png）生成全套启动图标。

输入：黑字白底的 OP logo（512x512）。
输出：
  1) mipmap-*/ic_launcher_logo.png        —— adaptive icon 的前景（透明底、黑色字形）
  2) mipmap-*/ic_launcher_monochrome.png  —— Android 13+ 主题图标（系统会重新上色）
  3) mipmap-*/ic_launcher.png             —— API 24/25 用的传统图标（白底圆角方块）
  4) mipmap-*/ic_launcher_round.png       —— 同上，圆形（白底圆）

原理：
  logo 是"黑字形 + 白底"，所以字形的 alpha 可以直接用亮度反推：
      alpha = 255 - luminance
  这样抗锯齿边缘也能保留，比直接二值化干净。

adaptive icon 的规格：
  画布 108dp，可见区域约 72dp（系统会按各家形状裁切），
  所以字形只占画布 72% 左右，四周留出被裁的安全区。
"""
import os
from PIL import Image, ImageDraw
import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
LOGO = os.path.join(RES, "drawable-nodpi", "oplayer_logo.png")

# 各密度目录 → (倍率)
DENSITIES = {
    "mipmap-mdpi": 1.0,
    "mipmap-hdpi": 1.5,
    "mipmap-xhdpi": 2.0,
    "mipmap-xxhdpi": 3.0,
    "mipmap-xxxhdpi": 4.0,
}

WHITE = (255, 255, 255, 255)
BLACK = (0, 0, 0, 255)


def load_glyph() -> Image.Image:
    """把白底黑字转成"透明底黑字"，并裁到内容边界"""
    im = Image.open(LOGO).convert("RGB")
    arr = np.asarray(im).astype(np.float32)
    lum = arr.mean(axis=2)                       # 0=黑 255=白
    raw = 255.0 - lum

    # logo 白底上还有一圈很淡的灰色描边/光晕（alpha 个位数），
    # 直接当 alpha 会让图标四周蒙一层灰，并且 getbbox() 裁不紧。
    # 这里把 alpha < 32 的一律抹掉，32~255 线性拉伸回 0~255，保留抗锯齿边缘。
    alpha = np.clip((raw - 32.0) * (255.0 / 223.0), 0, 255).astype(np.uint8)

    rgba = np.zeros((arr.shape[0], arr.shape[1], 4), dtype=np.uint8)
    rgba[..., 3] = alpha                          # RGB 全 0 = 黑色

    glyph = Image.fromarray(rgba, "RGBA")
    bbox = glyph.getbbox()
    if bbox:
        glyph = glyph.crop(bbox)
    print(f"字形尺寸: {glyph.size}")
    return glyph


def paste_scaled(canvas: Image.Image, glyph: Image.Image, target_w: int):
    """按宽度等比缩放字形并居中贴到画布上"""
    w, h = glyph.size
    scale = target_w / w
    new = glyph.resize((max(1, int(w * scale)), max(1, int(h * scale))), Image.LANCZOS)
    x = (canvas.width - new.width) // 2
    y = (canvas.height - new.height) // 2
    canvas.alpha_composite(new, (x, y))


def make_foreground(glyph: Image.Image, size: int) -> Image.Image:
    """
    adaptive icon 前景：透明画布 + 字形。

    占比 60% 而不是更满：logo 是"OP"这种横向字标，而 adaptive icon 会被
    各家 launcher 裁成圆形/方形，安全区只有画布直径的约 61%。
    按 60% 宽放置，圆形遮罩刚好不会切掉 O 和 P 的两端。
    """
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    paste_scaled(canvas, glyph, int(size * 0.60))
    return canvas


def make_legacy(glyph: Image.Image, size: int, round_icon: bool) -> Image.Image:
    """传统图标：白底（圆角方块 / 圆）+ 字形（占 78%）"""
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    if round_icon:
        d.ellipse((0, 0, size - 1, size - 1), fill=255)
    else:
        radius = int(size * 0.22)
        d.rounded_rectangle((0, 0, size - 1, size - 1), radius=radius, fill=255)
    white = Image.new("RGBA", (size, size), WHITE)
    canvas.paste(white, (0, 0), mask)
    paste_scaled(canvas, glyph, int(size * 0.78))
    return canvas


def main():
    glyph = load_glyph()
    for folder, scale in DENSITIES.items():
        out_dir = os.path.join(RES, folder)
        os.makedirs(out_dir, exist_ok=True)

        fg = 108 * scale
        make_foreground(glyph, int(fg)).save(os.path.join(out_dir, "ic_launcher_logo.png"))
        # monochrome 用同一份字形（系统会按主题上色，所以必须是"纯形状"）
        make_foreground(glyph, int(fg)).save(os.path.join(out_dir, "ic_launcher_monochrome.png"))

        legacy = 48 * scale
        make_legacy(glyph, int(legacy), False).save(os.path.join(out_dir, "ic_launcher.png"))
        make_legacy(glyph, int(legacy), True).save(os.path.join(out_dir, "ic_launcher_round.png"))
        print(f"{folder}: foreground={int(fg)}px legacy={int(legacy)}px")
    print("完成")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把设计稿 PNG 切成 Android 自适应图标的两层位图。

用法：
    python3 tools/make_icons.py

读 design/icon_source.png，写：
    res/mipmap-*/ic_launcher_bg.png   背景层：整张图满幅铺开 + 高斯模糊
    res/mipmap-*/ic_launcher_fg.png   前景层：整张图缩到 72/108 居中（安全区）

为什么要这么切（踩过的坑）：
  自适应图标的画布是 108×108dp，但启动器只显示**中间 72×72dp**，外面 18dp 是
  被裁掉的出血区。所以设计稿如果直接满幅放进去，左右各 1/6 会被切掉——鲸鱼尾巴
  和声波正好在那个位置。正确做法是把整张设计稿缩到 72dp 居中，四周用出血填满。

  设计稿的圆角外是纯黑，这里不裁圆角（启动器会按自己的形状裁），而是把黑角用
  邻近色补上，免得某些启动器用方角形状时露出黑三角。
"""
import os
import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
SRC = os.path.join(ROOT, "design", "icon_source.png")
RES = os.path.join(ROOT, "android", "app", "src", "main", "res")

DENSITIES = [("mdpi", 108), ("hdpi", 162), ("xhdpi", 216),
             ("xxhdpi", 324), ("xxxhdpi", 432)]
SAFE = 72.0 / 108.0      # 启动器可见区域占比
BLACK = 12


def load():
    im = Image.open(SRC).convert("RGB")
    a = np.asarray(im).copy()
    bad = a.max(axis=2) < BLACK
    if bad.any():
        # 圆角外的黑：用行/列方向最近的非黑像素铺过去
        h, w, _ = a.shape
        for y in range(h):
            good = np.where(~bad[y])[0]
            if len(good):
                a[y, :good[0]] = a[y, good[0]]
                a[y, good[-1] + 1:] = a[y, good[-1]]
        for x in range(w):
            good = np.where(~bad[:, x])[0]
            if len(good):
                a[:good[0], x] = a[good[0], x]
                a[good[-1] + 1:, x] = a[good[-1], x]
        print("已补黑角 %d 像素(%.2f%%)" % (bad.sum(), 100.0 * bad.sum() / bad.size))
    return Image.fromarray(a)


def make_layers(src, n):
    inner = int(round(n * SAFE))
    off = (n - inner) // 2
    art = src.resize((inner, inner), Image.LANCZOS)

    # 背景：满幅（裁掉两边）+ 模糊，动画/异常形状时露出来也不突兀
    bg = ImageOps_fit(src, n).filter(ImageFilter.GaussianBlur(radius=max(1.5, n / 26.0)))

    # 前景：72dp 居中，四周用边缘像素外推填满出血区
    canvas = np.zeros((n, n, 3), np.uint8)
    a = np.asarray(art)
    ys = np.clip(np.arange(n) - off, 0, inner - 1)
    canvas[:] = a[ys][:, ys]
    canvas[off:off + inner, off:off + inner] = a
    fg = Image.fromarray(canvas)
    # 出血区模糊一下，免得出现拉伸条纹（可见区里是原图，不受影响）
    blur = fg.filter(ImageFilter.GaussianBlur(radius=max(1.5, n / 40.0)))
    m = np.ones((n, n), np.uint8) * 255
    m[off:off + inner, off:off + inner] = 0
    mask = Image.fromarray(m).filter(ImageFilter.GaussianBlur(radius=max(1.5, n / 60.0)))
    fg.paste(blur, (0, 0), mask)
    # 单色层（Android 13+ 主题图标）：按"亮且不饱和"抠出鲸鱼剪影，系统会自己着色。
    # 眼睛是暗的，抠出来正好是个洞，看着更像剪影。
    rgb = np.asarray(src.resize((inner, inner), Image.LANCZOS)).astype(np.float32) / 255.0
    mx = rgb.max(axis=2)
    mn = rgb.min(axis=2)
    sat = np.where(mx > 0, (mx - mn) / np.maximum(mx, 1e-6), 0.0)
    sel = (mx > 0.90) & (sat < 0.35)
    alpha = np.zeros((n, n), np.uint8)
    alpha[off:off + inner, off:off + inner] = (sel * 255).astype(np.uint8)
    white = np.zeros((n, n, 4), np.uint8)
    white[..., :3] = 255
    white[..., 3] = alpha
    mono = Image.fromarray(white, "RGBA")
    return bg, fg, mono


def ImageOps_fit(im, n):
    """等比铺满 n×n 再居中裁切。"""
    w, h = im.size
    s = max(n / w, n / h)
    im2 = im.resize((max(n, int(round(w * s))), max(n, int(round(h * s)))), Image.LANCZOS)
    x = (im2.width - n) // 2
    y = (im2.height - n) // 2
    return im2.crop((x, y, x + n, y + n))


def main():
    if not os.path.isfile(SRC):
        raise SystemExit("找不到 %s（把设计稿放到这里）" % SRC)
    src = load()
    for name, n in DENSITIES:
        d = os.path.join(RES, "mipmap-" + name)
        os.makedirs(d, exist_ok=True)
        bg, fg, mono = make_layers(src, n)
        bg.save(os.path.join(d, "ic_launcher_bg.png"), optimize=True)
        fg.save(os.path.join(d, "ic_launcher_fg.png"), optimize=True)
        mono.save(os.path.join(d, "ic_launcher_mono.png"), optimize=True)
        print("mipmap-%-8s %3dpx  bg+fg+mono" % (name, n))

    # 预览：按启动器的看法（裁中间 72/108 + 圆形蒙版）出一张
    n = 512
    bg, fg, mono = make_layers(src, n)
    out = fg.copy()
    inner = int(round(n * SAFE))
    off = (n - inner) // 2
    out = out.crop((off, off, off + inner, off + inner)).resize((n, n), Image.LANCZOS)
    yy, xx = np.mgrid[0:n, 0:n]
    r = np.sqrt((yy - n / 2 + 0.5) ** 2 + (xx - n / 2 + 0.5) ** 2)
    alpha = np.clip((n / 2.0 - r) * 3.0, 0, 1)[..., None]
    base = np.asarray(bg.resize((n, n), Image.LANCZOS)).astype(np.float32)
    top = np.asarray(out).astype(np.float32)
    comp = base * (1 - alpha) + top * alpha
    Image.fromarray(comp.astype(np.uint8)).save(os.path.join(ROOT, "design", "icon_preview.png"))
    print("预览: design/icon_preview.png（已按圆形蒙版裁好，就是手机上看到的样子）")


if __name__ == "__main__":
    main()

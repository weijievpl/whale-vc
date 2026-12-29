#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""图标矢量预览器：把 res/drawable/*.xml 的 <vector> 渲染成 PNG 看一眼。

用法:
    python3 tools/icon_preview.py android/app/src/main/res/drawable/ic_launcher_foreground.xml 256

为什么自己写：本机没有 PIL / cairo / rsvg，而改图标最怕"装到手机上才发现画歪了"。
只支持本项目图标用到的命令（M/L/H/V/C/Q/A/Z）和纯色填充（不支持 stroke/渐变），
够用即可。实现是 numpy 扫描线填充（nonzero 绕数）+ 自己拼 PNG（zlib）。
"""
import re
import sys
import zlib
import struct
import numpy as np

TOK = re.compile(r"[MLHVCQAZmlhvcqa z]|-?\d*\.?\d+(?:e-?\d+)?")


def parse(d):
    toks = [t for t in TOK.findall(d) if t.strip()]
    i = 0
    cmd = None
    subs = []
    cur = None
    while i < len(toks):
        t = toks[i]
        if t.isalpha():
            cmd = t
            i += 1
            if cmd in "Zz":
                if cur is not None and len(cur) > 2:
                    subs.append(cur)
                cur = None
                continue
        n = lambda: float(toks[i])
        if cmd in "Mm":
            x, y = float(toks[i]), float(toks[i + 1]); i += 2
            if cur is not None and len(cur) > 2:
                subs.append(cur)
            cur = [(x, y)]
            cmd = "L" if cmd == "m" else "l" if cmd == "l" else "L"
        elif cmd in "Ll":
            x, y = float(toks[i]), float(toks[i + 1]); i += 2
            cur.append((x, y))
        elif cmd in "Hh":
            x = float(toks[i]); i += 1
            cur.append((x, cur[-1][1]))
        elif cmd in "Vv":
            y = float(toks[i]); i += 1
            cur.append((cur[-1][0], y))
        elif cmd in "Cc":
            x1, y1, x2, y2, x, y = [float(toks[i + k]) for k in range(6)]; i += 6
            p0 = np.array(cur[-1]); p1 = np.array([x1, y1]); p2 = np.array([x2, y2]); p3 = np.array([x, y])
            for s in np.linspace(0, 1, 21)[1:]:
                b = ((1 - s) ** 3 * p0 + 3 * (1 - s) ** 2 * s * p1
                     + 3 * (1 - s) * s ** 2 * p2 + s ** 3 * p3)
                cur.append((b[0], b[1]))
        elif cmd in "Qq":
            x1, y1, x, y = [float(toks[i + k]) for k in range(4)]; i += 4
            p0 = np.array(cur[-1]); p1 = np.array([x1, y1]); p2 = np.array([x, y])
            for s in np.linspace(0, 1, 21)[1:]:
                b = (1 - s) ** 2 * p0 + 2 * (1 - s) * s * p1 + s ** 2 * p2
                cur.append((b[0], b[1]))
        elif cmd in "Aa":
            rx, ry, rot, laf, sf, x, y = [float(toks[i + k]) for k in range(7)]; i += 7
            p0 = np.array(cur[-1], float); p1 = np.array([x, y], float)
            c = (p0 + p1) / 2.0
            a0 = np.arctan2(p0[1] - c[1], p0[0] - c[0])
            d = -np.pi if int(sf) == 0 else np.pi
            for s in np.linspace(0, 1, 25)[1:]:
                a = a0 + d * s
                cur.append((c[0] + rx * np.cos(a), c[1] + ry * np.sin(a)))
        else:
            i += 1
    if cur is not None and len(cur) > 2:
        subs.append(cur)
    return subs


def fill(polys, W, H, scale=1.0):
    """扫描线填充（nonzero），返回 float32 覆盖率图 [H,W]。"""
    out = np.zeros((H, W), np.float32)
    for poly in polys:
        p = np.array(poly, np.float64) * scale
        y0 = max(0, int(np.floor(p[:, 1].min())))
        y1 = min(H, int(np.ceil(p[:, 1].max())) + 1)
        for y in range(y0, y1):
            yc = y + 0.5
            xs = []
            n = len(p)
            for k in range(n):
                ax, ay = p[k]
                bx, by = p[(k + 1) % n]
                if (ay <= yc < by) or (by <= yc < ay):
                    xs.append(ax + (yc - ay) * (bx - ax) / (by - ay))
            xs.sort()
            for k in range(0, len(xs) - 1, 2):
                a = max(0, int(np.ceil(xs[k])))
                b = min(W, int(np.floor(xs[k + 1])))
                if b > a:
                    out[y, a:b] += 1.0
    return np.clip(out, 0, 1)


def png(path, rgb):
    h, w, _ = rgb.shape
    raw = b"".join(b"\x00" + rgb[y].tobytes() for y in range(h))
    def chunk(t, d):
        c = struct.pack(">I", len(d)) + t + d
        return c + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
    hdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", hdr)
                + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b""))


def hexc(s):
    s = s.lstrip("#")
    return np.array([int(s[i:i + 2], 16) for i in (0, 2, 4)], np.float32) / 255.0


def render(bg_svg, fg_svg, size=192, ss=4, vp=108.0, out="/tmp/icon_preview.png"):
    W = size * ss
    # 底色和 ic_launcher_background.xml 一样
    img = np.ones((W, W, 3), np.float32) * hexc("#1059E8")
    sc = W / float(vp)
    # 前景按顺序叠
    for fillhex, d in fg_svg:
        polys = parse(d)
        a = fill(polys, W, W, sc)[..., None]
        img = img * (1 - a) + hexc(fillhex) * a
    # 降采样
    img = img.reshape(size, ss, size, ss, 3).mean(axis=(1, 3))
    png(out, (img * 255).astype(np.uint8))
    print("wrote %s %s" % (out, img.shape))


def main():
    import xml.etree.ElementTree as ET
    NS = "{http://schemas.android.com/apk/res/android}"
    fg = []
    root = ET.parse(sys.argv[1]).getroot()
    vp = float(root.get(NS + "viewportWidth") or 108)
    for p in root.iter():
        if p.tag.endswith("path") and p.get(NS + "fillColor", "").startswith("#"):
            fg.append((p.get(NS + "fillColor"), p.get(NS + "pathData")))
    out = sys.argv[3] if len(sys.argv) > 3 else "/tmp/icon_preview.png"
    render("", fg, int(sys.argv[2]) if len(sys.argv) > 2 else 192, vp=vp, out=out)


if __name__ == "__main__":
    main()

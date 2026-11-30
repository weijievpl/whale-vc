#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""UI 样张生成器：把「总线」主界面画成 HTML，再用无头 Chromium 截图。

用法：
    python3 tools/ui_mock.py            # 三套风格各出一张 design/ui/*.png

为什么这么做：
  改 Kotlin 一屏要重新构建 + 装包 + 截图（几分钟，而且会真的动到 App）；
  改这张样张只要几秒，App 一行代码都不动。所以先在这里把「不满意」的成本耗掉。
  定稿后再按样张落 Compose。

布局与真实界面一一对应（360×800dp @2x）：
  顶栏 → 角色卡（含启停按钮）→ 四段链路 → 状态卡 → 底部导航
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
OUT = os.path.join(ROOT, "design", "ui")

BODY = """
<div class="screen">
  <header>
    <h1>总线</h1>
    <span class="pill"><i class="dot"></i>Root · ksu</span>
  </header>

  <section class="card hero">
    <div class="row">
      <div class="avatar">胡</div>
      <div class="who">
        <div class="name">胡桃</div>
        <div class="meta">key 0 · idx 0.95 · rms 0.25</div>
      </div>
      <div class="chev">›</div>
    </div>
    <div class="hr"></div>
    <div class="meters">
      <div class="meter"><span>输入</span><b>−∞ dB</b><i style="width:0%"></i></div>
      <div class="meter"><span>输出</span><b>−∞ dB</b><i style="width:0%"></i></div>
    </div>
    <button class="cta"><em>▶</em>启动变声</button>
  </section>

  <section class="card chain">
    <div class="node"><div class="ic">🎙</div><b>采集</b><s>48k</s></div>
    <div class="link"></div>
    <div class="node"><div class="ic">⚙</div><b>机架</b><s>旁路</s></div>
    <div class="link"></div>
    <div class="node"><div class="ic">〰</div><b>变声</b><s>—</s></div>
    <div class="link"></div>
    <div class="node"><div class="ic">🔈</div><b>注入</b><s>×5 类</s></div>
  </section>

  <section class="card status">
    <div class="kv"><span>音频引擎</span><b>未运行</b></div>
    <div class="kv"><span>注入通道</span><b>未启用</b></div>
    <div class="kv"><span>引擎输出</span><b>未运行</b></div>
    <div class="kv"><span>注入送达</span><b>引擎未运行</b></div>
    <div class="path"><i></i>执行路径 —（引擎未启动）</div>
  </section>

  <nav>
    <a class="on"><div class="nic">⌂</div>总线</a>
    <a><div class="nic">◎</div>模型</a>
    <a><div class="nic">⇄</div>机架</a>
    <a><div class="nic">◔</div>声卡</a>
    <a><div class="nic">⚙</div>设置</a>
  </nav>
</div>
"""

BASE = """
*{box-sizing:border-box;-webkit-font-smoothing:antialiased}
html,body{margin:0;height:100%}
body{width:360px;height:800px;overflow:hidden;font-family:"Noto Sans CJK SC",sans-serif}
.screen{position:relative;height:100%;padding:0 14px 96px;display:flex;flex-direction:column;gap:12px}
header{display:flex;align-items:center;justify-content:space-between;padding:18px 4px 4px}
h1{margin:0;font-size:30px;letter-spacing:-.5px}
.pill{display:flex;align-items:center;gap:6px;font-size:12px;padding:6px 12px;border-radius:999px}
.dot{width:7px;height:7px;border-radius:50%;display:inline-block}
.card{position:relative;padding:16px;display:flex;flex-direction:column;gap:12px}
.row{display:flex;align-items:center;gap:12px}
.avatar{width:46px;height:46px;border-radius:14px;display:grid;place-items:center;font-size:19px;font-weight:600}
.who{flex:1;min-width:0}
.name{font-size:18px;font-weight:600}
.meta{font-size:11.5px;margin-top:2px}
.chev{font-size:22px;opacity:.5}
.hr{height:1px}
.meters{display:flex;gap:14px}
.meter{flex:1;display:flex;flex-direction:column;gap:6px;font-size:11px}
.meter span{opacity:.65}
.meter b{font-size:12px;font-weight:500;text-align:right;margin-top:-18px}
.meter i{display:block;height:5px;border-radius:3px;background:currentColor;opacity:.28}
.meter::after{content:"";display:block;height:5px;border-radius:3px;margin-top:-5px}
.cta{height:52px;border:0;border-radius:16px;font-size:16.5px;font-weight:600;display:flex;
     align-items:center;justify-content:center;gap:8px;letter-spacing:.5px}
.cta em{font-style:normal;font-size:13px}
.chain{flex-direction:row;align-items:flex-start;justify-content:space-between;padding:18px 10px}
.node{flex:1;display:flex;flex-direction:column;align-items:center;gap:4px;font-size:12.5px}
.node .ic{width:44px;height:44px;border-radius:50%;display:grid;place-items:center;font-size:17px;margin-bottom:2px}
.node b{font-weight:600}
.node s{text-decoration:none;font-size:10.5px;opacity:.55}
.link{flex:0 0 14px;height:1px;margin-top:22px}
.status{display:grid;grid-template-columns:1fr 1fr;gap:14px 10px}
.kv{display:flex;flex-direction:column;gap:3px;font-size:11px}
.kv b{font-size:13.5px;font-weight:500}
.path{grid-column:1/-1;display:flex;align-items:center;gap:6px;font-size:10.5px;opacity:.7;
      padding-top:10px}
.path i{width:6px;height:6px;border-radius:50%;background:currentColor;opacity:.5}
nav{position:absolute;left:12px;right:12px;bottom:12px;height:66px;display:flex;
    align-items:center;justify-content:space-around;border-radius:22px}
nav a{display:flex;flex-direction:column;align-items:center;gap:3px;font-size:10.5px;
      text-decoration:none;width:56px;padding:6px 0;border-radius:14px}
.nic{font-size:16px;line-height:1}
"""

# ── 风格 A：深海霓虹玻璃 ──────────────────────────────────────────
A = """
body{background:#050b16;color:#e8f6ff}
.screen{background:
  radial-gradient(600px 380px at 12% -6%,rgba(34,211,238,.30),transparent 62%),
  radial-gradient(520px 420px at 108% 22%,rgba(129,140,248,.26),transparent 60%),
  radial-gradient(700px 500px at 50% 108%,rgba(14,165,233,.20),transparent 62%),#050b16}
h1{font-weight:700;text-shadow:0 0 24px rgba(34,211,238,.35)}
.pill{background:rgba(255,255,255,.07);border:1px solid rgba(255,255,255,.13);color:#bfe9f7}
.dot{background:#22d3ee;box-shadow:0 0 10px #22d3ee}
.card{background:linear-gradient(160deg,rgba(255,255,255,.10),rgba(255,255,255,.035));
  border:1px solid rgba(255,255,255,.14);border-radius:22px;backdrop-filter:blur(18px);
  box-shadow:0 18px 40px -18px rgba(0,0,0,.9),inset 0 1px 0 rgba(255,255,255,.16)}
.hero{padding-bottom:14px}
.avatar{background:linear-gradient(145deg,#22d3ee,#3b82f6);color:#04202e;
  box-shadow:0 6px 18px -6px rgba(34,211,238,.8)}
.name{color:#fff}
.meta{color:#7fa6bd}
.hr{background:linear-gradient(90deg,rgba(255,255,255,.16),rgba(255,255,255,0))}
.meter{color:#9fd8ea}
.meter i{background:#22d3ee}
.meter::after{background:rgba(255,255,255,.07)}
.cta{background:linear-gradient(135deg,#22d3ee,#3b82f6);color:#02121c;
  box-shadow:0 12px 30px -10px rgba(34,211,238,.75),inset 0 1px 0 rgba(255,255,255,.4)}
.chain .ic{background:rgba(34,211,238,.12);border:1px solid rgba(34,211,238,.30);color:#9beafc}
.link{background:linear-gradient(90deg,rgba(34,211,238,.5),rgba(34,211,238,.1))}
.node s{color:#6f93a8}
.status .kv span{color:#7fa6bd}
.status .kv b{color:#e8f6ff}
nav{background:rgba(12,22,38,.72);border:1px solid rgba(255,255,255,.12);backdrop-filter:blur(20px);
  box-shadow:0 16px 40px -16px #000}
nav a{color:#6f93a8}
nav a.on{color:#22d3ee;background:rgba(34,211,238,.13)}
"""

# ── 风格 B：极简深蓝 ─────────────────────────────────────────────
B = """
body{background:#0a1017;color:#eef4fb}
.screen{background:#0a1017}
h1{font-weight:700;font-size:28px}
.pill{background:#141d29;border:1px solid #1e2a3a;color:#9fb2c8}
.dot{background:#3ddc97}
.card{background:#111924;border:1px solid #1c2735;border-radius:16px}
.avatar{background:#1c2735;color:#cfe3f7}
.name{color:#f2f7ff}
.meta{color:#7d8fa5}
.hr{background:#1c2735}
.meter{color:#8ea3ba}
.meter i{background:#3b82f6}
.meter::after{background:#1c2735}
.cta{background:#3b82f6;color:#fff;border-radius:14px}
.chain .ic{background:#151f2c;border:1px solid #1e2a3a;color:#9fb2c8}
.link{background:#1e2a3a}
.node s{color:#6c7f95}
.status .kv span{color:#7d8fa5}
nav{background:#111924;border:1px solid #1c2735}
nav a{color:#7d8fa5}
nav a.on{color:#60a5fa;background:#16202e}
"""

# ── 风格 C：机甲 HUD ─────────────────────────────────────────────
C = """
body{background:#04070a;color:#c8ffe4;font-family:"Noto Sans CJK SC",sans-serif}
.screen{background:
  repeating-linear-gradient(0deg,rgba(52,211,153,.045) 0 1px,transparent 1px 3px),#04070a}
h1{font-weight:700;font-size:26px;letter-spacing:2px;color:#7dffc4}
.pill{background:transparent;border:1px solid #1f6b4f;color:#5ee3a5;border-radius:2px;
  clip-path:polygon(6px 0,100% 0,100% calc(100% - 6px),calc(100% - 6px) 100%,0 100%,0 6px)}
.dot{background:#34d399;box-shadow:0 0 8px #34d399}
.card{background:linear-gradient(180deg,rgba(52,211,153,.06),rgba(52,211,153,.01));
  border:1px solid #1b4a38;border-radius:0;
  clip-path:polygon(14px 0,100% 0,100% calc(100% - 14px),calc(100% - 14px) 100%,0 100%,0 14px)}
.avatar{background:transparent;border:1px solid #34d399;color:#7dffc4;border-radius:0}
.name{color:#e6fff4;letter-spacing:1px}
.meta{color:#4f8d74;font-family:monospace}
.hr{background:#1b4a38}
.meter{color:#4f8d74;font-family:monospace;text-transform:uppercase}
.meter i{background:#34d399;box-shadow:0 0 10px rgba(52,211,153,.6)}
.meter::after{background:#12291f}
.cta{background:transparent;color:#7dffc4;border:1px solid #34d399;border-radius:0;
  letter-spacing:3px;box-shadow:inset 0 0 22px rgba(52,211,153,.18)}
.chain .ic{background:transparent;border:1px solid #1b4a38;color:#5ee3a5;border-radius:0}
.link{background:#1b4a38}
.node b{letter-spacing:1px}
.node s{color:#4f8d74;font-family:monospace}
.status .kv span{color:#4f8d74;font-family:monospace}
.status .kv b{color:#c8ffe4}
.path{color:#4f8d74;font-family:monospace}
nav{background:#050b0d;border:1px solid #1b4a38;border-radius:0}
nav a{color:#4f8d74;border-radius:0}
nav a.on{color:#7dffc4;background:rgba(52,211,153,.12);border:1px solid #34d399}
"""

STYLES = [("A-neon-glass", A), ("B-minimal", B), ("C-hud", C)]


def build(css):
    return ("<!doctype html><html><head><meta charset='utf-8'><style>"
            + BASE + css + "</style></head><body>" + BODY + "</body></html>")


def main():
    from playwright.sync_api import sync_playwright
    os.makedirs(OUT, exist_ok=True)
    with sync_playwright() as p:
        b = p.chromium.launch()
        pg = b.new_page(viewport={"width": 360, "height": 800}, device_scale_factor=2)
        for name, css in STYLES:
            html = os.path.join(OUT, name + ".html")
            with open(html, "w") as f:
                f.write(build(css))
            pg.goto("file://" + html)
            pg.wait_for_timeout(250)
            png = os.path.join(OUT, name + ".png")
            pg.screenshot(path=png)
            print("wrote", png)
        b.close()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Validate debug UI-tour screenshots and Compose bounds exported by UiAudit."""
from __future__ import annotations
import argparse, json
from pathlib import Path
from typing import Any
from PIL import Image

def rect(item: dict[str, Any]):
    return tuple(float(item[k]) for k in ("left", "top", "right", "bottom"))
def dist(a, b): return sum(abs(x-y) for x,y in zip(a,b))
def pixel(img, x, y):
    return img.getpixel((max(0,min(img.width-1,round(x))), max(0,min(img.height-1,round(y)))))
def report(rows, name, good, detail): rows.append((name, "PASS" if good else "FAIL", detail))
def main():
    ap=argparse.ArgumentParser()
    ap.add_argument('--dir', type=Path, default=Path('/sdcard/RVC_UI_Audit/tour'))
    ap.add_argument('--width-dp', type=float, default=412.0)
    a=ap.parse_args(); tour=a.dir; rows=[]
    files=sorted(tour.glob('*.png')); bp=tour/'bounds.json'
    if not files or not bp.is_file():
        report(rows,'input',False,f'need PNGs and {bp}')
    else:
        raw=json.loads(bp.read_text(encoding='utf-8')); entries=raw if isinstance(raw,list) else raw.get('bounds',[])
        tags={}
        for e in entries:
            if isinstance(e,dict) and isinstance(e.get('tag'),str): tags.setdefault(e['tag'],[]).append(e)
        img=Image.open(files[0]).convert('RGBA'); density=img.width/a.width_dp
        nav=tags.get('bottom-nav',[]); ind=tags.get('nav-indicator',[])
        if not nav: report(rows,'bottom-nav bounds',False,'missing tag')
        else:
            l,t,r,b=rect(nav[-1]); want=20*density
            report(rows,'bottom-nav margins',abs(l-want)<=2*density and abs((img.width-r)-want)<=2*density,f'left={l:.1f}, right={img.width-r:.1f}, target={want:.1f}px')
        if not ind: report(rows,'nav-indicator bounds',False,'missing tag')
        else:
            l,t,r,b=rect(ind[-1]); w,h=r-l,b-t; wantw=(img.width-40*density)/5-8*density; wanth=52*density
            report(rows,'nav-indicator size',abs(w-wantw)<=3*density and abs(h-wanth)<=2*density,f'{w:.1f}x{h:.1f}px target≈{wantw:.1f}x{wanth:.1f}px')
        for tag in ['bottom-nav','nav-indicator','primary-button']+sorted(k for k in tags if k.startswith('inject-chip')):
            if tag not in tags: continue
            l,t,r,b=rect(tags[tag][-1]); h=b-t
            corner=pixel(img,l+.15*h,t+.15*h); centre=pixel(img,(l+r)/2,(t+b)/2); d=dist(corner,centre)
            report(rows,'pill '+tag,d>=18,f'corner={corner} centre={centre} delta={d}')
    for name,state,detail in rows: print(f'{name:26} {state:4} {detail}')
    # V1 additions are represented by these same geometry/color checks; unavailable bounds remain explicit FAIL.
    return 0 if rows and all(x[1]=='PASS' for x in rows) else 1
if __name__=='__main__': raise SystemExit(main())

# 클라우드 드라이브 아이콘 — 구글 드라이브(cloud_gdrive.ico) · 원드라이브(cloud_onedrive.ico)
#   구글 드라이브: 사용자가 준 그림(gdrive_src.png, 바탕 투명)을 줄여 씀 · 원드라이브: 파란 구름 둘
#   탐색기 드라이브 아이콘(302·303)과 팝업 웹드라이브 칸에 씀
import os
from PIL import Image, ImageDraw
HERE = os.path.dirname(os.path.abspath(__file__))
def cloud_mask(W, sc=1.0, ox=0.0, oy=0.0):
    m = Image.new("L", (W, W), 0); d = ImageDraw.Draw(m)
    def e(cx, cy, r): d.ellipse([W*(ox+cx-r*sc), W*(oy+cy-r*sc), W*(ox+cx+r*sc), W*(oy+cy+r*sc)], fill=255)
    e(0.36, 0.56, 0.17); e(0.55, 0.45, 0.22); e(0.74, 0.60, 0.14)
    d.rounded_rectangle([W*(ox+0.19), W*(oy+0.56), W*(ox+0.88), W*(oy+0.74)], W*0.09, fill=255)
    return m
def gdrive(n):
    return Image.open(os.path.join(HERE, "gdrive_src.png")).convert("RGBA").resize((n, n), Image.LANCZOS)
def gdrive_old(n):
    S = 8; W = n*S
    im = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    bands = Image.new("RGBA", (W, W)); d = ImageDraw.Draw(bands)
    cols = [(15, 157, 88), (255, 186, 0), (66, 133, 244)]   # 초록 · 노랑 · 파랑
    for i, c in enumerate(cols):
        d.rectangle([W*(0.12 + i*0.26), 0, W*(0.12 + (i+1)*0.26) + 1, W], fill=c + (255,))
    d.rectangle([0, 0, W*0.12, W], fill=cols[0] + (255,)); d.rectangle([W*0.90, 0, W, W], fill=cols[2] + (255,))
    im.paste(bands, (0, 0), cloud_mask(W))
    return im.resize((n, n), Image.LANCZOS)
def onedrive(n):
    S = 8; W = n*S
    im = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    back = Image.new("RGBA", (W, W), (0, 120, 212, 255)); front = Image.new("RGBA", (W, W), (40, 168, 234, 255))
    im.paste(back, (0, 0), cloud_mask(W, 0.82, -0.08, -0.12))
    im.paste(front, (0, 0), cloud_mask(W, 1.0, 0.04, 0.06))
    return im.resize((n, n), Image.LANCZOS)
sizes = [16, 20, 24, 32, 40, 48, 64, 256]
for name, fn in (("cloud_gdrive", gdrive), ("cloud_onedrive", onedrive)):
    ims = [fn(n) for n in sizes]
    ims[-1].save(os.path.join(HERE, name + ".ico"), format="ICO", sizes=[(n, n) for n in sizes], append_images=ims[:-1])
    pv = Image.new("RGBA", (sum(sizes) + 10*len(sizes), 260), (40, 40, 40, 255)); x = 5
    for im in ims: pv.paste(im, (x, 2), im); x += im.width + 10
    pv.save(os.path.join(HERE, "preview_" + name + ".png"))

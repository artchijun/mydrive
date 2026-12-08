# 휴대폰 드라이브 아이콘 phone_drive.ico (16·20·24·32·40·48·64·256) — 탐색기에서 휴대폰 웹드라이브(P: 등)에 씀
#   어두운 테두리의 둥근 휴대폰, 파란 화면, 위쪽 카메라 점·아래쪽 막대
import os
from PIL import Image, ImageDraw
HERE = os.path.dirname(os.path.abspath(__file__))
def draw(n):
    S = 8; W = n * S
    im = Image.new("RGBA", (W, W), (0, 0, 0, 0)); d = ImageDraw.Draw(im)
    small = n <= 24
    bw = 0.56 if small else 0.52          # 몸체 너비 (작은 크기는 조금 넓게)
    x0, x1 = W * (0.5 - bw / 2), W * (0.5 + bw / 2); y0, y1 = W * 0.06, W * 0.94
    r = W * (0.11 if small else 0.10)
    d.rounded_rectangle([x0, y0, x1, y1], r, fill=(43, 52, 66, 255), outline=(20, 26, 36, 255), width=max(S, int(W * 0.018)))
    m = W * (0.055 if small else 0.045)   # 화면 여백
    sx0, sx1, sy0, sy1 = x0 + m, x1 - m, y0 + m * (1.9 if not small else 1.4), y1 - m * (1.9 if not small else 1.4)
    scr = Image.new("RGBA", (W, W), (0, 0, 0, 0)); g = ImageDraw.Draw(scr)
    for yy in range(int(sy0), int(sy1) + 1):   # 위는 밝은 파랑, 아래는 짙은 파랑
        t = (yy - sy0) / max(1, sy1 - sy0)
        c = tuple(int(a + (b - a) * t) for a, b in zip((96, 165, 250), (37, 99, 235))) + (255,)
        g.line([(sx0, yy), (sx1, yy)], fill=c)
    mask = Image.new("L", (W, W), 0); ImageDraw.Draw(mask).rounded_rectangle([sx0, sy0, sx1, sy1], r * 0.55, fill=255)
    im.paste(scr, (0, 0), mask)
    if not small:
        cr = W * 0.022; d.ellipse([W / 2 - cr, y0 + m * 0.95 - cr, W / 2 + cr, y0 + m * 0.95 + cr], fill=(150, 160, 175, 255))
        d.rounded_rectangle([W * 0.42, y1 - m * 1.15, W * 0.58, y1 - m * 0.75], W * 0.01, fill=(150, 160, 175, 255))
    return im.resize((n, n), Image.LANCZOS)
sizes = [16, 20, 24, 32, 40, 48, 64, 256]
ims = [draw(n) for n in sizes]
ims[-1].save(os.path.join(HERE, "phone_drive.ico"), format="ICO", sizes=[(n, n) for n in sizes], append_images=ims[:-1])
big = Image.new("RGBA", (sum(sizes[:-1]) + 256 + 10 * len(sizes), 260), (240, 240, 240, 255)); x = 5
for im in ims: big.paste(im, (x, 2), im); x += im.width + 10
big.save(os.path.join(HERE, "preview_phone_drive.png"))

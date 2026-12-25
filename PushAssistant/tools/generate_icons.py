from PIL import Image, ImageDraw
import numpy as np
from pathlib import Path

src_path = Path(r"C:\Users\Jrafina\Downloads\薄荷绿聊天铃铛图标.png")
src = Image.open(src_path).convert("RGBA")
rgb = np.asarray(src.convert("RGB")).astype(float)
bright = rgb.mean(axis=2)
ys = np.where((bright > 40).mean(axis=1) > 0.5)[0]
xs = np.where((bright > 40).mean(axis=0) > 0.5)[0]
bw = int(xs.max() - xs.min() + 1)
bh = int(ys.max() - ys.min() + 1)

side = max(bw, bh)
cx = (int(xs.min()) + int(xs.max())) // 2
cy = (int(ys.min()) + int(ys.max())) // 2
left = max(0, cx - side // 2)
top = max(0, cy - side // 2)
canvas = Image.new("RGBA", (side, side), (0, 0, 0, 0))
part = src.crop((left, top, min(src.width, left + side), min(src.height, top + side)))
canvas.alpha_composite(part, (0, 0))

S = side * 4
m = Image.new("L", (S, S), 0)
ImageDraw.Draw(m).rounded_rectangle((0, 0, S - 1, S - 1), radius=int(S * 0.215), fill=255)
alpha = m.resize((side, side), Image.Resampling.LANCZOS)
r, g, b, _ = canvas.split()
master = Image.merge("RGBA", (r, g, b, alpha))
assert master.width == master.height

def bubble_ratio(arr):
    a = arr.astype(float)
    mask = (a[:, :, 1] < 90) & (a[:, :, 1] > 15) & (a[:, :, 1] > a[:, :, 0] * 1.3)
    yy = np.where(mask.mean(axis=1) > 0.05)[0]
    xx = np.where(mask.mean(axis=0) > 0.05)[0]
    return (xx.max() - xx.min()) / float(yy.max() - yy.min())

rb = bubble_ratio(np.asarray(canvas.convert("RGB")))
ra = bubble_ratio(np.asarray(master.convert("RGB")))
print("squircle_bw_bh=", bw, bh, "square_side=", side, "ratio_before=", round(rb, 5), "ratio_after=", round(ra, 5), "diff_pct=", round(abs(ra-rb)/rb*100, 4))
assert abs(ra - rb) / rb < 0.005

res = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"
nodpi = res / "drawable-nodpi"
nodpi.mkdir(parents=True, exist_ok=True)
for folder, size in {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}.items():
    d = res / ("mipmap-" + folder)
    d.mkdir(parents=True, exist_ok=True)
    out_rgba = master.resize((size, size), Image.Resampling.LANCZOS)
    q_rgba = out_rgba.quantize(colors=160, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.FLOYDSTEINBERG).convert("RGBA")
    q_rgba.putalpha(out_rgba.getchannel("A"))
    q_rgba.save(d / "ic_launcher.png", optimize=True)

art_r = master.resize((256, 256), Image.Resampling.LANCZOS)
art_q = art_r.quantize(colors=192, method=Image.Quantize.FASTOCTREE).convert("RGBA")
art_q.putalpha(art_r.getchannel("A"))
art_q.save(nodpi / "ic_launcher_art.png", optimize=True)

for p2 in [res / "mipmap-anydpi" / "ic_launcher.xml", nodpi / "ic_launcher_fg.png", res / "drawable" / "ic_launcher_foreground.xml"]:
    if p2.exists():
        p2.unlink()
if (res / "mipmap-anydpi").exists() and not any((res / "mipmap-anydpi").iterdir()):
    (res / "mipmap-anydpi").rmdir()

prev_bg = Image.new("RGBA", (256, 256), (210, 214, 222, 255))
prev_icon = Image.open(res / "mipmap-xxxhdpi" / "ic_launcher.png").convert("RGBA")
prev_bg.alpha_composite(prev_icon, (32, 32))
prev_bg.save(Path(__file__).resolve().parent.parent / "build-output" / "icon-preview-v1.2.0.png")
print("OK legacy mipmap icons written; adaptive override absent")

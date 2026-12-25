from PIL import Image, ImageDraw
from pathlib import Path

root = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "res"
out_dir = root / "drawable-nodpi"
out_dir.mkdir(parents=True, exist_ok=True)
src = Image.open(r"C:\Users\Jrafina\Downloads\薄荷奶油铃声聊天图标.png").convert("RGBA")

# Measured non-black rounded square bounds of the source artwork: (98,95)-(1156,1157).
left, top, right, bottom = 96, 95, 1158, 1157
crop = src.crop((left, top, right, bottom))
w, h = crop.size

def rounded_mask(size, radius_ratio=0.215, supersample=4):
    S = size * supersample
    m = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(m)
    r = int(S * radius_ratio)
    d.rounded_rectangle((0, 0, S - 1, S - 1), radius=r, fill=255)
    return m.resize((size, size), Image.Resampling.LANCZOS)

# Standalone rounded artwork (transparent outside original rounded corners; black corners removed).
art = Image.new("RGBA", (w, h), (0, 0, 0, 0))
crop_clean = crop.copy()
crop_clean.putalpha(rounded_mask(w, 0.213))
art.alpha_composite(crop_clean)
art256 = art.resize((256, 256), Image.Resampling.LANCZOS).quantize(colors=192, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.FLOYDSTEINBERG)
art256.save(out_dir / "ic_launcher_art.png", optimize=True)

# Adaptive foreground: inner rounded artwork (90% of canvas) over solid mint background color.
fg = Image.new("RGBA", (432, 432), (0, 0, 0, 0))
inner_size = 390
inner = art.resize((inner_size, inner_size), Image.Resampling.LANCZOS)
off = (432 - inner_size) // 2
fg.alpha_composite(inner, (off, off))
fg.quantize(colors=192, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.FLOYDSTEINBERG).save(out_dir / "ic_launcher_fg.png", optimize=True)

# Verification preview of adaptive icon circle mask (for our own visual check).
bg = Image.new("RGBA", (432, 432), (191, 238, 195, 255))
preview = Image.alpha_composite(bg, fg)
cm = Image.new("L", (432, 432), 0)
ImageDraw.Draw(cm).ellipse((0, 0, 431, 431), fill=255)
preview.putalpha(cm)
preview.save(root.parent.parent.parent.parent / "build-preview-icon.png", optimize=True)
print("generated", out_dir / "ic_launcher_fg.png", out_dir / "ic_launcher_art.png")

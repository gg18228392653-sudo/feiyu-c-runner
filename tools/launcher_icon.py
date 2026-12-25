from pathlib import Path
import sys

from PIL import Image, ImageDraw

source = Path(sys.argv[1])
output = Path(sys.argv[2])
with Image.open(source) as original:
    artwork = original.convert("RGBA")
if artwork.width != artwork.height:
    raise SystemExit("Expected square launcher artwork")

black = Image.new("L", artwork.size)
pixels = black.load()
colors = artwork.load()
for y in range(artwork.height):
    for x in range(artwork.width):
        r, g, b, a = colors[x, y]
        if a == 0 or max(r, g, b) < 14:
            pixels[x, y] = 255
for corner in [(0, 0), (artwork.width - 1, 0), (0, artwork.height - 1), (artwork.width - 1, artwork.height - 1)]:
    if black.getpixel(corner) == 255:
        ImageDraw.floodfill(black, corner, 128)
alpha = artwork.getchannel("A")
alpha.paste(0, mask=black.point([255 if i == 128 else 0 for i in range(256)]))
artwork.putalpha(alpha)
canvas = Image.new("RGBA", (432, 432))
artwork = artwork.resize((304, 304), Image.Resampling.LANCZOS)
canvas.alpha_composite(artwork, (64, 50))
output.parent.mkdir(parents=True, exist_ok=True)
canvas.save(output, optimize=True)
with Image.open(output) as icon:
    assert icon.size == (432, 432) and icon.getpixel((0, 0))[3] == 0
    assert icon.getpixel((216, 319))[3] == 255

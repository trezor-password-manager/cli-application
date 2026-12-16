"""Draws the extension's icon (a padlock on the web page's green) and the store's promo tile.

    python3 browser/icons/make-icons.py

Writes browser/extension/icons/icon-{16,32,48,128}.png (128 with the store's margin) and browser/store/promo-440x280.png.
Drawn at 1024 px and scaled down, so the small ones stay sharp. Needs Pillow.
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[2]
GREEN, DARK, WHITE = (26, 127, 90), (17, 84, 60), (255, 255, 255)
BIG = 1024


def icon(size: int = BIG) -> Image.Image:
    s = size / 1024
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # The tile: a rounded square, a darker edge at the bottom.
    d.rounded_rectangle((32 * s, 48 * s, 992 * s, 1000 * s), 200 * s, fill=DARK)
    d.rounded_rectangle((32 * s, 24 * s, 992 * s, 968 * s), 200 * s, fill=GREEN)
    # The shackle: a thick arch.
    d.arc((300 * s, 150 * s, 724 * s, 574 * s), 180, 360, fill=WHITE, width=round(92 * s))
    d.rectangle((300 * s, 362 * s, 392 * s, 470 * s), fill=WHITE)
    d.rectangle((632 * s, 362 * s, 724 * s, 470 * s), fill=WHITE)
    # The body, and its keyhole.
    d.rounded_rectangle((220 * s, 440 * s, 804 * s, 860 * s), 70 * s, fill=WHITE)
    d.ellipse((452 * s, 548 * s, 572 * s, 668 * s), fill=GREEN)
    d.polygon([(482 * s, 640 * s), (542 * s, 640 * s), (566 * s, 768 * s), (458 * s, 768 * s)], fill=GREEN)
    return im


def main() -> None:
    big = icon()
    out = ROOT / "browser/extension/icons"
    out.mkdir(parents=True, exist_ok=True)
    for size in (16, 32, 48):
        big.resize((size, size), Image.LANCZOS).save(out / f"icon-{size}.png", optimize=True)
    # 128: 96 px drawn, 16 px clear around it, as the Chrome Web Store asks.
    store_icon = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
    store_icon.paste(big.resize((96, 96), Image.LANCZOS), (16, 16))
    store_icon.save(out / "icon-128.png", optimize=True)

    # The store's small promo tile: the icon and the name.
    tile = Image.new("RGB", (440, 280), (243, 245, 248))
    tile.paste(big.resize((150, 150), Image.LANCZOS), (34, 65), big.resize((150, 150), Image.LANCZOS))
    d = ImageDraw.Draw(tile)
    bold = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf", 54)
    regular = ImageFont.truetype("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf", 19)
    d.text((210, 88), "tpm2", font=bold, fill=(29, 35, 48))
    d.text((212, 158), "Passwords unlocked", font=regular, fill=(91, 100, 117))
    d.text((212, 184), "by your Trezor", font=regular, fill=(91, 100, 117))
    store = ROOT / "browser/store"
    store.mkdir(parents=True, exist_ok=True)
    tile.save(store / "promo-440x280.png", optimize=True)


if __name__ == "__main__":
    main()

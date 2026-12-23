"""Draws tpm2's icon: a hardware wallet with a password field across it, its dots in the colors of
the list's columns (Look.dark: type, username, URL, note), on the web page's green.

    python3 browser/icons/make-icons.py

Writes the extension's browser/extension/icons/icon-{16,32,48,128}.png (128 with the store's margin),
the store's browser/store/promo-440x280.png, the web page's site/icon.png and site/favicon.png, and,
where the branch has the GUI, its window's icon. Drawn at 1024 px and scaled down; 16 px is drawn on
its own pixels, so it stays sharp. Needs Pillow.
"""
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

ROOT = Path(__file__).resolve().parents[2]
GREEN, DARK = (26, 127, 90), (17, 84, 60)
BODY, SCREEN, BUTTON = (236, 239, 244), (28, 32, 41), (150, 158, 172)
# The list's colors: type, username, URL, note.
DOTS = [(77, 208, 225), (255, 213, 79), (129, 199, 132), (206, 147, 216)]
BIG = 1024


def icon() -> Image.Image:
    im = Image.new("RGBA", (BIG, BIG), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # The tile: a rounded square, a darker edge at the bottom.
    d.rounded_rectangle((32, 48, 992, 1000), 200, fill=DARK)
    d.rounded_rectangle((32, 24, 992, 968), 200, fill=GREEN)
    # The device: its screen, its button.
    d.rounded_rectangle((252, 88, 772, 904), 120, fill=BODY)
    d.rounded_rectangle((320, 156, 704, 660), 56, fill=SCREEN)
    d.ellipse((452, 730, 572, 850), fill=BUTTON)
    # The password field across it.
    d.rounded_rectangle((96, 322, 928, 582), 88, fill=BODY)
    d.rounded_rectangle((128, 354, 896, 550), 60, fill=SCREEN)
    for i, color in enumerate(DOTS):
        x = 242 + i * 180
        d.ellipse((x - 58, 452 - 58, x + 58, 452 + 58), fill=color)
    return im


def icon16() -> Image.Image:
    """The same in 16 x 16 whole pixels (scaled down, the dots would blur into each other)."""
    im = Image.new("RGBA", (16, 16), (0, 0, 0, 0))
    big = Image.new("RGBA", (BIG, BIG), (0, 0, 0, 0))
    ImageDraw.Draw(big).rounded_rectangle((0, 0, 1023, 1023), 210, fill=GREEN)
    im.paste(big.resize((16, 16), Image.LANCZOS))
    d = ImageDraw.Draw(im)
    d.rectangle((4, 1, 11, 14), fill=BODY)
    d.rectangle((5, 2, 10, 4), fill=SCREEN)
    d.rectangle((7, 12, 8, 13), fill=BUTTON)
    d.rectangle((1, 5, 14, 10), fill=SCREEN)
    for i, color in enumerate(DOTS):
        d.rectangle((2 + i * 3, 7, 3 + i * 3, 8), fill=color)
    return im


def main() -> None:
    big = icon()
    out = ROOT / "browser/extension/icons"
    out.mkdir(parents=True, exist_ok=True)
    icon16().save(out / "icon-16.png", optimize=True)
    for size in (32, 48):
        big.resize((size, size), Image.LANCZOS).save(out / f"icon-{size}.png", optimize=True)
    # 128: 96 px drawn, 16 px clear around it, as the Chrome Web Store asks.
    store_icon = Image.new("RGBA", (128, 128), (0, 0, 0, 0))
    store_icon.paste(big.resize((96, 96), Image.LANCZOS), (16, 16))
    store_icon.save(out / "icon-128.png", optimize=True)

    # The web page's: beside its name, and the browser tab's.
    big.resize((256, 256), Image.LANCZOS).save(ROOT / "site/icon.png", optimize=True)
    big.resize((48, 48), Image.LANCZOS).save(ROOT / "site/favicon.png", optimize=True)
    # The GUI's window (on the branch that has it).
    if (ROOT / "gui/src/main").is_dir():
        window = ROOT / "gui/src/main/resources/tpm2/gui"
        window.mkdir(parents=True, exist_ok=True)
        big.resize((256, 256), Image.LANCZOS).save(window / "icon.png", optimize=True)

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

"""Gera o ícone do PainelMac.app (medidor sobre fundo escuro) com Pillow.

Saída: uma pasta .iconset com os tamanhos que o `iconutil` do macOS pede.
Sem Pillow, gera só um PNG 512 e o build segue sem .icns.
"""

import math
import sys
from pathlib import Path


def draw(size: int):
    from PIL import Image, ImageDraw

    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    margin = size * 0.06
    d.rounded_rectangle(
        [margin, margin, size - margin, size - margin],
        radius=size * 0.22,
        fill=(16, 24, 32, 255),
    )
    cx, cy = size / 2, size * 0.58
    radius = size * 0.30
    width = max(2, int(size * 0.07))
    # Arco do medidor (verde -> amarelo -> vermelho), de 150° a 30°.
    segments = [(150, 95, (46, 204, 113)), (95, 55, (241, 196, 15)), (55, 30, (231, 76, 60))]
    for start, end, color in segments:
        d.arc(
            [cx - radius, cy - radius, cx + radius, cy + radius],
            start=180 - start,
            end=180 - end,
            fill=color + (255,),
            width=width,
        )
    # Ponteiro apontando para ~65%.
    angle = math.radians(180 - (150 - 0.65 * 120))
    tip = (cx + radius * 0.82 * math.cos(angle), cy - radius * 0.82 * math.sin(angle))
    d.line([cx, cy, tip[0], tip[1]], fill=(236, 240, 241, 255), width=width)
    hub = size * 0.045
    d.ellipse([cx - hub, cy - hub, cx + hub, cy + hub], fill=(236, 240, 241, 255))
    return img


def main() -> int:
    out = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("AppIcon.iconset")
    out.mkdir(parents=True, exist_ok=True)
    try:
        base = draw(1024)
    except ImportError:
        print("Pillow ausente: ícone não gerado", file=sys.stderr)
        return 1
    for size in (16, 32, 128, 256, 512):
        base.resize((size, size)).save(out / f"icon_{size}x{size}.png")
        base.resize((size * 2, size * 2)).save(out / f"icon_{size}x{size}@2x.png")
    print(f"iconset em {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

#!/usr/bin/env python3
"""Original procedural launcher icon (abstract: charcoal rounded square, crimson diagonal band and
a pale ring) for all Android mipmap densities. Pure Python, no external assets, no game artwork.
usage: make_icon.py <res dir>"""
import math, os, struct, sys, zlib


def write_png(path, w, h, rgba):
    def chunk(tag, data):
        return struct.pack('>I', len(data)) + tag + data + struct.pack('>I', zlib.crc32(tag + data) & 0xFFFFFFFF)
    raw = bytearray()
    row = w * 4
    for y in range(h):
        raw.append(0)
        raw.extend(rgba[y * row:(y + 1) * row])
    png = b'\x89PNG\r\n\x1a\n'
    png += chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 6, 0, 0, 0))
    png += chunk(b'IDAT', zlib.compress(bytes(raw), 9))
    png += chunk(b'IEND', b'')
    os.makedirs(os.path.dirname(path) or '.', exist_ok=True)
    with open(path, 'wb') as f:
        f.write(png)


def render(size):
    out = bytearray(size * size * 4)
    s = size / 512.0
    for y in range(size):
        for x in range(size):
            px, py = (x + 0.5) / s, (y + 0.5) / s
            # rounded square mask (radius 108 inside a 16 px margin)
            bx = max(16 + 108 - px, px - (496 - 108), 0.0)
            by = max(16 + 108 - py, py - (496 - 108), 0.0)
            if bx * bx + by * by > 108 * 108:
                continue
            t = py / 512.0
            r, g, b = int(22 + 10 * t), int(22 + 8 * t), int(28 + 12 * t)
            # crimson diagonal band, brighter at its centre line
            d = abs((px - py) / math.sqrt(2))
            if d < 70:
                k = 1.0 - d / 70.0
                r = int(r + (196 - r) * (0.55 + 0.45 * k))
                g = int(g + (28 - g) * (0.55 + 0.45 * k))
                b = int(b + (48 - b) * (0.55 + 0.45 * k))
            # pale ring around the centre
            rr = math.hypot(px - 256, py - 256)
            if 118 <= rr <= 138:
                r, g, b = 236, 230, 226
            idx = (y * size + x) * 4
            out[idx:idx + 4] = bytes((r, g, b, 255))
    return out


def main():
    res = sys.argv[1]
    sizes = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
    for k, sz in sizes.items():
        write_png(f'{res}/mipmap-{k}/ic_launcher.png', sz, sz, render(sz))
    write_png('docs/icon_512.png', 512, 512, render(512))


if __name__ == '__main__':
    main()

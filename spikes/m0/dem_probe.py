#!/usr/bin/env python3
"""Проверка DEM AWS Terrain Tiles (Terrarium) на треке.

Использование: python3 dem_probe.py <track.gpx> [out_dir]
Скачивает тайлы z12 для bbox трека с буфером 3 км (параллельно, через curl),
сравнивает высоты DEM с высотами GPX. Требует numpy и Pillow.
"""
import concurrent.futures as cf
import math
import os
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

import numpy as np
from PIL import Image

Z = 12
URL = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png"
NS = {"g": "http://www.topografix.com/GPX/1/1"}


def tilexy(lat, lon, z=Z):
    n = 1 << z
    x = int((lon + 180) / 360 * n)
    r = math.radians(lat)
    y = int((1 - math.log(math.tan(r) + 1 / math.cos(r)) / math.pi) / 2 * n)
    return x, y


def main():
    gpx, out = sys.argv[1], (sys.argv[2] if len(sys.argv) > 2 else "out/dem")
    os.makedirs(out, exist_ok=True)
    root = ET.parse(gpx).getroot()
    pts = [(float(q.attrib["lat"]), float(q.attrib["lon"]), float(q.findtext("g:ele", namespaces=NS)))
           for q in root.findall(".//g:trkpt", NS)]
    wpts = [(w.findtext("g:name", namespaces=NS), float(w.attrib["lat"]), float(w.attrib["lon"]),
             float(w.findtext("g:ele", namespaces=NS))) for w in root.findall(".//g:wpt", NS)]

    buf = 3000.0
    lats = [p[0] for p in pts]
    lons = [p[1] for p in pts]
    dlat = buf / 110_540.0
    dlon_hi = buf / (111_320.0 * math.cos(math.radians(max(lats))))
    dlon_lo = buf / (111_320.0 * math.cos(math.radians(min(lats))))
    x0, y0 = tilexy(max(lats) + dlat, min(lons) - dlon_hi)
    x1, y1 = tilexy(min(lats) - dlat, max(lons) + dlon_lo)
    tiles = [(x, y) for x in range(min(x0, x1), max(x0, x1) + 1) for y in range(min(y0, y1), max(y0, y1) + 1)]

    def fetch(t):
        x, y = t
        fn = os.path.join(out, f"{Z}_{x}_{y}.png")
        if not os.path.exists(fn):
            subprocess.run(["curl", "-sS", "-m", "40", "-o", fn, URL.format(z=Z, x=x, y=y)], check=True)
        return fn, os.path.getsize(fn)

    t0 = time.time()
    with cf.ThreadPoolExecutor(8) as ex:
        got = list(ex.map(fetch, tiles))
    total = sum(s for _, s in got)
    print(f"tiles: {len(tiles)}, bytes: {total} ({total / 1e6:.2f} MB), mean {total // len(tiles)}, time {time.time() - t0:.1f}s")

    cache = {}

    def elev(lat, lon):
        n = 1 << Z
        fx, fy = (lon + 180) / 360 * n, None
        r = math.radians(lat)
        fy = (1 - math.log(math.tan(r) + 1 / math.cos(r)) / math.pi) / 2 * n
        x, y = int(fx), int(fy)
        px, py = min(int((fx - x) * 256), 255), min(int((fy - y) * 256), 255)
        if (x, y) not in cache:
            a = np.asarray(Image.open(os.path.join(out, f"{Z}_{x}_{y}.png")).convert("RGB")).astype(np.float64)
            cache[(x, y)] = a[:, :, 0] * 256 + a[:, :, 1] + a[:, :, 2] / 256 - 32768
        return float(cache[(x, y)][py, px])

    diffs = np.array([elev(p[0], p[1]) - p[2] for p in pts[::20]])
    print(f"DEM vs GPX ({len(diffs)} pts): mean {diffs.mean():+.1f} m, median |d| {np.median(np.abs(diffs)):.1f} m, "
          f"p90 |d| {np.percentile(np.abs(diffs), 90):.1f} m, max |d| {np.abs(diffs).max():.1f} m")
    for name, lat, lon, ele in wpts:
        print(f"  {name}: GPX {ele:.0f} m, DEM {elev(lat, lon):.0f} m")


if __name__ == "__main__":
    main()

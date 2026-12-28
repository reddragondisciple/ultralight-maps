#!/usr/bin/env python3
"""Покрытие трека тайлами и оценка объёма пака.

Использование: python3 coverage.py <track.gpx>
Оценка размера использует средние размеры тайлов Protomaps v4, замеренные в M0
(см. docs/m0-spike-caucasus.md), и грубую оценку для z0-5.
"""
import math
import sys
import xml.etree.ElementTree as ET

MEAN_BYTES = {
    6: 108_907, 7: 310_643, 8: 178_529, 9: 190_177,
    10: 89_158, 11: 55_068, 12: 25_444, 13: 15_672, 14: 5_774, 15: 3_838,
}
DEFAULT_LOW_BYTES = 100_000
R = 6_371_008.8


def hav(a, b):
    la1, lo1 = map(math.radians, a[:2])
    la2, lo2 = map(math.radians, b[:2])
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * R * math.asin(min(1, math.sqrt(h)))


def tile(lat, lon, z):
    n = 1 << z
    x = int((lon + 180) / 360 * n)
    r = math.radians(lat)
    y = int((1 - math.log(math.tan(r) + 1 / math.cos(r)) / math.pi) / 2 * n)
    return min(max(x, 0), n - 1), min(max(y, 0), n - 1)


def tiles_for_point(lat, lon, buf_m, z):
    dlat = buf_m / 110_540.0
    dlon = buf_m / (111_320.0 * math.cos(math.radians(lat)))
    x0, y0 = tile(lat - dlat, lon - dlon, z)
    x1, y1 = tile(lat + dlat, lon + dlon, z)
    return {(x, y) for x in range(min(x0, x1), max(x0, x1) + 1) for y in range(min(y0, y1), max(y0, y1) + 1)}


def circle_tiles(center, rad_km, z):
    lat0, lon0 = center
    dlat, dlon = rad_km / 110.54, rad_km / (111.32 * math.cos(math.radians(lat0)))
    x0, y0 = tile(lat0 - dlat, lon0 - dlon, z)
    x1, y1 = tile(lat0 + dlat, lon0 + dlon, z)
    n, cnt = 1 << z, 0
    for x in range(min(x0, x1), max(x0, x1) + 1):
        for y in range(min(y0, y1), max(y0, y1) + 1):
            lon1, lon2 = x / n * 360 - 180, (x + 1) / n * 360 - 180
            lat1 = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / n))))
            lat2 = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * (y + 1) / n))))
            clon = min(max(lon0, lon1), lon2)
            clat = min(max(lat0, lat2), lat1)
            if hav((lat0, lon0), (clat, clon)) <= rad_km * 1000:
                cnt += 1
    return cnt


def main():
    path = sys.argv[1]
    pts = [(float(p.attrib["lat"]), float(p.attrib["lon"])) for p in ET.parse(path).getroot().iter("{http://www.topografix.com/GPX/1/1}trkpt")]
    lats, lons = [p[0] for p in pts], [p[1] for p in pts]
    center = ((min(lats) + max(lats)) / 2, (min(lons) + max(lons)) / 2)

    corr, circ = {}, {}
    for z in range(0, 16):
        s = set()
        for p in pts:
            s |= tiles_for_point(p[0], p[1], 5000, z)
        corr[z] = len(s)
        circ[z] = circle_tiles(center, 100, z)

    print("corridor 5km:", corr)
    print("circle r=100km:", circ)

    def est(counts, zs):
        return sum(counts[z] * MEAN_BYTES.get(z, DEFAULT_LOW_BYTES) for z in zs) / 1e6

    print(f"est corridor z0-15: {est(corr, range(0, 16)):.1f} MB")
    print(f"est circle r=100km z0-13: {est(circ, range(0, 14)):.1f} MB")
    print(f"est circle r=100km z0-15: {est(circ, range(0, 16)):.1f} MB")
    print(f"est two-tier (circle z0-13 + corridor z14-15): "
          f"{est(circ, range(0, 14)) + sum(corr[z] * MEAN_BYTES[z] for z in (14, 15)) / 1e6:.1f} MB")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Минимальный читатель удалённого PMTiles v3 через HTTP Range (через curl).

Зачем: в нашем окружении большие Range-ответы Source Cooperative зависают,
поэтому большие диапазоны режутся на порции CHUNK байт (по умолчанию 16 КБ).

Использование:
  python3 pmtiles_range.py info [URL]
  python3 pmtiles_range.py tile Z X Y [URL] [out.mvt]
"""
import gzip
import json
import math
import os
import struct
import subprocess
import sys
import time

DEFAULT_URL = "https://data.source.coop/protomaps/openstreetmap/v4.pmtiles"
CHUNK = int(os.environ.get("PMT_CHUNK", "16000"))
_cache = {}


def rng(url, off, length):
    key = (url, off, length)
    if key in _cache:
        return _cache[key]
    parts, pos = [], 0
    while pos < length:
        n = min(CHUNK, length - pos)
        last = None
        for _ in range(4):
            out = subprocess.run(
                ["curl", "-sS", "--http1.1", "-m", "25", "-r", f"{off + pos}-{off + pos + n - 1}", url],
                capture_output=True,
            )
            if out.returncode == 0 and len(out.stdout) == n:
                parts.append(out.stdout)
                last = None
                break
            last = (out.returncode, len(out.stdout), out.stderr.decode()[:100])
            time.sleep(0.5)
        if last is not None:
            raise RuntimeError(f"range {off + pos}+{n} failed: {last}")
        pos += n
    b = b"".join(parts)
    _cache[key] = b
    return b


def read_varint(b, p):
    result, shift = 0, 0
    while True:
        byte = b[p]
        p += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            break
        shift += 7
    return result, p


def deserialize_index(buf):
    p = 0
    n, p = read_varint(buf, p)
    ids, last = [], 0
    for _ in range(n):
        v, p = read_varint(buf, p)
        last += v
        ids.append(last)
    runs = []
    for _ in range(n):
        v, p = read_varint(buf, p)
        runs.append(v)
    lens = []
    for _ in range(n):
        v, p = read_varint(buf, p)
        lens.append(v)
    offs = []
    for i in range(n):
        v, p = read_varint(buf, p)
        offs.append(offs[i - 1] + lens[i - 1] if (v == 0 and i > 0) else v - 1)
    return [dict(tile_id=ids[i], offset=offs[i], length=lens[i], run_length=runs[i]) for i in range(n)]


def rotate(n, x, y, rx, ry):
    if ry == 0:
        if rx != 0:
            return n - 1 - y, n - 1 - x
        return y, x
    return x, y


def zxy_to_id(z, x, y):
    acc = ((1 << z) * (1 << z) - 1) // 3
    a, tx, ty = z - 1, x, y
    s = 1 << a
    while s > 0:
        rx, ry = tx & s, ty & s
        acc += ((3 * rx) ^ ry) * (1 << a)
        tx, ty = rotate(s, tx, ty, rx, ry)
        a -= 1
        s >>= 1
    return acc


def lon2x(lon, z):
    return int((lon + 180) / 360 * (1 << z))


def lat2y(lat, z):
    r = math.radians(lat)
    return int((1 - math.log(math.tan(r) + 1 / math.cos(r)) / math.pi) / 2 * (1 << z))


class PMTiles:
    def __init__(self, url=DEFAULT_URL):
        self.url = url
        h = rng(url, 0, 127)
        if h[:7] != b"PMTiles" or h[7] != 3:
            raise ValueError("not a PMTiles v3 archive")
        (self.root_off, self.root_len, self.meta_off, self.meta_len,
         self.leaf_off, self.leaf_len, self.data_off, self.data_len) = struct.unpack("<8Q", h[8:72])
        self.counts = struct.unpack("<3Q", h[72:96])
        self.clustered, self.ic, self.tc, self.tt, self.minz, self.maxz = struct.unpack("<6B", h[96:102])
        self.bounds = struct.unpack("<4i", h[102:118])
        self.meta = None
        self._dirs = {}
        self._root = None

    def _dec(self, b, comp):
        return gzip.decompress(b) if comp == 2 else b

    def directory(self, off, length):
        if off not in self._dirs:
            self._dirs[off] = deserialize_index(self._dec(rng(self.url, off, length), self.ic))
        return self._dirs[off]

    def root(self):
        if self._root is None:
            self._root = self.directory(self.root_off, self.root_len)
        return self._root

    @staticmethod
    def _find(d, tid):
        lo, hi = 0, len(d) - 1
        while lo <= hi:
            m = (lo + hi) // 2
            if d[m]["tile_id"] <= tid:
                lo = m + 1
            else:
                hi = m - 1
        if hi < 0:
            return None
        e = d[hi]
        if e["run_length"] == 0 or tid < e["tile_id"] + e["run_length"]:
            return e
        return None

    def find(self, tid):
        d = self.root()
        for _ in range(4):
            e = self._find(d, tid)
            if e is None:
                return None
            if e["run_length"] == 0:
                d = self.directory(self.leaf_off + e["offset"], e["length"])
            else:
                return e
        return None

    def metadata(self):
        if self.meta is None:
            self.meta = json.loads(self._dec(rng(self.url, self.meta_off, self.meta_len), self.ic))
        return self.meta

    def tile(self, z, x, y):
        e = self.find(zxy_to_id(z, x, y))
        if not e or e["run_length"] == 0:
            return None
        data = rng(self.url, self.data_off + e["offset"], e["length"])
        return gzip.decompress(data) if self.tc == 2 else data


def main():
    args = sys.argv[1:]
    if not args or args[0] == "info":
        url = args[1] if len(args) > 1 else DEFAULT_URL
        p = PMTiles(url)
        m = p.metadata()
        print("url:", url)
        print("name/version:", m.get("name"), m.get("version"))
        print("zooms:", p.minz, "-", p.maxz, "| compression (internal/tile):", p.ic, p.tc,
              "| tile type:", p.tt)
        print("attribution:", m.get("attribution"))
        print("vector_layers:", ", ".join(l.get("id", "?") for l in m.get("vector_layers", [])))
    elif args[0] == "tile" and len(args) >= 4:
        z, x, y = map(int, args[1:4])
        url = args[4] if len(args) > 4 and "://" in args[4] else DEFAULT_URL
        out = next((a for a in args[4:] if "://" not in a), None)
        p = PMTiles(url)
        t0 = time.time()
        data = p.tile(z, x, y)
        print(f"z{z} {x}/{y}: {len(data) if data else None} bytes in {time.time() - t0:.1f}s")
        if out and data:
            open(out, "wb").write(data)
    else:
        print(__doc__)
        sys.exit(1)


if __name__ == "__main__":
    main()

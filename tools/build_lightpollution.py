#!/usr/bin/env python3
"""Сборка собственного лицензионно чистого слоя засветки Ultralight Maps из VIIRS VNL.

Данные (CC-BY-4.0):
  Годовые композиты Annual VIIRS Nighttime Lights (VNL V2.1, average_masked, 15″,
  EPSG:4326) в переупаковке T. Hengl (2025), Zenodo record 17294744 (int16, scale=10,
  радиантность [нВт/(см²·ср)] = raw / 10). Реестр источников с URL и MD5 — в
  tools/lightpollution_sources.json; новые годы можно передать через --source-year.

Два режима сборки (пак = каталог с lp_meta.json, сетками, тайлами и NOTICE.txt):
  * региональный (--bbox ... или --gpx ... --buffer-km ...): свёртка в широте/долготе,
    сетки (по умолчанию 0.005°) и тайлы z8–10; для Кавказа и произвольных треков;
  * глобальный (--global): свёртка в Web Mercator (8192², z5), сетки 0.05°
    (60° ю.ш. – 84° с.ш.) и тайлы z0–5 для всего мира.

Уточнение данных:
  * несколько лет (--years 2022,2023,2024) агрегируются по пикселям (median/mean/latest);
    медиана подавляет разовые/транзитные источники (факелы, стройки, пожары);
  * индекс рассеянного свечения — свёртка радиантности с ядром
    K(r) ∝ (r² + r0²)^(-3/2) (r0 = 4 км, радиус 120 км, ΣK = 1): эмпирическая оценка
    световых куполов, не физическая модель переноса излучения;
  * индекс переводится в зоны 0…7b шкалы LPI/mag/arcsec² через glow ≈ a · LPI^b;
    коэффициенты a, b откалиброваны по 3851 точке трека «Горный король 180» сравнением
    с Light Pollution Atlas 2025 (D. Lorenz; используется только для калибровки).

Обновление реестра:
  python tools/build_lightpollution.py --check-updates
  (сверяет tools/lightpollution_sources.json с последней версией записи Zenodo).

Примеры:
  python tools/build_lightpollution.py --bbox 37,38,50,45.5 --id caucasus --title Кавказ \\
      --out android/app/src/main/assets/lightpollution/caucasus
  python tools/build_lightpollution.py --gpx track.gpx --buffer-km 150 --no-tiles \\
      --out /tmp/my-pack --zip /tmp/my-pack.zip
  python tools/build_lightpollution.py --global --out android/app/src/main/assets/lightpollution/global
  python tools/build_lightpollution.py --global --global-size 4096 --no-tiles --out /tmp/world-coarse

Требования: Python 3.9+, numpy, scipy, rasterio, Pillow.
"""
import argparse
import hashlib
import io
import json
import math
import os
import re
import shutil
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import numpy as np
import rasterio
import rasterio.windows
from PIL import Image
from rasterio.transform import from_origin
from rasterio.warp import Resampling, reproject
from rasterio.windows import from_bounds
from scipy.ndimage import map_coordinates
from scipy.signal import fftconvolve

# ---------------------------------------------------------------------------
# Константы формата и шкалы зон
# ---------------------------------------------------------------------------
FORMAT_VERSION = 2
SCRIPT_DIR = Path(__file__).resolve().parent
REGISTRY_PATH = SCRIPT_DIR / "lightpollution_sources.json"

DEFAULT_YEARS = "2022,2023,2024"
DEFAULT_R0_KM = 4.0
DEFAULT_RADIUS_KM = 120.0
DEFAULT_GLOW_SCALE = 1000.0
DEFAULT_RADIANCE_SCALE = 20.0
DEFAULT_GLOBAL_SIZE = 8192
GLOBAL_STEP_DEG = 0.05
GLOBAL_MIN_LON, GLOBAL_MAX_LON = -180.0, 180.0
GLOBAL_MIN_LAT, GLOBAL_MAX_LAT = -60.0, 84.0
GLOBAL_MAX_VALID_LAT = 84.0
GLOBAL_ZOOM_MAX = 5

# Калибровка glow ≈ a·LPI^b (пересчитана под медиану 2022–2024):
#  - региональные сетки 0.005°: 80.3% точных совпадений зоны, 100% в пределах ±1;
#  - глобальная сетка 0.05°: 67.1% точных совпадений, 100% в пределах ±1.
REGIONAL_CALIB = (0.050089, 1.150376)
GLOBAL_CALIB = (0.048997, 1.253447)
REGIONAL_VALIDATION = (
    "медиана 2022–2024, сетка 0.005°: 80.3% точных совпадений зоны, 100% в пределах ±1 "
    "(3851 точка трека, сравнение с Light Pollution Atlas 2025)"
)
GLOBAL_VALIDATION = (
    "медиана 2022–2024, глобальная сетка 0.05°: 67.1% точных совпадений зоны, 100% в пределах ±1 "
    "(3851 точка трека, сравнение с Light Pollution Atlas 2025)"
)

ZONE_LABELS = [
    "0", "1a", "1b", "2a", "2b", "3a", "3b", "4a", "4b",
    "5a", "5b", "6a", "6b", "7a", "7b",
]
LPI_LOW = [
    0.0, 0.01, 0.06, 0.11, 0.19, 0.33, 0.58, 1.00,
    1.73, 3.00, 5.20, 9.00, 15.59, 27.00, 46.77,
]
MAG_RANGES = [
    "≥ 22.00", "21.93–21.99", "21.89–21.93", "21.81–21.89", "21.69–21.81",
    "21.51–21.69", "21.25–21.51", "20.91–21.25", "20.49–20.91", "20.02–20.49",
    "19.50–20.02", "18.95–19.50", "18.38–18.95", "17.80–18.38", "< 17.80",
]
# RGB + alpha для зон 0…7b (зона 0 — прозрачная); цвета согласованы со шкалой атласа.
PALETTE = [
    (0, 0, 0, 0),            # 0
    (34, 34, 34, 255),       # 1a
    (66, 66, 66, 255),       # 1b
    (20, 47, 114, 255),      # 2a
    (33, 84, 216, 255),      # 2b
    (15, 87, 20, 255),       # 3a
    (31, 161, 42, 255),      # 3b
    (110, 100, 30, 255),     # 4a
    (184, 166, 37, 255),     # 4b
    (191, 100, 30, 255),     # 5a
    (253, 150, 80, 255),     # 5b
    (251, 90, 73, 255),      # 6a
    (251, 153, 138, 255),    # 6b
    (160, 160, 160, 255),    # 7a
    (242, 242, 242, 255),    # 7b
]
PAL_RGB = [c for rgb in [p[:3] for p in PALETTE] for c in rgb] + [0] * ((256 - len(PALETTE)) * 3)
PAL_ALPHA = bytes([p[3] for p in PALETTE] + [0] * (256 - len(PALETTE)))
ZONE_COLORS_HEX = ["#%02X%02X%02X" % p[:3] for p in PALETTE]
ZONE_LPI_TEXT = [
    ("< " + f"{LPI_LOW[1]:.2f}") if i == 0 else
    ("> " + f"{LPI_LOW[-1]:.2f}") if i == len(ZONE_LABELS) - 1 else
    f"{LPI_LOW[i]:.2f}–{LPI_LOW[i + 1]:.2f}"
    for i in range(len(ZONE_LABELS))
]

EARTH_R = 6_378_137.0
WORLD = 2.0 * np.pi * EARTH_R
MERC_HALF = 20037508.342789244  # полуширина мира Web Mercator, м


# ---------------------------------------------------------------------------
# Реестр источников, загрузка и кэш
# ---------------------------------------------------------------------------
def load_registry(path=REGISTRY_PATH):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def md5_of_file(path):
    h = hashlib.md5()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def download_file(url, dst, timeout=120):
    dst = Path(dst)
    dst.parent.mkdir(parents=True, exist_ok=True)
    tmp = dst.with_name(dst.name + ".part")
    print(f"Скачивание {url}", flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "ultralight-lp-builder/2"})
    t0 = time.time()
    done = 0
    last = 0
    with urllib.request.urlopen(req, timeout=timeout) as resp, open(tmp, "wb") as out:
        total = int(resp.headers.get("Content-Length") or 0)
        while True:
            chunk = resp.read(1 << 20)
            if not chunk:
                break
            out.write(chunk)
            done += len(chunk)
            if done - last >= (32 << 20):
                pct = f" ({100 * done / total:.0f}%)" if total else ""
                print(f"  {done / 1048576:.0f} МБ{pct} ...", flush=True)
                last = done
    tmp.replace(dst)
    print(f"  загружено {done / 1048576:.1f} МБ за {time.time() - t0:.1f} с", flush=True)


def resolve_sources(years, overrides, registry, cache_dir, source_scale):
    """Возвращает {год: {path, origin, md5, size}}; качает и проверяет MD5 по реестру."""
    cache_dir = Path(cache_dir).expanduser()
    cache_dir.mkdir(parents=True, exist_ok=True)
    resolved = {}
    for year in years:
        info = registry["years"].get(str(year))
        if year in overrides:
            val = overrides[year]
            if re.match(r"^https?://", val):
                name = val.split("?")[0].rstrip("/").split("/")[-1] or f"vnl_{year}.tif"
                dst = cache_dir / name
                if not dst.exists() or dst.stat().st_size == 0:
                    download_file(val, dst)
                resolved[year] = {
                    "path": str(dst), "origin": val, "md5": md5_of_file(dst),
                    "size": dst.stat().st_size,
                }
            else:
                p = Path(val).expanduser()
                if not p.is_file():
                    raise SystemExit(f"Файл для {year} не найден: {p}")
                resolved[year] = {
                    "path": str(p), "origin": str(p), "md5": md5_of_file(p),
                    "size": p.stat().st_size,
                }
            continue
        if info is None:
            raise SystemExit(
                f"Год {year} отсутствует в реестре {REGISTRY_PATH.name}. "
                f"Доступны: {', '.join(sorted(registry['years']))}. "
                f"Для нового года укажите --source-year {year}=URL_ИЛИ_ПУТЬ."
            )
        url = registry["url_template"].format(year=year)
        name = registry["file_template"].format(year=year)
        dst = cache_dir / name
        expected_md5 = info["md5"]
        need_download = True
        if dst.exists() and dst.stat().st_size > 0:
            if md5_of_file(dst) == expected_md5:
                need_download = False
            else:
                print(f"Кэш {dst.name} повреждён (MD5 не совпал), перекачиваю", flush=True)
        if need_download:
            download_file(url, dst)
        got_md5 = md5_of_file(dst)
        if got_md5 != expected_md5:
            raise SystemExit(f"MD5 {dst.name} не совпал: ожидалось {expected_md5}, получено {got_md5}")
        if info.get("size") and dst.stat().st_size != info["size"]:
            raise SystemExit(
                f"Размер {dst.name} не совпал: ожидалось {info['size']}, получено {dst.stat().st_size}"
            )
        resolved[year] = {
            "path": str(dst), "origin": url, "md5": expected_md5, "size": dst.stat().st_size,
        }
    return resolved


def check_updates(registry):
    """Сверяет реестр с последней версией записи Zenodo и печатает новые годы."""
    rec_id = registry.get("record_id", 17294744)
    url = f"https://zenodo.org/api/records/{rec_id}/versions/latest"
    print(f"Проверка обновлений: {url}")
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "ultralight-lp-builder/2"})
        with urllib.request.urlopen(req, timeout=30) as resp:
            latest = json.load(resp)
    except (urllib.error.URLError, TimeoutError, ValueError) as exc:
        print(f"Не удалось получить данные Zenodo: {exc}")
        return 1
    latest_id = latest.get("id")
    meta = latest.get("metadata", {})
    print(
        f"Реестр: запись {rec_id}; последняя версия: {latest_id}, "
        f"версия {meta.get('version')}, опубликована {meta.get('publication_date')}"
    )
    found = {}
    for f in latest.get("files", []):
        key = f.get("key", "")
        m = re.search(r"average_viirs\.v21_m_500m_s_(\d{4})0101_\1\d{4}_.*\.tif$", key)
        if m:
            found.setdefault(m.group(1), {"file": key, "md5": (f.get("checksum") or "").replace("md5:", "")})
    known = registry["years"]
    new_years = sorted(set(found) - set(known), key=int)
    changed = sorted(
        y for y in set(found) & set(known) if found[y]["md5"] and found[y]["md5"] != known[y]["md5"]
    )
    print(f"В реестре годы: {min(known, key=int)}–{max(known, key=int)}; в Zenodo: {', '.join(sorted(found, key=int))}")
    if not new_years and not changed and latest_id == rec_id:
        print("Обновлений нет: реестр актуален.")
        return 0
    if changed:
        print("ВНИМАНИЕ: изменились MD5 у годов:", ", ".join(changed))
    if new_years:
        print("Новые годы:", ", ".join(new_years))
        print("Фрагмент для tools/lightpollution_sources.json (years):")
        snippet = {y: {"md5": found[y]["md5"], "size": 0} for y in new_years}
        print(json.dumps(snippet, ensure_ascii=False, indent=2))
        print("Размер (size) и MD5 уточните по ответу Zenodo; если версия записи новая,")
        print(f"обновите record_id ({latest_id}) и url_template в реестре.")
    elif latest_id != rec_id:
        print(f"Есть более новая версия записи Zenodo: {latest_id} (в реестре {rec_id}).")
        print("Проверьте файлы и при необходимости обновите record_id/url_template/MD5 в реестре.")
    return 0


# ---------------------------------------------------------------------------
# Геометрия, годы, зоны
# ---------------------------------------------------------------------------
def parse_years(spec):
    years = sorted({int(x) for x in re.split(r"[,\s]+", spec.strip()) if x})
    if not years:
        raise SystemExit("Пустой список лет")
    return years


def parse_zooms(spec):
    """"8-10" -> (8, 10); "none" -> None."""
    if spec is None:
        return None
    s = spec.strip().lower()
    if s in ("none", "off", ""):
        return None
    m = re.fullmatch(r"(\d+)\s*[-–]\s*(\d+)", s)
    if m:
        a, b = int(m.group(1)), int(m.group(2))
    elif s.isdigit():
        a = b = int(s)
    else:
        raise SystemExit(f"Не понимаю --zooms {spec!r}; пример: 8-10 или none")
    if a > b:
        a, b = b, a
    if a < 0 or b > 20:
        raise SystemExit("Зумы должны быть в диапазоне 0..20")
    return a, b


def parse_bbox(text):
    parts = [float(x) for x in re.split(r"[,\s]+", text.strip()) if x]
    if len(parts) != 4:
        raise SystemExit("--bbox ожидает 4 числа: min_lon,min_lat,max_lon,max_lat")
    min_lon, min_lat, max_lon, max_lat = parts
    if not (min_lon < max_lon and min_lat < max_lat):
        raise SystemExit("--bbox: min должны быть меньше max")
    return min_lon, min_lat, max_lon, max_lat


def gpx_bbox(path, buffer_km):
    """bbox трека (trkpt; если их нет — любых точек GPX) с буфером в километрах."""
    tree = ET.parse(path)
    root = tree.getroot()
    pts = []
    for el in root.iter():
        tag = el.tag.split("}")[-1]
        if tag == "trkpt":
            lat, lon = el.get("lat"), el.get("lon")
            if lat is not None and lon is not None:
                pts.append((float(lat), float(lon)))
    if not pts:
        for el in root.iter():
            tag = el.tag.split("}")[-1]
            if tag in ("rtept", "wpt"):
                lat, lon = el.get("lat"), el.get("lon")
                if lat is not None and lon is not None:
                    pts.append((float(lat), float(lon)))
    if not pts:
        raise SystemExit(f"В GPX нет точек: {path}")
    lats = [p[0] for p in pts]
    lons = [p[1] for p in pts]
    min_lat, max_lat = min(lats), max(lats)
    min_lon, max_lon = min(lons), max(lons)
    dlat = buffer_km / 111.13
    lat_hi = min(max_lat + dlat, GLOBAL_MAX_VALID_LAT)
    lat_lo = max(min_lat - dlat, GLOBAL_MIN_LAT)
    max_abs = max(abs(lat_lo), abs(lat_hi))
    coslat = max(math.cos(math.radians(min(max_abs, 80.0))), 0.05)
    dlon = buffer_km / (111.32 * coslat)
    return (
        max(-180.0, min_lon - dlon),
        lat_lo,
        min(180.0, max_lon + dlon),
        lat_hi,
    )


def snap_bbox_to_grid(min_lon, min_lat, max_lon, max_lat, step):
    """Расширяет bbox наружу до узлов сетки с шагом step; возвращает (bounds, w, h)."""
    eps = 1e-6
    x0 = math.floor(min_lon / step + eps) * step
    x1 = math.ceil(max_lon / step - eps) * step
    y0 = math.floor(min_lat / step + eps) * step
    y1 = math.ceil(max_lat / step - eps) * step
    x0, x1 = round(x0, 6), round(x1, 6)
    y0, y1 = round(y0, 6), round(y1, 6)
    w = int(round((x1 - x0) / step))
    h = int(round((y1 - y0) / step))
    if w <= 0 or h <= 0:
        raise SystemExit("Пустая область после выравнивания по сетке")
    return (x0, y0, x1, y1), w, h


def kernel_pad_deg(bounds, radius_km):
    min_lon, min_lat, max_lon, max_lat = bounds
    max_abs = min(max(abs(min_lat), abs(max_lat)), 80.0)
    pad_lat = radius_km / 111.13 + 0.05
    pad_lon = radius_km / (111.32 * max(math.cos(math.radians(max_abs)), 0.05)) + 0.05
    return pad_lon, pad_lat


def make_thresholds(calib_a, calib_b):
    return [round(calib_a * (lpi ** calib_b), 8) for lpi in LPI_LOW[1:]]


def class_zones(values, thresholds):
    return np.digitize(values, thresholds).astype(np.uint8)


# ---------------------------------------------------------------------------
# Загрузка радиантности, агрегация, свёртка
# ---------------------------------------------------------------------------
def to_radiance(raw, source_scale):
    raw = np.asarray(raw, dtype=np.float32)
    bad = ~np.isfinite(raw) | (raw <= -30000.0)
    out = np.where(bad, 0.0, raw * np.float32(source_scale))
    np.clip(out, 0.0, None, out=out)
    return out.astype(np.float32, copy=False)


def aggregate_arrays(arrays, agg):
    """median | mean | latest по списку массивов (годы по возрастанию)."""
    if len(arrays) == 1 or agg == "latest":
        return arrays[-1]
    if agg == "mean":
        out = np.zeros_like(arrays[0])
        for a in arrays:
            out += a
        out /= np.float32(len(arrays))
        return out
    if agg == "median":
        if len(arrays) == 3:
            a, b, c = arrays
            med = a + b
            med += c
            mn = np.minimum(a, b)
            np.minimum(mn, c, out=mn)
            mx = np.maximum(a, b)
            np.maximum(mx, c, out=mx)
            med -= mn
            med -= mx
            del mn, mx
            np.clip(med, 0.0, None, out=med)
            return med
        return np.median(np.stack(arrays), axis=0).astype(np.float32)
    raise ValueError(f"Неизвестная агрегация: {agg}")


def build_kernel(res_deg, mid_lat, r0_km, radius_km):
    """Нормированное ядро в пикселях lat/lon-сетки (шаг res_deg, км зависят от широты)."""
    px_lat = res_deg * 111.13 * 1000.0
    px_lon = res_deg * 111.32 * 1000.0 * math.cos(math.radians(mid_lat))
    r0 = r0_km * 1000.0
    radius = radius_km * 1000.0
    ny = int(math.ceil(radius / px_lat))
    nx = int(math.ceil(radius / px_lon))
    dx = np.arange(-nx, nx + 1, dtype=np.float64) * px_lon
    dy = np.arange(-ny, ny + 1, dtype=np.float64) * px_lat
    dist2 = dx[None, :] ** 2 + dy[:, None] ** 2
    k = (dist2 + r0 * r0) ** (-1.5)
    k[dist2 > radius * radius] = 0.0
    total = k.sum()
    if total <= 0:
        raise ValueError("Ядро свёртки пустое")
    return (k / total).astype(np.float32)


def _kernel_meters(px_m, r0_km, radius_km):
    r0 = r0_km * 1000.0
    radius = radius_km * 1000.0
    n = int(math.ceil(radius / px_m))
    ax = np.arange(-n, n + 1, dtype=np.float64) * px_m
    dist2 = ax[None, :] ** 2 + ax[:, None] ** 2
    k = (dist2 + r0 * r0) ** (-1.5)
    k[dist2 > radius * radius] = 0.0
    total = k.sum()
    if total <= 0:
        raise ValueError("Ядро свёртки пустое")
    return (k / total).astype(np.float32)


def fftconvolve_same_strips(img, kernel, strip_rows=1024):
    """mode='same' с нулевыми краями, по горизонтальным полосам (экономия памяти)."""
    kh, kw = kernel.shape
    ph, pw = kh // 2, kw // 2
    H, W = img.shape
    out = np.empty((H, W), dtype=np.float32)
    kf = np.asarray(kernel, dtype=np.float32)
    for y0 in range(0, H, strip_rows):
        y1 = min(y0 + strip_rows, H)
        h = y1 - y0
        block = np.zeros((h + 2 * ph, W + 2 * pw), dtype=np.float32)
        sy0 = max(0, y0 - ph)
        sy1 = min(H, y1 + ph)
        block[(sy0 - y0 + ph):(sy1 - y0 + ph), pw:pw + W] = img[sy0:sy1, :]
        conv = fftconvolve(block, kf, mode="same")
        out[y0:y1, :] = conv[ph:ph + h, pw:pw + W]
    return out


def sample_grid(arr, transform, min_lon, max_lat, step, nx, ny):
    """Билинейная выборка растра (transform EPSG:4326) в центры ячеек сетки."""
    lons = min_lon + (np.arange(nx) + 0.5) * step
    lats = max_lat - (np.arange(ny) + 0.5) * step
    col = (lons - transform.c) / transform.a
    row = (transform.f - lats) / abs(transform.e)
    rr, cc = np.meshgrid(row, col, indexing="ij")
    return map_coordinates(arr, [rr, cc], order=1, mode="nearest").astype(np.float32)


def write_grid(path, values, scale):
    scaled = np.clip(np.round(values * scale), 0, 65535).astype("<u2")
    raw = scaled.tobytes()
    Path(path).write_bytes(raw)
    clipped = int((values * scale > 65535).sum())
    return len(raw), clipped


# ---------------------------------------------------------------------------
# Тайлы
# ---------------------------------------------------------------------------
def tile_x(lon, z):
    return int(math.floor((lon + 180.0) / 360.0 * (1 << z)))


def tile_y(lat, z):
    r = math.radians(lat)
    return int(math.floor((1.0 - math.log(math.tan(r) + 1.0 / math.cos(r)) / math.pi) / 2.0 * (1 << z)))


def save_class_png(classes, path):
    img = Image.fromarray(classes, mode="P")
    img.putpalette(PAL_RGB)
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    img.save(path, format="PNG", transparency=PAL_ALPHA, optimize=True)


def write_regional_tiles(glow, transform, thresholds, bounds, zmin, zmax, tiles_dir):
    min_lon, min_lat, max_lon, max_lat = bounds
    total_tiles = 0
    total_bytes = 0
    for z in range(zmin, zmax + 1):
        x0, x1 = sorted((tile_x(min_lon, z), tile_x(max_lon, z)))
        y0, y1 = sorted((tile_y(max_lat, z), tile_y(min_lat, z)))
        x0 -= 1
        x1 += 1
        y0 -= 1
        y1 += 1
        n = 1 << z
        x0, x1 = max(0, x0), min(n - 1, x1)
        y0, y1 = max(0, y0), min(n - 1, y1)
        cols = (x1 - x0 + 1) * 256
        tile_world = WORLD / n
        left = -WORLD / 2.0 + x0 * tile_world
        for ty in range(y0, y1 + 1):
            top = WORLD / 2.0 - ty * tile_world
            dst_transform = from_origin(left, top, tile_world / 256.0, tile_world / 256.0)
            dst = np.full((256, cols), np.nan, dtype=np.float32)
            reproject(
                source=glow,
                destination=dst,
                src_transform=transform,
                src_crs="EPSG:4326",
                dst_transform=dst_transform,
                dst_crs="EPSG:3857",
                resampling=Resampling.bilinear,
                src_nodata=np.nan,
                dst_nodata=np.nan,
                num_threads=2,
            )
            dst = np.nan_to_num(dst, nan=0.0)
            classes = class_zones(dst, thresholds)
            for tx in range(x0, x1 + 1):
                c0 = (tx - x0) * 256
                out = Path(tiles_dir) / str(z) / str(tx) / f"{ty}.png"
                save_class_png(classes[:, c0:c0 + 256], out)
                total_tiles += 1
                total_bytes += out.stat().st_size
        print(f"  z{z}: тайлы x {x0}..{x1}, y {y0}..{y1}", flush=True)
    return total_tiles, total_bytes


def write_global_tiles(glow_merc, thresholds, zmin, zmax, tiles_dir):
    """glow_merc: квадрат 256·2^zmax (Web Mercator). Режет zmax и понижает до zmin."""
    size = glow_merc.shape[0]
    if size != glow_merc.shape[1] or size != 256 * (1 << zmax):
        raise ValueError("Размер глобальной сетки не соответствует zmax")
    level = glow_merc
    total_tiles = 0
    total_bytes = 0
    for z in range(zmax, -1, -1):
        if z >= zmin:
            n = 1 << z
            for ty in range(n):
                r0 = ty * 256
                for tx in range(n):
                    c0 = tx * 256
                    classes = class_zones(level[r0:r0 + 256, c0:c0 + 256], thresholds)
                    out = Path(tiles_dir) / str(z) / str(tx) / f"{ty}.png"
                    save_class_png(classes, out)
                    total_tiles += 1
                    total_bytes += out.stat().st_size
            print(f"  z{z}: {n * n} тайлов (всего {total_tiles}, {total_bytes / 1048576:.2f} МиБ)",
                  flush=True)
        if z > 0:
            h, w = level.shape
            h2, w2 = h // 2, w // 2
            level = level[:h2 * 2, :w2 * 2].reshape(h2, 2, w2, 2).mean(axis=(1, 3)).astype(np.float32)
    return total_tiles, total_bytes


# ---------------------------------------------------------------------------
# Метаданные и NOTICE
# ---------------------------------------------------------------------------
def build_meta(
    *, pack_id, title, kind, years, aggregation, registry, sources, bounds, step, nx, ny,
    glow_scale, radiance_scale, calib_a, calib_b, validation, r0_km, radius_km,
    tiles, source_scale, extra=None,
):
    meta = {
        "format": FORMAT_VERSION,
        "id": pack_id,
        "title": title,
        "kind": kind,
        "year": max(years),
        "years": list(years),
        "aggregation": aggregation,
        "source": registry["dataset"],
        "license": registry["license"],
        "attribution": registry["attribution"],
        "source_files": [
            {"year": y, "md5": sources[y]["md5"], "size": sources[y]["size"], "origin": sources[y]["origin"]}
            for y in years
        ],
        "source_scale": source_scale,
        "min_lon": bounds[0],
        "max_lon": bounds[2],
        "min_lat": bounds[1],
        "max_lat": bounds[3],
        "step_deg": step,
        "width": nx,
        "height": ny,
        "glow_scale": glow_scale,
        "radiance_scale": radiance_scale,
        "glow_thresholds": make_thresholds(calib_a, calib_b),
        "calibration": {
            "a": calib_a,
            "b": calib_b,
            "relation": "glow = a * LPI^b",
            "validation": validation,
        },
        "zone_labels": ZONE_LABELS,
        "zone_lpi": ZONE_LPI_TEXT,
        "zone_mag": MAG_RANGES,
        "zone_colors": ZONE_COLORS_HEX,
        "kernel": {
            "r0_km": r0_km,
            "radius_km": radius_km,
            "exponent": -1.5,
            "normalized": True,
        },
        "tiles": tiles,
        "processing": {
            "tool": "tools/build_lightpollution.py",
            "format_version": FORMAT_VERSION,
        },
    }
    if extra:
        meta.update(extra)
    return meta


def make_notice(meta, registry):
    lines = [
        f"Слой засветки Ultralight Maps: {meta['title']} ({meta['id']}), формат {meta['format']}.",
        f"Данные: {registry['dataset']}.",
        f"Годы: {', '.join(str(y) for y in meta['years'])}; агрегация: {meta['aggregation']}.",
        f"Лицензия: {registry['license']}. {registry['attribution']}",
        "Изменения (Ultralight Maps, tools/build_lightpollution.py): агрегация по годам, индекс "
        "рассеянного свечения (свёртка с ядром K(r) ∝ (r²+r0²)^(-3/2)), классификация зон 0…7b, "
        "перепроецирование и нарезка тайлов, сетки для оценки в точке.",
        "Атрибуция в приложении: «VIIRS VNL © EOG, Colorado School of Mines (CC-BY 4.0)».",
    ]
    for s in meta["source_files"]:
        lines.append(f"  источник {s['year']}: md5={s['md5']} ({s['size']} Б)")
    return "\n".join(lines) + "\n"


def finalize_pack(out_dir, meta, registry):
    out_dir = Path(out_dir)
    with open(out_dir / "lp_meta.json", "w", encoding="utf-8") as f:
        json.dump(meta, f, ensure_ascii=False, indent=2)
        f.write("\n")
    with open(out_dir / "NOTICE.txt", "w", encoding="utf-8") as f:
        f.write(make_notice(meta, registry))


def zip_pack(out_dir, zip_path):
    out_dir = Path(out_dir)
    zip_path = Path(zip_path)
    zip_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for root, _, files in os.walk(out_dir):
            for name in sorted(files):
                full = Path(root) / name
                rel = full.relative_to(out_dir)
                zf.write(full, arcname=str(Path(out_dir.name) / rel))
    print(f"ZIP: {zip_path} ({zip_path.stat().st_size / 1048576:.2f} МиБ)")


# ---------------------------------------------------------------------------
# Сборка регионального пака
# ---------------------------------------------------------------------------
def read_regional_sources(sources, years, bounds, pad_lon, pad_lat, source_scale, agg):
    min_lon, min_lat, max_lon, max_lat = bounds
    in_min_lon, in_min_lat = min_lon - pad_lon, min_lat - pad_lat
    in_max_lon, in_max_lat = max_lon + pad_lon, max_lat + pad_lat
    arrays = []
    transform = None
    shape = None
    for y in years:
        with rasterio.open(sources[y]["path"]) as ds:
            b = ds.bounds
            if (in_min_lon < b.left - 1e-6 or in_min_lat < b.bottom - 1e-6 or
                    in_max_lon > b.right + 1e-6 or in_max_lat > b.top + 1e-6):
                raise SystemExit(
                    f"Область с запасом под ядро ({in_min_lon:.2f},{in_min_lat:.2f},"
                    f"{in_max_lon:.2f},{in_max_lat:.2f}) выходит за пределы исходных данных "
                    f"({b.left:.2f},{b.bottom:.2f},{b.right:.2f},{b.top:.2f})."
                )
            w = from_bounds(in_min_lon, in_min_lat, in_max_lon, in_max_lat, ds.transform)
            c0, r0 = int(math.floor(w.col_off)), int(math.floor(w.row_off))
            c1, r1 = int(math.ceil(w.col_off + w.width)), int(math.ceil(w.row_off + w.height))
            win = rasterio.windows.Window(c0, r0, c1 - c0, r1 - r0)
            raw = ds.read(1, window=win)
            tr = ds.window_transform(win)
            if transform is None:
                transform, shape = tr, raw.shape
            elif raw.shape != shape or any(abs(a - b) > 1e-9 for a, b in zip(transform[:6], tr[:6])):
                raise SystemExit("Окна разных лет не совпали по геометрии")
            arrays.append(to_radiance(raw, source_scale))
        print(f"  радиантность {y}: окно {shape[1]}×{shape[0]}", flush=True)
    rad = aggregate_arrays(arrays, agg)
    del arrays
    return rad, transform


def build_regional(args, years, sources, registry, out_dir, thresholds, calib_a, calib_b, validation):
    step = args.grid_step or 0.005
    if args.gpx:
        if not args.gpx.lower().endswith(".gpx"):
            raise SystemExit("--gpx ожидает .gpx")
        raw_bounds = gpx_bbox(args.gpx, args.buffer_km)
    else:
        raw_bounds = parse_bbox(args.bbox)
    bounds, nx, ny = snap_bbox_to_grid(*raw_bounds, step)
    if bounds[0] < -180 or bounds[2] > 180 or bounds[1] < -60 or bounds[3] > GLOBAL_MAX_VALID_LAT:
        raise SystemExit("Регион выходит за допустимые пределы (-180..180, -60..84)")
    pad_lon, pad_lat = kernel_pad_deg(bounds, args.kernel_radius_km)
    print(
        f"Регион «{args.title or args.id or 'пак'}»: {bounds[0]}–{bounds[2]}° в.д., "
        f"{bounds[1]}–{bounds[3]}° с.ш., сетка {nx}×{ny} шаг {step}°, "
        f"запас под ядро {pad_lon:.2f}°/{pad_lat:.2f}°",
        flush=True,
    )
    t0 = time.time()
    rad, transform = read_regional_sources(
        sources, years, bounds, pad_lon, pad_lat, args.source_scale, args.aggregation
    )
    mid_lat = (bounds[1] + bounds[3]) / 2.0
    kernel = build_kernel(transform.a, mid_lat, args.kernel_r0_km, args.kernel_radius_km)
    print(f"  ядро {kernel.shape}, сумма {kernel.sum():.6f}; свёртка…", flush=True)
    glow = fftconvolve(rad, kernel, mode="same").astype(np.float32)
    print(f"  glow max {glow.max():.2f}; сетки… ({time.time() - t0:.1f} с)", flush=True)

    glow_grid = sample_grid(glow, transform, bounds[0], bounds[3], step, nx, ny)
    rad_grid = sample_grid(rad, transform, bounds[0], bounds[3], step, nx, ny)
    glow_raw = Path(out_dir) / "glow_grid.bin"
    rad_raw = Path(out_dir) / "radiance_grid.bin"
    n1, clip1 = write_grid(glow_raw, glow_grid, args.glow_scale)
    n2, clip2 = write_grid(rad_raw, rad_grid, args.radiance_scale)
    if clip1 or clip2:
        print(f"  ВНИМАНИЕ: обрезано значений сверх uint16: glow {clip1}, radiance {clip2}", flush=True)
    print(f"  сетки: {nx}×{ny}, glow {n1} Б, radiance {n2} Б", flush=True)

    zmin, zmax = 8, 10
    zooms = parse_zooms(args.zooms) if args.zooms is not None else (8, 10)
    if args.no_tiles:
        zooms = None
    tiles_meta = None
    if zooms:
        zmin, zmax = zooms
        tiles_meta = {"minzoom": zmin, "maxzoom": zmax}
        tt, tb = write_regional_tiles(
            glow, transform, thresholds, bounds, zmin, zmax, Path(out_dir) / "tiles"
        )
        print(f"  тайлы: {tt}, {tb / 1048576:.2f} МиБ", flush=True)

    meta = build_meta(
        pack_id=args.id or Path(out_dir).name,
        title=args.title or args.id or Path(out_dir).name,
        kind="regional",
        years=years,
        aggregation=args.aggregation,
        registry=registry,
        sources=sources,
        bounds=bounds,
        step=step,
        nx=nx,
        ny=ny,
        glow_scale=args.glow_scale,
        radiance_scale=args.radiance_scale,
        calib_a=calib_a,
        calib_b=calib_b,
        validation=validation,
        r0_km=args.kernel_r0_km,
        radius_km=args.kernel_radius_km,
        tiles=tiles_meta,
        source_scale=args.source_scale,
        extra={"origin_bbox": [round(v, 6) for v in raw_bounds]},
    )
    finalize_pack(out_dir, meta, registry)
    print(f"  готово за {time.time() - t0:.1f} с: {out_dir}", flush=True)
    return meta


# ---------------------------------------------------------------------------
# Сборка глобального пака
# ---------------------------------------------------------------------------
def reproject_mercator_global(sources, years, size, source_scale, agg):
    dst_tr = from_origin(-MERC_HALF, MERC_HALF, 2 * MERC_HALF / size, 2 * MERC_HALF / size)
    arrays = []
    for y in years:
        with rasterio.open(sources[y]["path"]) as ds:
            dst = np.zeros((size, size), dtype=np.float32)
            reproject(
                source=rasterio.band(ds, 1),
                destination=dst,
                src_transform=ds.transform,
                src_crs=ds.crs,
                dst_transform=dst_tr,
                dst_crs="EPSG:3857",
                resampling=Resampling.average,
                src_nodata=-32768,
                dst_nodata=-32768,
                num_threads=4,
            )
        dst[~np.isfinite(dst) | (dst <= -30000)] = 0.0
        dst *= np.float32(source_scale)
        np.clip(dst, 0.0, None, out=dst)
        print(f"  Web Mercator {size}², {y}: max {dst.max():.1f}", flush=True)
        arrays.append(dst)
    rad = aggregate_arrays(arrays, agg)
    del arrays
    return rad, dst_tr


def build_global(args, years, sources, registry, out_dir, thresholds, calib_a, calib_b, validation):
    size = args.global_size
    if size < 512 or (size & (size - 1)) != 0 or size % 256 != 0:
        raise SystemExit("--global-size должен быть степенью двойки, кратной 256 и >= 512")
    zmax = int(round(math.log2(size / 256)))  # 8192 -> 5
    step = args.grid_step or GLOBAL_STEP_DEG
    nx = int(round((GLOBAL_MAX_LON - GLOBAL_MIN_LON) / step))
    ny = int(round((GLOBAL_MAX_LAT - GLOBAL_MIN_LAT) / step))
    if abs(nx * step - 360.0) > 1e-6 or abs(ny * step - 144.0) > 1e-6:
        raise SystemExit("Для глобального пака шаг сетки должен делить 360° и 144°")
    print(
        f"Глобальный пак: Mercator {size}² (z0–{zmax}), сетка {nx}×{ny} шаг {step}°, "
        f"широты {GLOBAL_MIN_LAT}..{GLOBAL_MAX_LAT}",
        flush=True,
    )
    t0 = time.time()
    rad_merc, dst_tr = reproject_mercator_global(
        sources, years, size, args.source_scale, args.aggregation
    )
    px_m = 2 * MERC_HALF / size
    kernel = _kernel_meters(px_m, args.kernel_r0_km, args.kernel_radius_km)
    print(f"  ядро {kernel.shape} ({px_m:.0f} м/пиксель), свёртка полосами…", flush=True)
    glow_merc = fftconvolve_same_strips(rad_merc, kernel)
    del rad_merc
    print(f"  glow max {glow_merc.max():.2f} ({time.time() - t0:.1f} с)", flush=True)

    # Сетка свечения в lat/lon (осреднение по площади ячейки)
    glow_grid = np.zeros((ny, nx), dtype=np.float32)
    reproject(
        source=glow_merc,
        destination=glow_grid,
        src_transform=dst_tr,
        src_crs="EPSG:3857",
        dst_transform=from_origin(GLOBAL_MIN_LON, GLOBAL_MAX_LAT, step, step),
        dst_crs="EPSG:4326",
        resampling=Resampling.average,
        num_threads=4,
    )
    # Сетка радиантности напрямую из источников (0.05°, среднее по ячейке)
    rad_arrays = []
    for y in years:
        with rasterio.open(sources[y]["path"]) as ds:
            w = from_bounds(GLOBAL_MIN_LON, GLOBAL_MIN_LAT, GLOBAL_MAX_LON, GLOBAL_MAX_LAT, ds.transform)
            raw = ds.read(1, out_shape=(ny, nx), resampling=Resampling.average, window=w)
        rad_arrays.append(to_radiance(raw, args.source_scale))
    rad_grid = aggregate_arrays(rad_arrays, args.aggregation)
    del rad_arrays
    print(f"  сетки посчитаны ({time.time() - t0:.1f} с)", flush=True)

    n1, clip1 = write_grid(Path(out_dir) / "glow_grid.bin", glow_grid, args.glow_scale)
    n2, clip2 = write_grid(Path(out_dir) / "radiance_grid.bin", rad_grid, args.radiance_scale)
    if clip1 or clip2:
        print(f"  ВНИМАНИЕ: обрезано значений сверх uint16: glow {clip1}, radiance {clip2}", flush=True)
    print(f"  сетки: glow {n1} Б, radiance {n2} Б", flush=True)

    zooms = parse_zooms(args.zooms) if args.zooms is not None else (0, zmax)
    if args.no_tiles:
        zooms = None
    tiles_meta = None
    if zooms:
        zmin, zmax_tiles = max(0, zooms[0]), min(zmax, zooms[1])
        if zmin > zmax_tiles:
            raise SystemExit(f"Зумы {zooms} не пересекаются с доступными 0–{zmax}")
        tiles_meta = {"minzoom": zmin, "maxzoom": zmax_tiles}
        tt, tb = write_global_tiles(
            glow_merc, thresholds, zmin, zmax_tiles, Path(out_dir) / "tiles"
        )
        print(f"  тайлы: {tt}, {tb / 1048576:.2f} МиБ", flush=True)

    meta = build_meta(
        pack_id=args.id or Path(out_dir).name,
        title=args.title or "Мир",
        kind="global",
        years=years,
        aggregation=args.aggregation,
        registry=registry,
        sources=sources,
        bounds=(GLOBAL_MIN_LON, GLOBAL_MIN_LAT, GLOBAL_MAX_LON, GLOBAL_MAX_LAT),
        step=step,
        nx=nx,
        ny=ny,
        glow_scale=args.glow_scale,
        radiance_scale=args.radiance_scale,
        calib_a=calib_a,
        calib_b=calib_b,
        validation=validation,
        r0_km=args.kernel_r0_km,
        radius_km=args.kernel_radius_km,
        tiles=tiles_meta,
        source_scale=args.source_scale,
        extra={
            "projection": {
                "convolution": "EPSG:3857",
                "pixel_m": round(px_m, 3),
                "size": size,
            }
        },
    )
    finalize_pack(out_dir, meta, registry)
    print(f"  готово за {time.time() - t0:.1f} с: {out_dir}", flush=True)
    return meta


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def build_parser():
    ap = argparse.ArgumentParser(
        description="Сборка слоя засветки Ultralight Maps из VIIRS VNL (CC-BY-4.0)",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=__doc__,
    )
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--global", dest="global_", action="store_true", help="глобальный пак (мир)")
    mode.add_argument("--bbox", metavar="MIN_LON,MIN_LAT,MAX_LON,MAX_LAT", help="региональный пак")
    mode.add_argument("--gpx", metavar="FILE", help="региональный пак вокруг трека GPX")
    ap.add_argument("--buffer-km", type=float, default=100.0, help="буфер вокруг GPX (по умолчанию 100 км)")
    ap.add_argument("--years", default=None, help=f"годы через запятую (по умолчанию {DEFAULT_YEARS})")
    ap.add_argument("--source-year", action="append", default=[], metavar="YEAR=URL_OR_PATH",
                    help="свой источник для года (повторяемый); можно без --years")
    ap.add_argument("--source-scale", type=float, default=None,
                    help="множитель raw→нВт/(см²·ср) (по умолчанию 0.1 из реестра)")
    ap.add_argument("--agg", choices=["median", "mean", "latest"], default=None,
                    help="агрегация по годам (по умолчанию median при нескольких годах)")
    ap.add_argument("--out", metavar="DIR", help="каталог пака (очищается и создаётся заново)")
    ap.add_argument("--id", help="идентификатор пака (по умолчанию имя каталога --out)")
    ap.add_argument("--title", help="название слоя в UI (по умолчанию id / «Мир»)")
    ap.add_argument("--grid-step", type=float, default=None,
                    help="шаг сетки, градусы (регион: 0.005; мир: 0.05)")
    ap.add_argument("--zooms", default=None,
                    help="диапазон тайлов, напр. 8-10 / 0-5 / none (регион: 8-10; мир: 0..zmax)")
    ap.add_argument("--no-tiles", action="store_true", help="не генерировать тайлы")
    ap.add_argument("--kernel-r0-km", type=float, default=DEFAULT_R0_KM)
    ap.add_argument("--kernel-radius-km", type=float, default=DEFAULT_RADIUS_KM)
    ap.add_argument("--calib-a", type=float, default=None, help="коэффициент a в glow = a·LPI^b")
    ap.add_argument("--calib-b", type=float, default=None, help="коэффициент b в glow = a·LPI^b")
    ap.add_argument("--radiance-scale", type=float, default=DEFAULT_RADIANCE_SCALE)
    ap.add_argument("--glow-scale", type=float, default=DEFAULT_GLOW_SCALE)
    ap.add_argument("--global-size", type=int, default=DEFAULT_GLOBAL_SIZE,
                    help="сторона квадрата Web Mercator для мира (по умолчанию 8192 → z5)")
    ap.add_argument("--cache-dir", default=None,
                    help="кэш исходных GeoTIFF (по умолчанию ~/.cache/ultralight-lp)")
    ap.add_argument("--zip", dest="zip_path", metavar="FILE", help="упаковать пак в zip")
    ap.add_argument("--check-updates", action="store_true",
                    help="проверить новые годы в Zenodo и выйти")
    return ap


def main(argv=None):
    args = build_parser().parse_args(argv)
    registry = load_registry()
    if args.check_updates:
        return check_updates(registry)
    if not args.out:
        raise SystemExit("Нужен --out DIR (или --check-updates)")
    if not (args.global_ or args.bbox or args.gpx):
        raise SystemExit("Нужен один из режимов: --global, --bbox или --gpx")
    if args.bbox and args.gpx:
        raise SystemExit("--bbox и --gpx взаимоисключающие")

    overrides = {}
    for item in args.source_year:
        if "=" not in item:
            raise SystemExit("--source-year ожидает YEAR=URL_OR_PATH")
        y, val = item.split("=", 1)
        overrides[int(y)] = val.strip()
    if args.years:
        years = parse_years(args.years)
    elif overrides:
        years = sorted(overrides)
    else:
        years = parse_years(DEFAULT_YEARS)
    for y in overrides:
        if y not in years:
            years.append(y)
    years = sorted(set(years))
    agg = args.agg or ("median" if len(years) > 1 else "latest")
    if agg == "median" and len(years) == 2:
        pass  # np.median усреднит два средних значения

    extrap = set(int(x) for x in registry.get("extrapolated_years", []))
    if any(y in extrap for y in years):
        print("ВНИМАНИЕ: годы < 2012 — экстраполяция (не реальные наблюдения VIIRS).", flush=True)

    registry_scale = float(registry.get("source_scale", 0.1))
    source_scale = args.source_scale if args.source_scale is not None else registry_scale
    args.source_scale = source_scale
    args.aggregation = agg

    if args.global_:
        calib_a = args.calib_a if args.calib_a is not None else GLOBAL_CALIB[0]
        calib_b = args.calib_b if args.calib_b is not None else GLOBAL_CALIB[1]
        validation = GLOBAL_VALIDATION if (args.calib_a is None and args.calib_b is None) else "пользовательские коэффициенты"
    else:
        calib_a = args.calib_a if args.calib_a is not None else REGIONAL_CALIB[0]
        calib_b = args.calib_b if args.calib_b is not None else REGIONAL_CALIB[1]
        validation = REGIONAL_VALIDATION if (args.calib_a is None and args.calib_b is None) else "пользовательские коэффициенты"
    thresholds = make_thresholds(calib_a, calib_b)

    cache_dir = args.cache_dir or Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "ultralight-lp"
    sources = resolve_sources(years, overrides, registry, cache_dir, source_scale)

    out_dir = Path(args.out).expanduser()
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=False)

    if args.global_:
        build_global(args, years, sources, registry, out_dir, thresholds, calib_a, calib_b, validation)
    else:
        build_regional(args, years, sources, registry, out_dir, thresholds, calib_a, calib_b, validation)

    if args.zip_path:
        zip_pack(out_dir, args.zip_path)
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Юнит-тесты инструмента сборки слоя засветки (без сети, на синтетических GeoTIFF).

Запуск:
    python -m unittest discover -s tools -p 'test_*.py' -v
Требуются те же зависимости, что и для build_lightpollution.py (numpy, scipy, rasterio, Pillow).
"""
import contextlib
import hashlib
import importlib.util
import io
import json
import math
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

import numpy as np
import rasterio
from rasterio.transform import from_origin

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("build_lightpollution", HERE / "build_lightpollution.py")
bl = importlib.util.module_from_spec(_spec)
sys.modules["build_lightpollution"] = bl
_spec.loader.exec_module(bl)


def make_source(path, values, hot_rows=slice(58, 62), hot_cols=slice(88, 92)):
    """Синтетический GeoTIFF 4°×3° (10–14 в.д., 47–50 с.ш.), шаг 0.01°, значение = values (raw)."""
    arr = np.zeros((300, 400), dtype=np.int16)
    if values:
        arr[hot_rows, hot_cols] = values
    profile = dict(
        driver="GTiff", height=300, width=400, count=1, dtype="int16",
        crs="EPSG:4326", transform=from_origin(10.0, 50.0, 0.01, 0.01), nodata=-32768,
        tiled=True, blockxsize=64, blockysize=64, compress="deflate",
    )
    with rasterio.open(path, "w", **profile) as ds:
        ds.write(arr, 1)


def tree_hashes(root):
    root = Path(root)
    out = {}
    for p in sorted(root.rglob("*")):
        if p.is_file():
            out[str(p.relative_to(root))] = hashlib.sha256(p.read_bytes()).hexdigest()
    return out


class LightPollutionToolTests(unittest.TestCase):
    def test_kernel_normalized_symmetric_and_decreasing(self):
        k = bl.build_kernel(0.005, 43.75, 4.0, 120.0)
        self.assertAlmostEqual(float(k.sum()), 1.0, places=5)
        self.assertEqual(k.shape[0] % 2, 1)
        self.assertEqual(k.shape[1] % 2, 1)
        self.assertTrue(np.allclose(k, k[::-1, :], atol=0))
        self.assertTrue(np.allclose(k, k[:, ::-1], atol=0))
        cy, cx = k.shape[0] // 2, k.shape[1] // 2
        self.assertEqual(int(np.argmax(k)), cy * k.shape[1] + cx)
        self.assertGreaterEqual(float(k[cy, cx]), float(k[cy, cx + 1]))
        self.assertGreaterEqual(float(k[cy, cx + 1]), float(k[cy, cx + 2]))
        self.assertTrue(np.all(k >= 0))
        # на шаге 0.01° ядро меньше, но тоже нормировано
        k2 = bl.build_kernel(0.01, 43.75, 4.0, 120.0)
        self.assertAlmostEqual(float(k2.sum()), 1.0, places=5)
        self.assertLess(k2.size, k.size)

    def test_kernel_pads_and_resolution_scale(self):
        pad_lon, pad_lat = bl.kernel_pad_deg((37.0, 38.0, 50.0, 45.5), 120.0)
        self.assertGreater(pad_lon * 111.32 * math.cos(math.radians(45.5)), 120.0)
        self.assertGreater(pad_lat * 111.13, 120.0)
        self.assertLess(pad_lon, 2.5)
        self.assertLess(pad_lat, 2.0)

    def test_thresholds_and_zone_index(self):
        a, b = bl.REGIONAL_CALIB
        thr = bl.make_thresholds(a, b)
        self.assertEqual(len(thr), 14)
        self.assertEqual(len(bl.ZONE_LABELS), 15)
        self.assertTrue(all(thr[i] < thr[i + 1] for i in range(len(thr) - 1)))
        self.assertAlmostEqual(thr[6], a, places=6)  # LPI=1.00 -> зона 4a
        zones = bl.class_zones(np.array([0.0, thr[0] * 0.5, thr[0], thr[6], thr[-1] * 10.0]), thr)
        self.assertEqual(zones.tolist(), [0, 0, 1, 7, 14])

    def test_to_radiance_masks_and_scale(self):
        raw = np.array([-32768, -100, 0, 10, 25, np.nan], dtype=np.float32)
        out = bl.to_radiance(raw, 0.1)
        self.assertTrue(np.allclose(out, [0.0, 0.0, 0.0, 1.0, 2.5, 0.0]))

    def test_aggregate_arrays(self):
        a = np.array([[0.0, 5.0]], dtype=np.float32)
        b = np.array([[10.0, 1.0]], dtype=np.float32)
        c = np.array([[20.0, 3.0]], dtype=np.float32)
        self.assertTrue(np.allclose(bl.aggregate_arrays([a, b, c], "median"), [[10.0, 3.0]]))
        self.assertTrue(np.allclose(bl.aggregate_arrays([a, b, c], "mean"), [[10.0, 3.0]]))
        self.assertTrue(np.allclose(bl.aggregate_arrays([a, b, c], "latest"), c))
        # чётное число лет: медиана — среднее двух средних
        self.assertTrue(np.allclose(bl.aggregate_arrays([a, c], "median"), [[10.0, 4.0]]))

    def test_strip_convolution_matches_full(self):
        rng = np.random.default_rng(1)
        img = rng.random((70, 90), dtype=np.float32)
        k = bl._kernel_meters(1000.0, 1.0, 5.0)
        ref = bl.fftconvolve(img, k, mode="same")
        got = bl.fftconvolve_same_strips(img, k, strip_rows=16)
        self.assertLess(float(np.abs(ref - got).max()), 1e-4)

    def test_parse_years_and_zooms(self):
        self.assertEqual(bl.parse_years("2024, 2022 2023,2022"), [2022, 2023, 2024])
        self.assertEqual(bl.parse_zooms("8-10"), (8, 10))
        self.assertEqual(bl.parse_zooms("7"), (7, 7))
        self.assertEqual(bl.parse_zooms("10-8"), (8, 10))
        self.assertIsNone(bl.parse_zooms("none"))
        with self.assertRaises(SystemExit):
            bl.parse_zooms("abc")

    def test_gpx_bbox_and_snap(self):
        with tempfile.TemporaryDirectory() as td:
            gpx = Path(td) / "t.gpx"
            gpx.write_text(
                '<?xml version="1.0"?><gpx xmlns="http://www.topografix.com/GPX/1/1">'
                '<trk><trkseg>'
                '<trkpt lat="43.60" lon="40.20"/><trkpt lat="43.70" lon="40.60"/>'
                '</trkseg></trk></gpx>',
                encoding="utf-8",
            )
            b = bl.gpx_bbox(gpx, 10.0)
            self.assertLess(b[0], 40.20)
            self.assertGreater(b[2], 40.60)
            self.assertLess(b[1], 43.60)
            self.assertGreater(b[3], 43.70)
            self.assertAlmostEqual(b[3] - 43.70, 10.0 / 111.13, places=6)
            bounds, nx, ny = bl.snap_bbox_to_grid(37.001, 37.999, 39.999, 41.002, 0.005)
            self.assertEqual(bounds, (37.0, 37.995, 40.0, 41.005))
            self.assertEqual((nx, ny), (600, 602))

    def test_global_tiles_from_mercator(self):
        with tempfile.TemporaryDirectory() as td:
            # квадрат 512×512 = z1 (2×2 тайла), яркое пятно в верхней левой четверти
            glow = np.zeros((512, 512), dtype=np.float32)
            glow[100:140, 100:140] = 0.05
            glow[300:340, 300:340] = 0.001
            thr = bl.make_thresholds(*bl.GLOBAL_CALIB)
            n, total = bl.write_global_tiles(glow, thr, 0, 1, Path(td))
            self.assertEqual(n, 5)
            self.assertGreater(total, 0)
            self.assertTrue((Path(td) / "0/0/0.png").is_file())
            self.assertTrue((Path(td) / "1/0/0.png").is_file())
            self.assertTrue((Path(td) / "1/1/1.png").is_file())

    def test_regional_build_end_to_end_and_deterministic(self):
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            s21, s22, s23 = td / "s21.tif", td / "s22.tif", td / "s23.tif"
            make_source(s21, 10)
            make_source(s22, 30)
            make_source(s23, 20)
            outs = []
            for run in range(2):
                out = td / f"pack{run}"
                with contextlib.redirect_stdout(io.StringIO()):
                    rc = bl.main([
                        "--bbox", "10.8,49.2,11.2,49.6",
                        "--years", "2021,2022,2023",
                        "--source-year", f"2021={s21}",
                        "--source-year", f"2022={s22}",
                        "--source-year", f"2023={s23}",
                        "--grid-step", "0.02",
                        "--kernel-radius-km", "20",
                        "--kernel-r0-km", "2",
                        "--zooms", "10-10",
                        "--id", "test",
                        "--title", "Тест",
                        "--cache-dir", str(td / "cache"),
                        "--out", str(out),
                    ])
                self.assertEqual(rc, 0)
                outs.append(out)
            out = outs[0]
            meta = json.loads((out / "lp_meta.json").read_text(encoding="utf-8"))
            self.assertEqual(meta["format"], 2)
            self.assertEqual(meta["kind"], "regional")
            self.assertEqual(meta["title"], "Тест")
            self.assertEqual(meta["years"], [2021, 2022, 2023])
            self.assertEqual(meta["aggregation"], "median")
            self.assertEqual(meta["step_deg"], 0.02)
            self.assertEqual((meta["width"], meta["height"]), (20, 20))
            self.assertEqual(len(meta["glow_thresholds"]), 14)
            self.assertEqual(meta["tiles"], {"minzoom": 10, "maxzoom": 10})
            self.assertIn("EOG", (out / "NOTICE.txt").read_text(encoding="utf-8"))

            glow = np.frombuffer((out / "glow_grid.bin").read_bytes(), dtype="<u2").astype(np.float32)
            rad = np.frombuffer((out / "radiance_grid.bin").read_bytes(), dtype="<u2").astype(np.float32)
            self.assertEqual(glow.size, 400)
            glow = glow.reshape(20, 20) / meta["glow_scale"]
            rad = rad.reshape(20, 20) / meta["radiance_scale"]
            # горячий блок 0.04°×0.04° (10.88–10.92, 49.38–49.42): медиана raw 10/20/30 = 20 -> 2.0
            for i in (9, 10):
                for j in (4, 5):
                    self.assertAlmostEqual(float(rad[i, j]), 2.0, places=3)
            self.assertEqual(float(rad[0, 0]), 0.0)
            self.assertEqual(float(glow[0, 0]), 0.0)
            self.assertGreater(float(glow.max()), 0.0)
            # тайлы z10 записаны
            tiles = list((out / "tiles" / "10").rglob("*.png"))
            self.assertGreaterEqual(len(tiles), 1)
            # zip
            zpath = td / "pack.zip"
            bl.zip_pack(out, zpath)
            with zipfile.ZipFile(zpath) as zf:
                names = zf.namelist()
                self.assertIn("pack0/lp_meta.json", names)
                self.assertTrue(any(n.startswith("pack0/tiles/10/") for n in names))
            # детерминированность: второй запуск даёт те же байты
            h1 = tree_hashes(outs[0])
            h2 = tree_hashes(outs[1])
            self.assertEqual(h1, h2)

    def test_regional_without_tiles_and_mean_aggregation(self):
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            s1, s2 = td / "a.tif", td / "b.tif"
            make_source(s1, 10)
            make_source(s2, 30)
            out = td / "p"
            with contextlib.redirect_stdout(io.StringIO()):
                rc = bl.main([
                    "--bbox", "10.8,49.2,11.2,49.6",
                    "--years", "2020,2021",
                    "--source-year", f"2020={s1}",
                    "--source-year", f"2021={s2}",
                    "--agg", "mean",
                    "--grid-step", "0.02",
                    "--kernel-radius-km", "20",
                    "--no-tiles",
                    "--cache-dir", str(td / "cache"),
                    "--out", str(out),
                ])
            self.assertEqual(rc, 0)
            meta = json.loads((out / "lp_meta.json").read_text(encoding="utf-8"))
            self.assertEqual(meta["aggregation"], "mean")
            self.assertIsNone(meta["tiles"])
            self.assertFalse((out / "tiles").exists())
            self.assertEqual(meta["id"], "p")  # id по имени каталога
            rad = np.frombuffer((out / "radiance_grid.bin").read_bytes(), dtype="<u2")
            self.assertEqual(int(rad.max()), 40)  # mean(1.0, 3.0) = 2.0 -> 40


if __name__ == "__main__":
    unittest.main(verbosity=2)
